package com.local.dumbphonedpc

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.UserManager
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * Periodic 15-minute worker. Keeps the ad-blocking Private DNS provider active and re-runs
 * the app-denylist sweep so apps re-exposed by Play Store update bursts are blocked again.
 */
class DnsFailoverWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        // Always-on local DNS VPN (or strict remote Private DNS while an external VPN runs).
        DnsVpnManager.enforce(applicationContext)
        if (!DnsVpnManager.isVpnOff(applicationContext) &&
            !DnsVpnManager.isExternalVpnMode(applicationContext) &&
            (!DnsVpnManager.isRunning(applicationContext) || DnsVpnManager.isStale(applicationContext))
        ) {
            DnsVpnManager.restart(applicationContext)
        }
        try {
            val dpm = applicationContext.getSystemService(Context.DEVICE_POLICY_SERVICE)
                as? DevicePolicyManager
            if (dpm != null && dpm.isDeviceOwnerApp(applicationContext.packageName)) {
                val admin = DumbphoneDeviceAdminReceiver.getComponentName(applicationContext)
                ChromePolicyManager.applyChromePolicies(applicationContext)
                // Re-assert the user restrictions: if an install left DISALLOW_INSTALL_UNKNOWN_SOURCES
                // lifted (e.g. process killed mid-install before the result receiver restored it),
                // this periodic sweep brings the restriction back.
                DumbphoneDeviceAdminReceiver.applyUserRestrictions(applicationContext, dpm, admin)
                AppBlocklist.enforceAllInstalled(applicationContext, dpm, admin)
            }
        } catch (_: Exception) {}
        Result.success()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "private_dns_failover_sync"

        fun schedule(context: Context) {
            val appContext = context.applicationContext
            val userManager = appContext.getSystemService(Context.USER_SERVICE) as? UserManager
            if (userManager != null && !userManager.isUserUnlocked) return

            try {
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                val request = PeriodicWorkRequestBuilder<DnsFailoverWorker>(15, TimeUnit.MINUTES)
                    .setConstraints(constraints)
                    .build()
                WorkManager.getInstance(appContext).enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
            } catch (_: IllegalStateException) {}
        }
    }
}
