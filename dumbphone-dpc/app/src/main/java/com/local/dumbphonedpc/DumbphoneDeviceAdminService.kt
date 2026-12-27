package com.local.dumbphonedpc

import android.app.admin.DeviceAdminService
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat

/**
 * Persistent Device Owner service keeping a runtime PACKAGE_ADDED receiver active
 * across Android 8+ where implicit manifest package broadcasts are restricted.
 */
class DumbphoneDeviceAdminService : DeviceAdminService() {
    private var packageReceiver: PackageChangeReceiver? = null

    override fun onCreate() {
        super.onCreate()
        val receiver = PackageChangeReceiver()
        val filter = IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply {
            addDataScheme("package")
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        packageReceiver = receiver
    }

    override fun onDestroy() {
        packageReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {}
        }
        packageReceiver = null
        super.onDestroy()
    }
}
