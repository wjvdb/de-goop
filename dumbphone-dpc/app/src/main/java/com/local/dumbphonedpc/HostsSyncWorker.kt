package com.local.dumbphonedpc

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/** Background WorkManager task refreshing the Steven Black hosts blocklist every 24 hours. */
class HostsSyncWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val targetUrl = DnsConfig.HOSTS_URL
        val tempFile = File(applicationContext.filesDir, "hosts.tmp")
        val destinationFile = File(applicationContext.filesDir, "hosts.txt")

        try {
            val connection = URL(targetUrl).openConnection() as HttpURLConnection
            connection.connectTimeout = 15000
            connection.readTimeout = 30000
            connection.requestMethod = "GET"

            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                return@withContext Result.retry()
            }

            connection.inputStream.use { input ->
                tempFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }

            // Verify payload integrity before swapping files
            val validSync = tempFile.bufferedReader().useLines { lines ->
                lines.any { it.startsWith("0.0.0.0 ") }
            }

            if (validSync && tempFile.length() > 1024 * 1024) {
                if (destinationFile.exists()) destinationFile.delete()
                tempFile.renameTo(destinationFile)
                // Reload the new blocklist immediately in the running Rust core
                // (atomic RwLock swap, zero downtime). Without this, enforce()
                // alone leaves an already-running bootstrap loop at 0 rules.
                try {
                    if (DnsRust.available()) {
                        DnsRust.nativeLoadBlocklist(destinationFile.absolutePath)
                    }
                } catch (_: Throwable) {}
                // Re-assert always-on lockdown now that a hosts file exists.
                DnsVpnManager.enforce(applicationContext)
                Result.success()
            } else {
                tempFile.delete()
                Result.failure()
            }
        } catch (e: Exception) {
            if (tempFile.exists()) tempFile.delete()
            Result.retry()
        }
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "steven_black_hosts_sync"
        private const val UNIQUE_ONCE_WORK_NAME = "steven_black_hosts_sync_once"

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<HostsSyncWorker>(24, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        /**
         * Immediate one-time download. The periodic request above does not
         * run until its first period elapses, which on a fresh install
         * would leave the VPN in allow-all bootstrap mode for up to a day.
         */
        fun syncNow(context: Context) {
            try {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                val request = androidx.work.OneTimeWorkRequestBuilder<HostsSyncWorker>()
                    .setConstraints(constraints)
                    .build()
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    UNIQUE_ONCE_WORK_NAME,
                    androidx.work.ExistingWorkPolicy.KEEP,
                    request
                )
            } catch (_: IllegalStateException) {}
        }
    }
}
