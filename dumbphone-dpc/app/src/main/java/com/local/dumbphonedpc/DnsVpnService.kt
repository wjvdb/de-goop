package com.local.dumbphonedpc

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.File

/**
 * Userspace-relay VPN: the builder adds a virtual address, a `/32` route +
 * DNS server entry per upstream alias, and a default route into the tun.
 * Apps bind to the VPN network (it out-scores Wi-Fi), so without the
 * default route their TCP would have nowhere to go. The Rust loop
 * filters DNS and relays all other traffic out via the physical network
 * (protected sockets). Android Auto (Gearhead), WhatsApp, and Signal are
 * explicitly disallowed from the VPN.
 *
 * The blocking packet loop runs in Rust ([DnsRust.nativeRunVpn]); this
 * service owns establishment, the reconnect loop with backoff, and a
 * heartbeat file the 15-minute [DnsFailoverWorker] uses to detect a stale
 * tunnel and force a reconnect.
 */
class DnsVpnService : VpnService() {

    private var loopThread: Thread? = null
    @Volatile private var stopping = false
    @Volatile private var restartRequested = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    /** Native stop, guarded: a missing .so must never crash the process. */
    private fun safeNativeStop() {
        try {
            if (DnsRust.available()) DnsRust.nativeStop()
        } catch (_: Throwable) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (DnsVpnManager.isVpnOff(this)) {
            stopping = true
            safeNativeStop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                stopping = true
                safeNativeStop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESTART -> {
                restartRequested = true
                safeNativeStop()
                // If the loop thread already died, restart it here; otherwise
                // it re-establishes itself once the native loop returns.
                if (loopThread == null || !loopThread!!.isAlive) {
                    stopping = false
                    loopThread = Thread({ runLoop() }, "degoop-dns-vpn").apply { isDaemon = true; start() }
                }
                return START_STICKY
            }
            ACTION_DIAG -> {
                try {
                    if (DnsRust.available()) Log.i(TAG, "TRACE:\n${DnsRust.nativeGetTrace()}")
                } catch (e: Throwable) { Log.w(TAG, "diag dump failed", e) }
                return START_STICKY
            }
        }
        startForeground(NOTIFICATION_ID, buildNotification())
        DnsVpnManager.setRunning(this, true)
        if (loopThread == null || !loopThread!!.isAlive) {
            stopping = false
            loopThread = Thread({ runLoop() }, "degoop-dns-vpn").apply { isDaemon = true; start() }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    override fun onRevoke() {
        if (DnsVpnManager.isVpnOff(this)) return
        restartRequested = true
        safeNativeStop()
    }

    override fun onDestroy() {
        stopping = true
        safeNativeStop()
        DnsVpnManager.setRunning(this, false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun runLoop() {
        var backoffMs = 5_000L
        while (!stopping) {
            if (DnsVpnManager.isVpnOff(this)) {
                stopping = true
                break
            }
            try {
                if (!DnsRust.available()) {
                    Log.w(TAG, "libdegoop_dns.so unavailable for this ABI, retrying in 30s")
                    sleep(30_000)
                    continue
                }
                // No hosts-size gate: on a fresh install the VPN must come
                // up with an empty (allow-all) blocklist first, otherwise
                // the hosts download itself can never run under lockdown.
                // The blocklist is reloaded on every (re)establish.
                DnsRust.nativeLoadBlocklist(File(filesDir, "hosts.txt").absolutePath)
                val pfd = establish()
                if (pfd == null) {
                    Log.w(TAG, "establish() returned null, retrying in ${backoffMs}ms")
                    DnsVpnManager.setDiag(this, "establish() returned null (consent?) — retrying")
                    sleep(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(120_000)
                    continue
                }
                Log.i(TAG, "VPN up (${DnsRust.nativeBlocklistCount()} rules)")
                DnsVpnManager.setDiag(this, "VPN up, ${DnsRust.nativeBlocklistCount()} rules")
                DnsVpnManager.setRunning(this, true)
                backoffMs = 5_000L
                try {
                    DnsRust.nativeRunVpn(
                        pfd.fd,
                        DnsConfig.UPSTREAMS.mapIndexed { i, _ -> DnsConfig.aliasFor(i) }.joinToString(","),
                        DnsConfig.UPSTREAMS.joinToString(","),
                        File(filesDir, "dns_vpn_heartbeat").absolutePath,
                        this
                    )
                } finally {
                    try { pfd.close() } catch (_: Exception) {}
                }
                if (stopping) break
                if (restartRequested) {
                    restartRequested = false
                    Log.i(TAG, "Restart requested, re-establishing immediately")
                    continue
                }
                Log.w(TAG, "Tun loop exited, reconnecting in ${backoffMs}ms")
                DnsVpnManager.setDiag(this, "tun loop exited (fd error?) — reconnecting")
                sleep(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(120_000)
            } catch (e: Throwable) {
                Log.w(TAG, "VPN loop error", e)
                DnsVpnManager.setDiag(this, "loop error: ${e.javaClass.simpleName}: ${e.message}")
                sleep(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(120_000)
            }
        }
        DnsVpnManager.setRunning(this, false)
    }

    private fun establish(): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession("de-goop DNS")
            .addAddress(DnsConfig.VIRTUAL_ADDRESS, 32)
            // Default route into the tun: without it the VPN network
            // out-scores WiFi and apps pick it for TCP too, then die with
            // no route. The Rust loop relays non-DNS traffic out via the
            // physical network.
            .addRoute("0.0.0.0", 0)
            .setMtu(1500)
            .setBlocking(true)
            .allowBypass()
            .allowFamily(android.system.OsConstants.AF_INET)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }
        DnsConfig.UPSTREAMS.forEachIndexed { index, _ ->
            val alias = DnsConfig.aliasFor(index)
            builder.addDnsServer(alias).addRoute(alias, 32)
        }
        for (pkg in DnsConfig.VPN_EXCLUDED_PACKAGES) {
            try { builder.addDisallowedApplication(pkg) } catch (_: Exception) {}
        }
        val pending = PendingIntent.getActivity(
            this, 0,
            packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return try {
            builder.setConfigureIntent(pending).establish()
        } catch (e: Exception) {
            Log.w(TAG, "establish failed", e)
            null
        }
    }

    private fun sleep(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "Local DNS filter", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Always-on local DNS blocking (de-goop)" }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.ic_dialog_info)
            .setContentTitle("de-goop DNS filter active")
            .setContentText("Local DNS blocking on (Signal/WhatsApp allowed)")
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "DnsVpnService"
        const val ACTION_STOP = "com.local.dumbphonedpc.DNS_VPN_STOP"
        const val ACTION_RESTART = "com.local.dumbphonedpc.DNS_VPN_RESTART"
        const val ACTION_DIAG = "com.local.dumbphonedpc.DNS_VPN_DIAG"
        private const val CHANNEL_ID = "degoop_dns_vpn"
        private const val NOTIFICATION_ID = 1001
    }
}
