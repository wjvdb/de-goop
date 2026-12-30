package com.local.dumbphonedpc

import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.util.Log

/**
 * Reports the result of a silent uninstall.
 *
 * As Device Owner the uninstall completes with no confirmation dialog, so this receiver only
 * has to handle failure: the uninstall session never used to be checked, so a refused or
 * partial uninstall left the app fully usable. Every branch out of here ends at the same
 * ladder — hide, then suspend — which is the last resort the remover falls back to.
 */
class PackageRemovalReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val packageName = intent.getStringExtra(EXTRA_TARGET_PACKAGE)
            ?: intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
            ?: return
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager ?: return
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        val admin = DumbphoneDeviceAdminReceiver.getComponentName(context)

        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
            PackageInstaller.STATUS_SUCCESS -> {
                // Success is not the same as gone. Uninstalling an app that shipped with the
                // phone and was later updated removes the *update* and leaves the factory build
                // installed, and the session reports success either way. From here that reads as
                // a removal; on the phone it is an app still in the launcher.
                if (AppRemover.isInstalled(context, packageName)) {
                    Log.w(TAG, "$packageName survived its uninstall; hiding or suspending it")
                    AppRemover.hideOrSuspend(context, dpm, admin, packageName)
                } else {
                    Log.i(TAG, "Uninstalled $packageName")
                }
            }
            else -> {
                Log.e(
                    TAG,
                    "Uninstall of $packageName failed with status " +
                        "${intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)}: " +
                        intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
                )
                AppRemover.hideOrSuspend(context, dpm, admin, packageName)
            }
        }
    }

    companion object {
        private const val TAG = "PackageRemoval"
        private const val EXTRA_TARGET_PACKAGE = "com.local.dumbphonedpc.TARGET_PACKAGE"

        fun pendingIntent(context: Context, packageName: String): PendingIntent {
            val intent = Intent(context, PackageRemovalReceiver::class.java)
                .putExtra(EXTRA_TARGET_PACKAGE, packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_IMMUTABLE else 0
            return PendingIntent.getBroadcast(context, packageName.hashCode(), intent, flags)
        }
    }
}
