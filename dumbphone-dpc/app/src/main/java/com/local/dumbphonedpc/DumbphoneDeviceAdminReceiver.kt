package com.local.dumbphonedpc

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.UserManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Device Owner receiver applying immediate lockdown policies upon provisioning. */
class DumbphoneDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        provision(context)
    }

    override fun onEnabled(context: Context, intent: Intent) {
        // Also provision here: `adb shell dpm set-device-owner` (and a plain
        // install + admin activation) reaches onEnabled, not
        // onProfileProvisioningComplete. Both paths must converge.
        provision(context)
    }

    private fun provision(context: Context) {
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        applySyncPolicies(appContext)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                PrivateDnsManager.enforceDefaultDns(appContext)
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        fun getComponentName(context: Context): ComponentName {
            return ComponentName(context.applicationContext, DumbphoneDeviceAdminReceiver::class.java)
        }

        fun applySyncPolicies(context: Context) {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return
            if (!dpm.isDeviceOwnerApp(context.packageName)) return
            val admin = getComponentName(context)

            try {
                dpm.setProfileName(admin, "Offline MDM Enforcer")
            } catch (_: Exception) {}

            applyUserRestrictions(context, dpm, admin)
            applyPostEnrollmentLockRequirement(dpm, admin)
            ChromePolicyManager.applyChromePolicies(context)

            // Defer the app-denylist sweep: running it synchronously here ANR'd the setup
            // wizard (hundreds of PackageManager IPC queries on the main thread) and left the
            // phone on a black screen. Two minutes after provisioning the wizard is long gone.
            AppEnforcementWorker.schedule(context, delayMinutes = 2)

            // Ensure periodic blocklist and Private DNS failover workers are scheduled
            HostsSyncWorker.schedule(context)
            HostsSyncWorker.syncNow(context)
            DnsFailoverWorker.schedule(context)
        }

        /**
         * Enforce a lock screen right after enrollment (post-installment).
         * QR provisioning must skip encryption at setup time or Android 10 devices refuse
         * QR enrollment entirely, so we enforce the lock screen via the device owner here.
         * A PIN satisfies this and also triggers device encryption on Android 10+.
         */
        fun applyPostEnrollmentLockRequirement(dpm: DevicePolicyManager, admin: ComponentName) {
            try {
                dpm.setPasswordQuality(admin, DevicePolicyManager.PASSWORD_QUALITY_NUMERIC)
                dpm.setPasswordMinimumLength(admin, 6)
            } catch (_: Exception) {}
        }

        /** Re-assert the full user-restriction set. */
        fun applyUserRestrictions(
            context: Context,
            dpm: DevicePolicyManager = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager,
            admin: ComponentName = getComponentName(context)
        ) {
            if (!dpm.isDeviceOwnerApp(context.packageName)) return
            // DISALLOW_INSTALL_APPS omitted to allow Play Store downloads
            val restrictions = arrayOf(
                UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES,
                UserManager.DISALLOW_SAFE_BOOT,
                UserManager.DISALLOW_FACTORY_RESET,
                UserManager.DISALLOW_ADD_USER,
                UserManager.DISALLOW_CONFIG_PRIVATE_DNS,
                UserManager.DISALLOW_DEBUGGING_FEATURES
            )
            for (res in restrictions) {
                try {
                    dpm.addUserRestriction(admin, res)
                } catch (_: Exception) {}
            }
        }

        /**
         * Temporarily lift the unknown-sources restriction so the system confirmation step
         * for a PackageInstaller session (which the DPC itself initiated) can pass. On this
         * Samsung build, sessions still reach the confirmation gate, and with the restriction
         * active every install — including the DPC's own updates — dies silently. Always pair
         * with [restoreUnknownSourcesRestriction] once the install result arrives.
         */
        fun liftUnknownSourcesRestriction(context: Context) {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return
            if (!dpm.isDeviceOwnerApp(context.packageName)) return
            try {
                dpm.clearUserRestriction(getComponentName(context), UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
            } catch (_: Exception) {}
        }

        fun restoreUnknownSourcesRestriction(context: Context) {
            val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return
            if (!dpm.isDeviceOwnerApp(context.packageName)) return
            try {
                dpm.addUserRestriction(getComponentName(context), UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
            } catch (_: Exception) {}
        }
    }
}
