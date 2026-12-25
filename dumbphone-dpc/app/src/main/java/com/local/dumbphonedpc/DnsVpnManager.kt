package com.local.dumbphonedpc

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.io.File

/**
 * Device Owner enforcement for the local DNS VPN.
 *
 * `setAlwaysOnVpnPackage(..., ALWAYS_ON_VPN_LOCKDOWN)` means: only this
 * app's VPN may run, and if it is down, the device has no network at all.
 * That is what makes the network depend on our VPN. Remote Private DNS is
 * switched to Opportunistic (no public API sets it Off), so system DNS
 * queries go to the VPN alias addresses and are filtered locally.
 */
object DnsVpnManager {
    private const val PREFS_NAME = "dns_vpn"
    private const val KEY_RUNNING = "running"
    private const val KEY_LAST_START = "last_start"
    private const val KEY_DIAG = "diag"
    private const val KEY_EXTERNAL_VPN_MODE = "external_vpn_mode"
    private const val KEY_EXTERNAL_VPN_GRACE_UNTIL = "external_vpn_grace_until"
    private const val KEY_VPN_OFF = "vpn_off"
    private const val STALE_MS = 10 * 60_000L
    const val EXTERNAL_VPN_GRACE_MS = 2 * 60_000L

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Last loop state, surfaced in the UI so the phone can report problems without adb. */
    fun setDiag(context: Context, msg: String) {
        prefs(context).edit().putString(KEY_DIAG, "${System.currentTimeMillis()}|$msg").apply()
    }

    fun diag(context: Context): String? = prefs(context).getString(KEY_DIAG, null)

    fun setRunning(context: Context, running: Boolean) {
        prefs(context).edit()
            .putBoolean(KEY_RUNNING, running)
            .putLong(KEY_LAST_START, if (running) System.currentTimeMillis() else 0)
            .apply()
    }

    fun isRunning(context: Context): Boolean = prefs(context).getBoolean(KEY_RUNNING, false)

    fun heartbeatAgeMs(context: Context): Long? {
        val file = File(context.applicationContext.filesDir, "dns_vpn_heartbeat")
        if (!file.isFile) return null
        val ts = file.readText().trim().toLongOrNull() ?: return null
        return (System.currentTimeMillis() - ts).coerceAtLeast(0)
    }

    /** True if the service thinks it is up but the tun loop has gone quiet. */
    fun isStale(context: Context): Boolean {
        if (!isRunning(context)) return true
        val age = heartbeatAgeMs(context) ?: return false
        return age > STALE_MS
    }

    /** True once a usable hosts file has been downloaded at least once. */
    fun hostsReady(context: Context): Boolean {
        val file = File(context.applicationContext.filesDir, "hosts.txt")
        return file.isFile && file.length() >= 1024 * 1024
    }

    /** True when the built-in VPN is persistently disabled in favour of filtered Private DNS. */
    fun isVpnOff(context: Context): Boolean =
        prefs(context).getBoolean(KEY_VPN_OFF, false)

    fun setVpnOff(context: Context, off: Boolean) {
        val appContext = context.applicationContext
        prefs(appContext).edit()
            .putBoolean(KEY_VPN_OFF, off)
            .putBoolean(KEY_EXTERNAL_VPN_MODE, false)
            .putLong(KEY_EXTERNAL_VPN_GRACE_UNTIL, 0L)
            .apply()
        if (off) {
            stop(appContext)
            setRunning(appContext, false)
        }
        enforce(appContext)
    }

    /** True while de-goop stepped aside for a third-party VPN (strict remote DNS active). */
    fun isExternalVpnMode(context: Context): Boolean =
        prefs(context).getBoolean(KEY_EXTERNAL_VPN_MODE, false)

    fun externalVpnGraceUntil(context: Context): Long =
        prefs(context).getLong(KEY_EXTERNAL_VPN_GRACE_UNTIL, 0L)

    fun clearExternalVpnGrace(context: Context) {
        prefs(context).edit().putLong(KEY_EXTERNAL_VPN_GRACE_UNTIL, 0L).apply()
    }

    /** True if any Android VPN transport is currently up. Only meaningful as an
     *  "external" VPN when [isExternalVpnMode] is true (our own service is stopped). */
    @Suppress("DEPRECATION")
    fun hasActiveVpnTransport(context: Context): Boolean {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE)
            as? ConnectivityManager ?: return false
        return try {
            cm.allNetworks.any { network ->
                cm.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Switch to strict remote Private DNS ([PrivateDnsManager.SOCIAL_HOST]) and
     * release always-on VPN lockdown so the user can connect another VPN app.
     * Strict DNS is applied FIRST; if it fails to apply (or API < Q / not DO),
     * lockdown is NOT dropped.
     *
     * Note: WhatsApp and Signal are NOT excluded while strict remote DNS is active.
     */
    fun enableExternalVpnMode(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        if (isVpnOff(context)) return false
        val appContext = context.applicationContext
        val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            ?: return false
        if (!dpm.isDeviceOwnerApp(appContext.packageName)) return false
        val applied = try {
            try { if (DnsRust.available()) DnsRust.nativeSetAllowDot(true) } catch (_: Throwable) {}
            PrivateDnsManager.setHostPublic(appContext, PrivateDnsManager.SOCIAL_HOST)
        } finally {
            try { if (DnsRust.available()) DnsRust.nativeSetAllowDot(false) } catch (_: Throwable) {}
        }
        if (!applied) {
            setDiag(appContext, "failed to set strict remote DNS; kept local VPN")
            return false
        }
        prefs(appContext).edit()
            .putBoolean(KEY_EXTERNAL_VPN_MODE, true)
            .putLong(KEY_EXTERNAL_VPN_GRACE_UNTIL, System.currentTimeMillis() + EXTERNAL_VPN_GRACE_MS)
            .apply()
        try {
            val admin = DumbphoneDeviceAdminReceiver.getComponentName(appContext)
            dpm.setAlwaysOnVpnPackage(admin, null, false)
        } catch (_: Exception) {}
        stop(appContext)
        setDiag(appContext, "external VPN mode active (strict remote DNS)")
        return true
    }

    /** Exit external VPN mode and immediately restore the local DNS VPN. */
    fun disableExternalVpnMode(context: Context) {
        val appContext = context.applicationContext
        prefs(appContext).edit()
            .putBoolean(KEY_EXTERNAL_VPN_MODE, false)
            .putLong(KEY_EXTERNAL_VPN_GRACE_UNTIL, 0L)
            .apply()
        setDiag(appContext, "returning to local DNS VPN")
        enforce(appContext)
    }

    /** Packages that must bypass the VPN/lockdown (Android Auto + its GMS transport). */
    private fun vpnExclusions(context: Context): Set<String> =
        DnsConfig.VPN_EXCLUDED_PACKAGES.filterTo(linkedSetOf()) { pkg ->
            try { context.packageManager.getPackageInfo(pkg, 0); true } catch (_: Exception) { false }
        }

    /** Re-assert lockdown policy, disable remote Private DNS, start the VPN.
     *  When external VPN mode is active, keeps enforcing strict remote Private DNS
     *  until the other VPN disconnects (after the initial grace window). */
    fun enforce(context: Context) {
        val appContext = context.applicationContext
        if (isVpnOff(appContext)) {
            enforceFilteredDnsOnly(appContext)
            return
        }
        if (isExternalVpnMode(appContext)) {
            val graceActive = System.currentTimeMillis() < externalVpnGraceUntil(appContext)
            if (hasActiveVpnTransport(appContext) || graceActive) {
                PrivateDnsManager.setHostPublic(appContext, PrivateDnsManager.SOCIAL_HOST)
                return
            }
            // No external VPN connected and grace period elapsed: auto-revert.
            prefs(appContext).edit()
                .putBoolean(KEY_EXTERNAL_VPN_MODE, false)
                .putLong(KEY_EXTERNAL_VPN_GRACE_UNTIL, 0L)
                .apply()
            setDiag(appContext, "external VPN gone — restored local DNS VPN")
        }
        val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        if (dpm != null && dpm.isDeviceOwnerApp(appContext.packageName)) {
            // Always register as the always-on VPN package: that is what
            // bypasses user consent for establish(). Lockdown is only armed
            // once a hosts file exists — lockdown with a down VPN kills all
            // traffic, which would deadlock the first hosts download on a
            // fresh install (VPN waits for hosts, hosts download waits for
            // VPN). Non-lockdown always-on does NOT block traffic while the
            // VPN is down, so bootstrap still works.
            try {
                val admin = DumbphoneDeviceAdminReceiver.getComponentName(appContext)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    // 4-arg overload (API 29): keep AA/GMS out of lockdown routing too.
                    // Lockdown is only armed once hosts exist (see note above).
                    dpm.setAlwaysOnVpnPackage(admin, appContext.packageName, hostsReady(appContext), vpnExclusions(appContext))
                } else {
                    // Pre-Q/Pre-P: only 2-arg overload exists (removed from
                    // newer stubs), so go through reflection.
                    val m = dpm.javaClass.getMethod(
                        "setAlwaysOnVpnPackage",
                        android.content.ComponentName::class.java, String::class.java
                    )
                    m.invoke(dpm, admin, appContext.packageName)
                }
            } catch (_: Exception) {}
            PrivateDnsManager.setOpportunisticPublic(appContext)
        }
        start(appContext)
    }

    private fun clearAlwaysOnVpn(context: Context) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            ?: return
        if (!dpm.isDeviceOwnerApp(context.packageName)) return
        try {
            val admin = DumbphoneDeviceAdminReceiver.getComponentName(context)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                dpm.setAlwaysOnVpnPackage(admin, null, false)
            } else {
                val m = dpm.javaClass.getMethod(
                    "setAlwaysOnVpnPackage",
                    android.content.ComponentName::class.java, String::class.java
                )
                m.invoke(dpm, admin, null)
            }
        } catch (_: Exception) {}
    }

    private fun enforceFilteredDnsOnly(context: Context) {
        clearAlwaysOnVpn(context)
        val applied = PrivateDnsManager.setHostPublic(context, PrivateDnsManager.FILTERED_HOST)
        setDiag(
            context,
            if (applied) "VPN off — filtered Private DNS active (${PrivateDnsManager.FILTERED_HOST})"
            else "VPN off — could not apply filtered Private DNS"
        )
        stop(context)
        setRunning(context, false)
    }

    fun start(context: Context) {
        if (isVpnOff(context)) return
        try {
            val intent = Intent(context.applicationContext, DnsVpnService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.applicationContext.startForegroundService(intent)
            } else {
                context.applicationContext.startService(intent)
            }
        } catch (_: Exception) {}
    }

    /** Force the tun loop to re-establish (used after hosts refresh / stale detection). */
    fun restart(context: Context) {
        if (isVpnOff(context)) return
        try {
            val intent = Intent(context.applicationContext, DnsVpnService::class.java)
                .setAction(DnsVpnService.ACTION_RESTART)
            context.applicationContext.startService(intent)
        } catch (_: Exception) {}
    }

    fun stop(context: Context) {
        try {
            val intent = Intent(context.applicationContext, DnsVpnService::class.java)
                .setAction(DnsVpnService.ACTION_STOP)
            context.applicationContext.startService(intent)
        } catch (_: Exception) {}
    }
}
