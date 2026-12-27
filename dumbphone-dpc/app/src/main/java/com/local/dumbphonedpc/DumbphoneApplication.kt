package com.local.dumbphonedpc

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Application entry point observing network and VPN changes to enforce DNS policy. */
class DumbphoneApplication : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            appScope.launch(Dispatchers.IO) {
                PrivateDnsManager.enforceDefaultDns(applicationContext)
                try { HostsSyncWorker.schedule(applicationContext); HostsSyncWorker.syncNow(applicationContext) } catch (_: IllegalStateException) {}
                DnsFailoverWorker.schedule(applicationContext)
            }
        }
    }

    // Watches third-party VPN lifecycle so external VPN mode reverts automatically
    // once the user disconnects their VPN (with a short delay to tolerate server switches).
    private val vpnCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            appScope.launch(Dispatchers.IO) {
                if (DnsVpnManager.isExternalVpnMode(applicationContext)) {
                    DnsVpnManager.clearExternalVpnGrace(applicationContext)
                    PrivateDnsManager.setHostPublic(applicationContext, PrivateDnsManager.SOCIAL_HOST)
                }
            }
        }

        override fun onLost(network: Network) {
            appScope.launch(Dispatchers.IO) {
                if (!DnsVpnManager.isExternalVpnMode(applicationContext)) return@launch
                delay(10_000L)
                if (DnsVpnManager.isExternalVpnMode(applicationContext) &&
                    !DnsVpnManager.hasActiveVpnTransport(applicationContext) &&
                    System.currentTimeMillis() >= DnsVpnManager.externalVpnGraceUntil(applicationContext)
                ) {
                    DnsVpnManager.disableExternalVpnMode(applicationContext)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        try { ChromePolicyManager.applyChromePolicies(applicationContext) } catch (_: Exception) {}
        try { UsagePromptWorker.schedule(applicationContext) } catch (_: Exception) {}
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        try {
            cm?.registerDefaultNetworkCallback(networkCallback)
        } catch (_: Exception) {}
        try {
            val vpnRequest = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm?.registerNetworkCallback(vpnRequest, vpnCallback)
        } catch (_: Exception) {}
    }
}
