package com.local.dumbphonedpc

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** One APK file to stream into an install session (base or split). */
data class InstallableApk(val name: String, val url: String, val sha256: String)

/** Downloads and silently installs/updates APKs via Device Owner PackageInstaller. */
object ApkInstaller {

    /** Single-APK install (DPC self-update and simple managed APKs). */
    suspend fun downloadAndInstall(
        context: Context,
        downloadUrl: String,
        packageName: String,
        expectedSha256: String,
        onProgress: (String) -> Unit
    ) = downloadAndInstall(
        context = context,
        packageName = packageName,
        files = listOf(InstallableApk("base.apk", downloadUrl, expectedSha256)),
        onProgress = onProgress
    )

    /**
     * Downloads one or more APKs (a base + its config splits) and installs them in a single
     * PackageInstaller session. Each file is SHA-256 verified before commit.
     */
    suspend fun downloadAndInstall(
        context: Context,
        packageName: String,
        files: List<InstallableApk>,
        onProgress: (String) -> Unit
    ) = withContext(Dispatchers.IO) {
        require(files.isNotEmpty()) { "No APK files to install" }
        val appContext = context.applicationContext
        val installer = appContext.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL
        ).apply {
            if (packageName.isNotBlank()) {
                setAppPackageName(packageName)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }

        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)

        try {
            files.forEachIndexed { index, file ->
                withContext(Dispatchers.Main) {
                    onProgress(if (files.size == 1) "Connecting..." else "Connecting (${index + 1}/${files.size})...")
                }
                val connection = URL(file.url).openConnection() as HttpURLConnection
                connection.connectTimeout = 15000
                connection.readTimeout = 60000
                connection.requestMethod = "GET"

                if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                    throw IllegalStateException("HTTP ${connection.responseCode} fetching ${file.name}")
                }

                val totalBytes = connection.contentLengthLong
                val digest = MessageDigest.getInstance("SHA-256")
                var copied = 0L
                var lastPercent = -1

                connection.inputStream.use { input ->
                    session.openWrite(file.name, 0, totalBytes).use { output ->
                        val buffer = ByteArray(65536)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            copied += read
                            if (totalBytes > 0) {
                                val percent = ((copied * 100) / totalBytes).toInt()
                                if (percent != lastPercent && (percent % 5 == 0 || percent == 100)) {
                                    lastPercent = percent
                                    withContext(Dispatchers.Main) {
                                        val prefix =
                                            if (files.size == 1) "Downloading" else "${file.name}: downloading"
                                        onProgress("$prefix $percent%...")
                                    }
                                }
                            }
                        }
                        session.fsync(output)
                    }
                }

                if (file.sha256.isNotBlank()) {
                    val actualHex = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actualHex.equals(file.sha256, ignoreCase = true)) {
                        throw SecurityException("APK SHA-256 mismatch for ${file.name}")
                    }
                }
            }

            withContext(Dispatchers.Main) { onProgress("Installing...") }
            // The system confirmation gate is blocked by our own DISALLOW_INSTALL_UNKNOWN_SOURCES
            // restriction; lift it for the duration of this DPC-initiated session. The result
            // receiver restores it no matter how the install ends.
            DumbphoneDeviceAdminReceiver.liftUnknownSourcesRestriction(appContext)
            val resultIntent = Intent(appContext, InstallResultReceiver::class.java)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pendingIntent = PendingIntent.getBroadcast(
                appContext,
                sessionId,
                resultIntent,
                flags
            )
            session.commit(pendingIntent.intentSender)
        } catch (t: Throwable) {
            try {
                session.abandon()
                DumbphoneDeviceAdminReceiver.restoreUnknownSourcesRestriction(appContext)
            } catch (_: Exception) {}
            throw t
        } finally {
            try {
                session.close()
            } catch (_: Exception) {}
        }
    }
}
