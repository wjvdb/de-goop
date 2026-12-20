package com.local.dumbphonedpc

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build

/**
 * Private DNS has two modes with a one-way enrollment lock:
 *  - UNLOCKED (default after provisioning): AdGuard adblock-only — blocks ads, porn and
 *    fake-news/malware domains, while messaging domains (whatsapp.com, signal.org, ...)
 *    resolve so WhatsApp/Signal signup works.
 *  - LOCKED (after the user presses Lock): Control D social filter — additionally blocks
 *    social media sites at DNS level, everywhere including Chrome.
 *
 * The lock is permanent: once engaged it is stored in app preferences and the Lock button
 * never becomes available again. (Clearing the app's data would reset it.)
 */
object PrivateDnsManager {
    const val SOCIAL_HOST = "no-ads-malware-porn-gambling-social.freedns.controld.com"
    const val ADBLOCK_HOST = "dns.adguard-dns.com"

    private const val PREFS_NAME = "dns_lock"
    private const val KEY_LOCKED = "locked"

    fun isLocked(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_LOCKED, false)
    }

    /** Normal enforcement: social blocking once locked, adblock-only while unlocked. */
    fun enforceDefaultDns(context: Context) {
        setHost(context, if (isLocked(context)) SOCIAL_HOST else ADBLOCK_HOST)
    }

    /** Permanently engage social blocking. One-way; the Lock button is removed afterwards. */
    fun lock(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_LOCKED, true).apply()
        setHost(context, SOCIAL_HOST)
    }

    private fun setHost(context: Context, host: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val appContext = context.applicationContext
        val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            ?: return
        if (!dpm.isDeviceOwnerApp(appContext.packageName)) return
        try {
            dpm.setGlobalPrivateDnsModeSpecifiedHost(
                DumbphoneDeviceAdminReceiver.getComponentName(appContext), host
            )
        } catch (_: Exception) {}
    }
}
