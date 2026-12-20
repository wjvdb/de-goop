package com.local.dumbphonedpc

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.os.Build
import android.os.Bundle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Completes Android 12+ setup wizard policy compliance verification synchronously. */
class PolicyComplianceActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            DevicePolicyManager.ACTION_ADMIN_POLICY_COMPLIANCE == intent?.action
        ) {
            val appContext = applicationContext
            DumbphoneDeviceAdminReceiver.applySyncPolicies(appContext)
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    PrivateDnsManager.enforceDefaultDns(appContext)
                } finally {
                    runOnUiThread {
                        setResult(RESULT_OK)
                        finish()
                    }
                }
            }
        } else {
            setResult(RESULT_CANCELED)
            finish()
        }
    }
}
