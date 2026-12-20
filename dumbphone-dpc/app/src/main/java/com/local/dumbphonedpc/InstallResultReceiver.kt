package com.local.dumbphonedpc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.widget.Toast

/** Receives PackageInstaller commit outcomes and notifies AppManagerActivity. */
class InstallResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val packageName = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME) ?: ""
        val statusMsg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""

        // No matter how this session ends (confirmed, cancelled, failed, or still pending),
        // re-lock unknown sources — it was lifted in ApkInstaller for this session only.
        DumbphoneDeviceAdminReceiver.restoreUnknownSourcesRestriction(context)

        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
            Toast.makeText(context, "Install needs confirmation", Toast.LENGTH_LONG).show()
            if (confirmIntent != null) {
                confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    context.startActivity(confirmIntent)
                } catch (e: Exception) {
                    Toast.makeText(
                        context,
                        "Cannot open installer confirmation: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
            return
        }

        val success = status == PackageInstaller.STATUS_SUCCESS
        val message = if (success) {
            "Installed $packageName"
        } else {
            "Install failed ($status): $statusMsg"
        }

        Toast.makeText(context, message, Toast.LENGTH_LONG).show()

        val updateIntent = Intent(ACTION_INSTALL_RESULT).apply {
            setPackage(context.packageName)
            putExtra(EXTRA_SUCCESS, success)
            putExtra(EXTRA_PACKAGE_NAME, packageName)
            putExtra(EXTRA_MESSAGE, message)
        }
        context.sendBroadcast(updateIntent)
    }

    companion object {
        const val ACTION_INSTALL_RESULT = "com.local.dumbphonedpc.INSTALL_RESULT"
        const val EXTRA_SUCCESS = "success"
        const val EXTRA_PACKAGE_NAME = "packageName"
        const val EXTRA_MESSAGE = "message"
    }
}
