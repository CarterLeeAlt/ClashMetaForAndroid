package com.github.kr328.clash.service.clash.module

import com.github.kr328.clash.core.Clash.NetworkState
import com.github.kr328.clash.service.clash.module.NetworkStateTracker.Capabilities
import com.github.kr328.clash.service.clash.module.NetworkStateTracker.Change
import com.github.kr328.clash.service.clash.module.NetworkStateTracker.Link
import com.github.kr328.clash.service.clash.module.NetworkStateTracker.Transport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkStateTrackerTest {
    private var nowMs = 1000L
    private val tracker = NetworkStateTracker<String> { nowMs }
    private val dns = listOf("192.0.2.53:53")
    private val link = Link(ready = true, dns)
    private val wifi = Capabilities(Transport.Wifi, validated = true)
    private val cellular = Capabilities(Transport.Cellular, validated = true)

    @Test
    fun waitsForAllThreeCallbacksInAnyOrder() {
        val callbacks = listOf<NetworkStateTracker<String>.() -> Change<String>?>(
            { onAvailable("wifi") },
            { onCapabilitiesChanged("wifi", wifi) },
            { onLinkPropertiesChanged("wifi", link) },
        )
        for (first in callbacks.indices) {
            for (second in callbacks.indices.filter { it != first }) {
                val tracker = NetworkStateTracker<String>()
                assertNull(callbacks[first](tracker))
                assertNull(callbacks[second](tracker))
                val last = 3 - first - second
                assertEquals(available("wifi"), callbacks[last](tracker))
            }
        }
    }

    @Test
    fun olderAndroidSnapshotFillsOnlyMissingProperties() {
        val portal = wifi.copy(validated = false)
        assertNull(tracker.onCapabilitiesChanged("portal", portal))
        assertEquals(available("portal"), tracker.onAvailable("portal", wifi, link))
        assertEquals(available("cellular"), connect("cellular", cellular))
    }

    @Test
    fun changesNetworkOnlyAfterItsLinkIsReadyEvenWithIdenticalDns() {
        assertEquals(available("cellular"), connect("cellular", cellular))
        assertNull(tracker.onAvailable("wifi"))
        assertNull(tracker.onCapabilitiesChanged("wifi", wifi))
        assertNull(tracker.onLinkPropertiesChanged("wifi", link.copy(ready = false)))
        assertEquals(available("wifi"), tracker.onLinkPropertiesChanged("wifi", link))
        assertNull(tracker.onAvailable("wifi"))
        assertNull(tracker.onCapabilitiesChanged("wifi", wifi))
        assertNull(tracker.onLinkPropertiesChanged("wifi", link))
        assertNull(tracker.onLost("cellular"))
    }

    @Test
    fun updatesOnlyDnsForTheSameNetworkIncludingAnEmptyList() {
        assertEquals(available("wifi"), connect("wifi", wifi))
        val newDns = listOf("[2001:db8::53]:53")
        assertEquals(Change(NetworkState.Available, false, newDns, "wifi", false),
            tracker.onLinkPropertiesChanged("wifi", link.copy(dns = newDns)))
        assertEquals(Change(NetworkState.Available, false, emptyList(), "wifi", false),
            tracker.onLinkPropertiesChanged("wifi", link.copy(dns = emptyList())))
        assertNull(tracker.onLinkPropertiesChanged("wifi", link.copy(dns = emptyList())))
    }

    @Test
    fun validatedIsPreferredButPortalNetworkCanBeActive() {
        assertEquals(available("portal"), connect("portal", wifi.copy(validated = false)))
        assertEquals(available("cellular"), connect("cellular", cellular))
        assertEquals(available("portal"), tracker.onCapabilitiesChanged("portal", wifi))
        assertNull(connect("vpn", wifi.copy(eligible = false)))
    }

    @Test
    fun considersAllTransportsAndKeepsCurrentNetworkWhenTied() {
        for (transport in Transport.entries.reversed()) {
            val name = transport.name
            assertEquals(available(name), connect(name, Capabilities(transport, validated = true)))
        }
        assertNull(connect("other wifi", wifi))
        assertEquals(available("other wifi"), tracker.onLost(Transport.Wifi.name))
    }

    @Test
    fun losingOnlyDemotesAndLostNetworkFallsBackToStillAvailableNetwork() {
        assertEquals(available("wifi"), connect("wifi", wifi))
        assertNull(tracker.onLosing("wifi", 1000))
        assertNull(tracker.onLosing("wifi", 1000))
        assertEquals(available("cellular"), connect("cellular", cellular.copy(validated = false)))
        assertEquals(available("wifi"), tracker.onLost("cellular"))
        assertEquals(Change<String>(NetworkState.Offline, true, emptyList(), null, true), tracker.onLost("wifi"))
        assertNull(tracker.onLost("wifi"))
        assertNull(tracker.onLinkPropertiesChanged("wifi", link))
        assertNull(tracker.onCapabilitiesChanged("wifi", wifi))
        assertEquals(available("wifi"), tracker.onAvailable("wifi"))
    }

    @Test
    fun losingDemotionExpiresAtDeadlineAndCanBeExtended() {
        assertEquals(available("wifi"), connect("wifi", wifi))
        assertNull(connect("cellular", cellular))
        assertEquals(available("cellular"), tracker.onLosing("wifi", 100))
        assertEquals(100L, tracker.nextLosingRecheckDelayMs())
        nowMs += 50
        assertNull(tracker.onLosing("wifi", 100))
        nowMs += 99
        assertNull(tracker.recheckLosingNetworks())
        assertEquals(1L, tracker.nextLosingRecheckDelayMs())
        nowMs++
        assertEquals(0L, tracker.nextLosingRecheckDelayMs())
        assertEquals(available("wifi"), tracker.recheckLosingNetworks())
        assertNull(tracker.nextLosingRecheckDelayMs())
        assertNull(tracker.onLosing("wifi", 0))
        assertNull(tracker.onLosing("wifi", -100))
        assertNull(tracker.nextLosingRecheckDelayMs())
    }

    @Test
    fun validatedCallbacksClearOnlyTheirOwnNetworkDemotion() {
        assertEquals(available("wifi"), connect("wifi", wifi))
        assertNull(connect("cellular", cellular))
        assertEquals(available("cellular"), tracker.onLosing("wifi", 500))
        assertNull(tracker.onCapabilitiesChanged("cellular", cellular))
        assertNull(tracker.onCapabilitiesChanged("wifi", wifi.copy(validated = false)))
        assertNull(tracker.onAvailable("wifi"))
        assertEquals(500L, tracker.nextLosingRecheckDelayMs())
        assertEquals(available("wifi"), tracker.onCapabilitiesChanged("wifi", wifi))
        assertNull(tracker.nextLosingRecheckDelayMs())

        assertEquals(available("cellular"), tracker.onLosing("wifi", 500))
        assertEquals(available("wifi"), tracker.onAvailable("wifi"))
        assertNull(tracker.nextLosingRecheckDelayMs())
    }

    @Test
    fun confirmedInitialOfflineRecoversAndStopClearsTheActiveNetwork() {
        assertEquals(Change<String>(NetworkState.Offline, true, emptyList(), null, false), tracker.onUnavailable())
        assertNull(tracker.onUnavailable())
        assertEquals(available("wifi"), connect("wifi", wifi))
        assertNull(tracker.onUnavailable())
        assertEquals(Change<String>(NetworkState.Unknown, true, emptyList(), null, true), tracker.stop())
        assertNull(tracker.onLost("wifi"))
        assertEquals(Change<String>(NetworkState.Unknown, true, emptyList(), null, false), tracker.stop())
    }

    @Test
    fun initialNoNetworkConfirmationDoesNotOverrideAnAnnouncedCandidate() {
        assertNull(tracker.onAvailable("wifi"))
        assertNull(tracker.onUnavailable())
        assertEquals(Change<String>(NetworkState.Offline, true, emptyList(), null, false), tracker.onLost("wifi"))
    }

    private fun connect(network: String, capabilities: Capabilities): Change<String>? {
        assertNull(tracker.onAvailable(network))
        assertNull(tracker.onCapabilitiesChanged(network, capabilities))
        return tracker.onLinkPropertiesChanged(network, link)
    }

    private fun available(network: String) = Change(NetworkState.Available, true, dns, network, true)
}
