package com.local.dumbphonedpc

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build

/**
 * Legacy remote Private DNS modes. Superseded by the local DNS VPN
 * ([DnsVpnManager]): all lock/soft-lock entry points now enforce the
 * always-on local DNS VPN instead of switching to a remote DNS host.
 * The old helpers are kept so existing call sites compile; [setHost] is
 * only used for the opportunistic reset.
 */
object PrivateDnsManager {
    const val SOCIAL_HOST = "no-ads-malware-porn-gambling-social.freedns.controld.com"
    const val FILTERED_HOST = "no-ads-malware-porn-gambling.freedns.controld.com"
    const val ADBLOCK_HOST = "dns.adguard-dns.com"

    private const val PREFS_NAME = "dns_lock"
    private const val KEY_LOCKED = "locked"
    private const val KEY_SOFT = "soft_lock"
    private const val KEY_USE_MIN = "use_minutes"
    private const val KEY_NEXT_ALLOWED = "next_allowed"
    private const val KEY_WINDOW_END = "window_end"
    private const val YEAR_MIN = 365L * 24 * 60

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ---- perma lock ----
    fun isLocked(context: Context): Boolean = prefs(context).getBoolean(KEY_LOCKED, false)

    fun lock(context: Context) {
        prefs(context).edit().putBoolean(KEY_LOCKED, true).apply()
        DnsVpnManager.enforce(context)
    }

    // ---- soft lock ----
    fun isSoftLocked(context: Context): Boolean =
        !isLocked(context) && prefs(context).getBoolean(KEY_SOFT, false)

    fun useMinutes(context: Context): Long = prefs(context).getLong(KEY_USE_MIN, 5)
    fun nextAllowed(context: Context): Long = prefs(context).getLong(KEY_NEXT_ALLOWED, 0)
    fun windowEnd(context: Context): Long = prefs(context).getLong(KEY_WINDOW_END, 0)

    fun enableSoftLock(context: Context) {
        prefs(context).edit()
            .putBoolean(KEY_SOFT, true)
            .putLong(KEY_USE_MIN, 5)
            .putLong(KEY_NEXT_ALLOWED, 0)
            .putLong(KEY_WINDOW_END, 0)
            .apply()
        DnsVpnManager.enforce(context)
    }

    fun startSoftWindow(context: Context): Long {
        // No remote-DNS unlock windows any more: the local VPN whitelists
        // Signal/WhatsApp permanently. Keep the signature for callers.
        return -1
    }

    /** Normal enforcement: always-on local DNS VPN, remote Private DNS off. */
    fun enforceDefaultDns(context: Context) {
        DnsVpnManager.enforce(context)
    }

    /** Public wrapper for DnsVpnManager (no custom remote DNS host). */
    fun setOpportunisticPublic(context: Context) = setOpportunistic(context)

    /** Public wrapper for DnsVpnManager (strict remote DNS while an external VPN runs). */
    fun setHostPublic(context: Context, host: String): Boolean = setHost(context, host)

    private fun setOpportunistic(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val appContext = context.applicationContext
        val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            ?: return
        if (!dpm.isDeviceOwnerApp(appContext.packageName)) return
        try {
            dpm.setGlobalPrivateDnsModeOpportunistic(
                DumbphoneDeviceAdminReceiver.getComponentName(appContext)
            )
        } catch (_: Exception) {}
    }

    private fun setHost(context: Context, host: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val appContext = context.applicationContext
        val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            ?: return false
        if (!dpm.isDeviceOwnerApp(appContext.packageName)) return false
        return try {
            val res = dpm.setGlobalPrivateDnsModeSpecifiedHost(
                DumbphoneDeviceAdminReceiver.getComponentName(appContext), host
            )
            res == DevicePolicyManager.PRIVATE_DNS_SET_NO_ERROR
        } catch (_: Exception) {
            false
        }
    }
}
