package com.local.dumbphonedpc

import android.app.admin.DevicePolicyManager
import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Runs the full app-denylist sweep on a background thread, off the provisioning critical path.
 *
 * Previously [AppBlocklist.enforceAllInstalled] ran synchronously inside
 * onProfileProvisioningComplete / PolicyComplianceActivity (setup wizard), performing hundreds of
 * PackageManager IPC queries on the main thread. This ANR'd the wizard and left the phone stuck on
 * a black screen mid-provisioning. Scheduling the sweep here lets the setup wizard finish cleanly
 * to the home screen first.
 */
class AppEnforcementWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val dpm = applicationContext.getSystemService(Context.DEVICE_POLICY_SERVICE)
            as? DevicePolicyManager ?: return Result.success()
        val admin = DumbphoneDeviceAdminReceiver.getComponentName(applicationContext)
        if (!dpm.isDeviceOwnerApp(applicationContext.packageName)) return Result.success()

        return try {
            AppBlocklist.enforceAllInstalled(applicationContext, dpm, admin)
            ChromePolicyManager.applyChromeUrlBlocklist(applicationContext)
            Result.success()
        } catch (_: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "app_denylist_enforcement"

        /**
         * Schedule the denylist sweep. [delayMinutes] > 0 defers it after provisioning so the
         * setup wizard and first home-screen launch are untouched; the boot sweep uses 0.
         */
        fun schedule(context: Context, delayMinutes: Long = 0) {
            val request = OneTimeWorkRequestBuilder<AppEnforcementWorker>()
                .setInitialDelay(delayMinutes, TimeUnit.MINUTES)
                .build()
            try {
                WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                    UNIQUE_WORK_NAME,
                    ExistingWorkPolicy.REPLACE,
                    request
                )
            } catch (_: IllegalStateException) {
                // WorkManager not initialized yet (e.g. locked boot); the boot sweep retries.
            }
        }
    }
}
