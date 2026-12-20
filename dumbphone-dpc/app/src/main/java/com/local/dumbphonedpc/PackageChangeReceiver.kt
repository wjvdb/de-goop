package com.local.dumbphonedpc

import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.UserManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Monitors package installations and boot events to immediately block prohibited apps/browsers. */
class PackageChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return
        val admin = DumbphoneDeviceAdminReceiver.getComponentName(context)

        if (!dpm.isDeviceOwnerApp(context.packageName)) return

        when (intent.action) {
            Intent.ACTION_PACKAGE_ADDED,
            Intent.ACTION_PACKAGE_REPLACED -> {
                val addedPackage = intent.data?.schemeSpecificPart
                if (addedPackage != null && AppBlocklist.isBlocked(context, addedPackage)) {
                    AppBlocklist.blockPackages(context, dpm, admin, arrayOf(addedPackage))
                }
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // Safety net: re-assert all restrictions in case the process died while an
                // install session had DISALLOW_INSTALL_UNKNOWN_SOURCES lifted.
                DumbphoneDeviceAdminReceiver.applyUserRestrictions(context, dpm, admin)

                // Run the sweep on WorkManager's background thread instead of this receiver.
                AppEnforcementWorker.schedule(context, delayMinutes = 0)

                val appContext = context.applicationContext
                val userManager = appContext.getSystemService(Context.USER_SERVICE) as? UserManager
                if (userManager == null || userManager.isUserUnlocked) {
                    try {
                        HostsSyncWorker.schedule(appContext)
                    } catch (_: IllegalStateException) {}
                    DnsFailoverWorker.schedule(appContext)
                }

                val pendingResult = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        PrivateDnsManager.enforceDefaultDns(appContext)
                    } finally {
                        pendingResult.finish()
                    }
                }
            }
        }
    }
}
