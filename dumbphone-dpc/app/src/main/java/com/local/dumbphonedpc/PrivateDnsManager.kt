package com.local.dumbphonedpc

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.os.Build

/**
 * Private DNS modes:
 *  - UNLOCKED (default): AdGuard adblock-only — ads/porn/fake news blocked, messaging allowed.
 *  - SOFT LOCK: social blocking (Control D) active, but the user can request timed unlock
 *    windows for messaging. First window is 5 minutes, then a break of double that (10 min).
 *    Each use doubles both the window and the break (10/20, 20/40, 40/80, ...), capped at
 *    one year. State persists in app preferences.
 *  - PERMA LOCK: social blocking permanently; the lock button never returns.
 */
object PrivateDnsManager {
    const val SOCIAL_HOST = "no-ads-malware-porn-gambling-social.freedns.controld.com"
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
        setHost(context, SOCIAL_HOST)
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
        setHost(context, SOCIAL_HOST)
    }

    /**
     * Start an unlock window if the cooldown has passed.
     * Returns the window length in minutes, or -1 if still cooling down.
     * Doubles the durations for next time, capped at one year.
     */
    fun startSoftWindow(context: Context): Long {
        val now = System.currentTimeMillis()
        if (now < nextAllowed(context)) return -1
        val useMin = useMinutes(context)
        val breakMin = (useMin * 2).coerceAtMost(YEAR_MIN)
        val windowEnd = now + useMin * 60_000L
        prefs(context).edit()
            .putLong(KEY_WINDOW_END, windowEnd)
            .putLong(KEY_NEXT_ALLOWED, windowEnd + breakMin * 60_000L)
            .putLong(KEY_USE_MIN, (useMin * 2).coerceAtMost(YEAR_MIN))
            .apply()
        setHost(context, ADBLOCK_HOST)
        return useMin
    }

    /** Normal enforcement, derived from persisted state. */
    fun enforceDefaultDns(context: Context) {
        when {
            isLocked(context) -> setHost(context, SOCIAL_HOST)
            isSoftLocked(context) -> {
                val active = System.currentTimeMillis() < windowEnd(context)
                setHost(context, if (active) ADBLOCK_HOST else SOCIAL_HOST)
            }
            else -> setHost(context, ADBLOCK_HOST)
        }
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
