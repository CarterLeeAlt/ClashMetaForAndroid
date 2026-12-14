package com.github.kr328.clash.service.clash.module

import android.app.Service
import android.net.*
import android.os.Build
import androidx.core.content.getSystemService
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.core.Clash
import com.github.kr328.clash.service.util.asSocketAddressText
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class NetworkObserveModule(service: Service) : Module<Network?>(service) {
    private val connectivity = service.getSystemService<ConnectivityManager>()!!
    private val tracker = NetworkStateTracker<Network>()
    private val changes = Channel<NetworkStateTracker<Network>.() -> NetworkStateTracker.Change<Network>?>(
        Channel.UNLIMITED
    )
    private val requiredCapabilities = buildList {
        add(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        add(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        add(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        add(NetworkCapabilities.NET_CAPABILITY_TRUSTED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) add(NetworkCapabilities.NET_CAPABILITY_FOREGROUND)
    }
    private val request = NetworkRequest.Builder().apply {
        requiredCapabilities.forEach { addCapability(it) }
    }.build()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            changes.trySend {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    onAvailable(network)
                } else {
                    // Initial capability and link callbacks are only guaranteed starting at API 26.
                    onAvailable(
                        network,
                        readConnectivity { connectivity.getNetworkCapabilities(network) }?.toCandidateCapabilities(),
                        readConnectivity { connectivity.getLinkProperties(network) }?.toCandidateLink(),
                    )
                }
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val capabilities = networkCapabilities.toCandidateCapabilities()
            changes.trySend { onCapabilitiesChanged(network, capabilities) }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val link = linkProperties.toCandidateLink()
            changes.trySend { onLinkPropertiesChanged(network, link) }
        }

        override fun onLosing(network: Network, maxMsToLive: Int) {
            changes.trySend { onLosing(network, maxMsToLive) }
        }

        override fun onLost(network: Network) {
            changes.trySend { onLost(network) }
        }

        override fun onUnavailable() {
            changes.trySend { onUnavailable() }
        }
    }

    private fun register(): Boolean {
        Log.i("NetworkObserve start register")
        return try {
            connectivity.registerNetworkCallback(request, callback)

            true
        } catch (e: Exception) {
            Log.w("NetworkObserve register failed", e)

            false
        }
    }

    private fun unregister() {
        Log.i("NetworkObserve start unregister")
        try {
            connectivity.unregisterNetworkCallback(callback)
        } catch (e: Exception) {
            Log.w("NetworkObserve unregister failed", e)
        }
    }

    private inline fun <T> readConnectivity(read: () -> T): T? = try {
        read()
    } catch (e: SecurityException) {
        Log.w("NetworkObserve connectivity snapshot failed", e)
        null
    }

    private fun NetworkCapabilities.isUnderlyingInternet(): Boolean =
        !hasTransport(NetworkCapabilities.TRANSPORT_VPN) && requiredCapabilities.all { hasCapability(it) }

    private fun NetworkCapabilities.toCandidateCapabilities(): NetworkStateTracker.Capabilities {
        val transport = when {
            hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkStateTracker.Transport.Wifi
            hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkStateTracker.Transport.Ethernet
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hasTransport(NetworkCapabilities.TRANSPORT_USB) ->
                NetworkStateTracker.Transport.Usb
            hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> NetworkStateTracker.Transport.Bluetooth
            hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkStateTracker.Transport.Cellular
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM && hasTransport(NetworkCapabilities.TRANSPORT_SATELLITE) ->
                NetworkStateTracker.Transport.Satellite
            else -> NetworkStateTracker.Transport.Other
        }
        val validated = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        return NetworkStateTracker.Capabilities(transport, validated, isUnderlyingInternet())
    }

    private fun LinkProperties.toCandidateLink() = NetworkStateTracker.Link(
        ready = linkAddresses.isNotEmpty() && routes.any { it.isDefaultRoute },
        dns = dnsServers.map { it.asSocketAddressText(53) }.distinct(),
    )

    @Suppress("DEPRECATION")
    private fun noUnderlyingNetwork(): Boolean = readConnectivity {
        // A null capability snapshot is inconclusive, so wait for callback evidence.
        connectivity.allNetworks.none { connectivity.getNetworkCapabilities(it)?.isUnderlyingInternet() != false }
    } == true

    private fun notifyNetworkChanged(change: NetworkStateTracker.Change<Network>) {
        Log.i("NetworkObserve state=${change.state} network=${change.activeNetwork} generationChanged=${change.generationChanged} dns=${change.dns}")
        Clash.notifyNetworkChanged(change.state, change.generationChanged, change.dns)
    }

    override suspend fun run() = coroutineScope {
        var registered = false
        var losingRecheck: Job? = null
        try {
            registered = register()
            if (!registered) return@coroutineScope

            // The passive callback does not report an initially empty network set.
            if (noUnderlyingNetwork()) changes.trySend { onUnavailable() }
            for (event in changes) {
                val change = event(tracker)
                losingRecheck?.cancel()
                losingRecheck = tracker.nextLosingRecheckDelayMs()?.let { delayMs ->
                    launch {
                        delay(delayMs)
                        changes.trySend { recheckLosingNetworks() }
                    }
                }
                if (change == null) continue
                notifyNetworkChanged(change)
                if (change.activeNetworkChanged) enqueueEvent(change.activeNetwork)
            }
        } finally {
            losingRecheck?.cancel()
            withContext(NonCancellable) {
                changes.close()
                if (registered) unregister()
                notifyNetworkChanged(tracker.stop())
            }
        }
    }
}
