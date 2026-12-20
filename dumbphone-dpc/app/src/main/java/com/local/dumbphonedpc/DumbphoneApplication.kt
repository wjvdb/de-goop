package com.local.dumbphonedpc

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Application entry point observing default network availability to trigger Private DNS failover. */
class DumbphoneApplication : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            appScope.launch(Dispatchers.IO) {
                PrivateDnsManager.enforceDefaultDns(applicationContext)
                DnsFailoverWorker.schedule(applicationContext)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        try {
            cm?.registerDefaultNetworkCallback(networkCallback)
        } catch (_: Exception) {}
    }
}
