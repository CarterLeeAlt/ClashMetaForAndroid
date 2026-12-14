package com.github.kr328.clash.service.clash.module

import com.github.kr328.clash.core.Clash.NetworkState

internal class NetworkStateTracker<N : Any>(private val now: () -> Long = System::currentTimeMillis) {
    enum class Transport { Wifi, Ethernet, Usb, Bluetooth, Cellular, Satellite, Other }

    data class Capabilities(val transport: Transport, val validated: Boolean, val eligible: Boolean = true)
    data class Link(val ready: Boolean, val dns: List<String>)

    data class Change<N>(
        val state: NetworkState,
        val generationChanged: Boolean,
        val dns: List<String>,
        val activeNetwork: N?,
        val activeNetworkChanged: Boolean,
    )

    private class Candidate {
        var available = false
        var capabilities: Capabilities? = null
        var link: Link? = null
        var losingUntilMs = 0L
    }

    private val candidates = linkedMapOf<N, Candidate>()
    private var state = NetworkState.Unknown
    private var activeNetwork: N? = null
    private var dns = emptyList<String>()

    private val preference = compareBy<Map.Entry<N, Candidate>> { it.value.losingUntilMs != 0L }
        .thenBy { it.value.capabilities?.validated != true }
        .thenBy { it.value.capabilities?.transport }
        .thenBy { it.key != activeNetwork }

    fun onAvailable(network: N, capabilities: Capabilities? = null, link: Link? = null): Change<N>? {
        val candidate = candidates.getOrPut(network, ::Candidate)
        candidate.available = true
        // On older Android versions, a snapshot can fill in properties absent from callbacks.
        if (candidate.capabilities == null) candidate.capabilities = capabilities
        if (candidate.link == null) candidate.link = link
        if ((capabilities ?: candidate.capabilities)?.validated == true) candidate.losingUntilMs = 0
        return reconcile()
    }

    fun onCapabilitiesChanged(network: N, capabilities: Capabilities): Change<N>? {
        val candidate = candidates.getOrPut(network, ::Candidate)
        candidate.capabilities = capabilities
        if (capabilities.validated) candidate.losingUntilMs = 0
        return reconcile()
    }

    fun onLinkPropertiesChanged(network: N, link: Link): Change<N>? {
        candidates.getOrPut(network, ::Candidate).link = link
        return reconcile()
    }

    fun onLosing(network: N, maxMsToLive: Int): Change<N>? {
        candidates[network]?.losingUntilMs = now() + maxMsToLive.coerceAtLeast(0)
        return reconcile()
    }

    fun recheckLosingNetworks(): Change<N>? = reconcile()

    fun nextLosingRecheckDelayMs(): Long? = candidates.values.asSequence()
        .map { it.losingUntilMs }
        .filter { it != 0L }
        .minOrNull()
        ?.let { (it - now()).coerceAtLeast(0) }

    fun onLost(network: N): Change<N>? {
        val lostAvailableNetwork = candidates.remove(network)?.available == true
        return reconcile(noNetworkConfirmed = lostAvailableNetwork)
    }

    fun onUnavailable(): Change<N>? = reconcile(noNetworkConfirmed = candidates.values.none { it.available })

    fun stop(): Change<N> {
        candidates.clear()
        val networkChanged = activeNetwork != null
        state = NetworkState.Unknown
        activeNetwork = null
        dns = emptyList()
        return Change(state, true, dns, null, networkChanged)
    }

    private fun reconcile(noNetworkConfirmed: Boolean = false): Change<N>? {
        val time = now()
        for (candidate in candidates.values) {
            if (candidate.losingUntilMs <= time) candidate.losingUntilMs = 0
        }
        val selected = candidates.asSequence()
            .filter { (_, candidate) ->
                candidate.available && candidate.capabilities?.eligible == true && candidate.link?.ready == true
            }
            .minWithOrNull(preference)
        val nextState = when {
            selected != null -> NetworkState.Available
            state != NetworkState.Unknown || noNetworkConfirmed -> NetworkState.Offline
            else -> NetworkState.Unknown
        }
        val nextNetwork = selected?.key
        val nextDns = selected?.value?.link?.dns.orEmpty()
        val networkChanged = nextNetwork != activeNetwork
        val generationChanged = networkChanged || nextState != state
        if (!generationChanged && nextDns == dns) return null

        state = nextState
        activeNetwork = nextNetwork
        dns = nextDns
        return Change(state, generationChanged, dns, activeNetwork, networkChanged)
    }
}
