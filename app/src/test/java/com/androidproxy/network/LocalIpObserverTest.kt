package com.fentanyl.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet6Address
import java.net.InetAddress

class LocalIpObserverTest {

    @Test
    fun singleLocalNetworkFiltersLoopbackAndLinkLocalAndKeepsPrimaryIpv4First() {
        val snapshot = NetworkInterfaceSnapshot(
            interfaceName = "wlan0",
            addresses = listOf(
                InetAddress.getByName("127.0.0.1"),
                InetAddress.getByName("169.254.10.20"),
                InetAddress.getByName("2001:db8::10"),
                InetAddress.getByName("192.168.1.42")
            ),
            isVpn = false,
            transportLabel = "Wi-Fi"
        )

        val state = resolveLocalIpState(listOf(snapshot)) as LocalIpState.Available
        assertEquals("192.168.1.42", state.ipAddress)
        assertEquals(
            listOf(
                LocalIpEntry(
                    ipAddress = "192.168.1.42",
                    label = "Wi-Fi",
                    interfaceName = "wlan0",
                    isVpn = false
                ),
                LocalIpEntry(
                    ipAddress = "2001:db8:0:0:0:0:0:10",
                    label = "Wi-Fi",
                    interfaceName = "wlan0",
                    isVpn = false
                )
            ),
            state.addresses
        )
    }

    @Test
    fun simultaneousLocalAndVpnInterfacesAreBothDisplayedInDeterministicOrder() {
        val snapshots = listOf(
            NetworkInterfaceSnapshot(
                interfaceName = "tun0",
                addresses = listOf(
                    InetAddress.getByName("10.8.0.2"),
                    InetAddress.getByName("fd00::2")
                ),
                isVpn = true,
                transportLabel = "VPN"
            ),
            NetworkInterfaceSnapshot(
                interfaceName = "rmnet0",
                addresses = listOf(InetAddress.getByName("100.64.0.5")),
                isVpn = false,
                transportLabel = "Cellular"
            ),
            NetworkInterfaceSnapshot(
                interfaceName = "wlan0",
                addresses = listOf(
                    InetAddress.getByName("2001:db8::1"),
                    InetAddress.getByName("192.168.1.50")
                ),
                isVpn = false,
                transportLabel = "Wi-Fi"
            ),
            NetworkInterfaceSnapshot(
                interfaceName = "eth0",
                addresses = listOf(InetAddress.getByName("192.168.2.10")),
                isVpn = false,
                transportLabel = "Ethernet"
            )
        )

        val state = resolveLocalIpState(snapshots) as LocalIpState.Available
        assertEquals("192.168.1.50", state.ipAddress)
        assertEquals(
            listOf(
                "192.168.1.50",          // Non-VPN IPv4: Wi-Fi
                "192.168.2.10",          // Non-VPN IPv4: Ethernet
                "100.64.0.5",            // Non-VPN IPv4: Cellular
                "10.8.0.2",              // VPN IPv4
                "2001:db8:0:0:0:0:0:1",  // Non-VPN IPv6
                "fd00:0:0:0:0:0:0:2"     // VPN IPv6
            ),
            state.addresses.map { it.ipAddress }
        )
        assertFalse(state.addresses[0].isVpn)
        assertTrue(state.addresses[3].isVpn)
        assertEquals("VPN", state.addresses[3].label)
        assertEquals("tun0", state.addresses[3].interfaceName)
    }

    @Test
    fun deduplicatesAddressesPreferringRicherMetadata() {
        val snapshots = listOf(
            NetworkInterfaceSnapshot(
                interfaceName = null,
                addresses = listOf(InetAddress.getByName("192.168.1.42")),
                isVpn = false,
                transportLabel = "Network"
            ),
            NetworkInterfaceSnapshot(
                interfaceName = "wlan0",
                addresses = listOf(InetAddress.getByName("192.168.1.42")),
                isVpn = false,
                transportLabel = "Wi-Fi"
            )
        )

        val state = resolveLocalIpState(snapshots) as LocalIpState.Available
        assertEquals(1, state.addresses.size)
        assertEquals("Wi-Fi", state.addresses.first().label)
        assertEquals("wlan0", state.addresses.first().interfaceName)
    }

    @Test
    fun fallsBackToLinkLocalWhenInterfaceHasNoGlobalOrPrivateAddress() {
        val snapshot = NetworkInterfaceSnapshot(
            interfaceName = "wlan0",
            addresses = listOf(
                InetAddress.getByName("::1"),
                InetAddress.getByName("fe80::1234")
            ),
            isVpn = false,
            transportLabel = "Wi-Fi"
        )

        val state = resolveLocalIpState(listOf(snapshot)) as LocalIpState.Available
        assertEquals("fe80:0:0:0:0:0:0:1234", state.ipAddress)
    }

    @Test
    fun returnsUnavailableWhenEmptyOrLoopbackOnly() {
        assertEquals(LocalIpState.Unavailable, resolveLocalIpState(emptyList()))

        val loopbackOnly = NetworkInterfaceSnapshot(
            interfaceName = "lo",
            addresses = listOf(
                InetAddress.getByName("127.0.0.1"),
                InetAddress.getByName("::1"),
                InetAddress.getByName("0.0.0.0"),
                InetAddress.getByName("224.0.0.1")
            ),
            isVpn = false,
            transportLabel = "Network"
        )
        assertEquals(LocalIpState.Unavailable, resolveLocalIpState(listOf(loopbackOnly)))
    }

    @Test
    fun detectsVpnInterfaceNames() {
        assertTrue(isVpnInterfaceName("tun0"))
        assertTrue(isVpnInterfaceName("wg0"))
        assertTrue(isVpnInterfaceName("tap1"))
        assertTrue(isVpnInterfaceName("ppp0"))
        assertTrue(isVpnInterfaceName("ipsec0"))
        assertFalse(isVpnInterfaceName("wlan0"))
        assertFalse(isVpnInterfaceName("eth0"))
        assertFalse(isVpnInterfaceName(null))
    }

    @Test(expected = IllegalArgumentException::class)
    fun availableStateRejectsEmptyList() {
        LocalIpState.Available(emptyList())
    }

    @Test
    fun stripsIpv6ZoneSuffixFromScopedAddress() {
        val scopedIpv6 = Inet6Address.getByAddress(
            null,
            InetAddress.getByName("fe80::1234").address,
            3
        )
        val snapshot = NetworkInterfaceSnapshot(
            interfaceName = "wlan0",
            addresses = listOf(scopedIpv6),
            isVpn = false,
            transportLabel = "Wi-Fi"
        )

        val state = resolveLocalIpState(listOf(snapshot)) as LocalIpState.Available
        assertEquals("fe80:0:0:0:0:0:0:1234", state.ipAddress)
    }

    @Test
    fun resolveTransportInfoFallsBackWhenCapabilitiesAreNull() {
        assertEquals("VPN" to true, resolveTransportInfo(capabilities = null, interfaceName = "tun0"))
        assertEquals("wlan0" to false, resolveTransportInfo(capabilities = null, interfaceName = "wlan0"))
        assertEquals("Network" to false, resolveTransportInfo(capabilities = null, interfaceName = null))
        assertEquals("Network" to false, resolveTransportInfo(capabilities = null, interfaceName = "   "))
    }

    @Test
    fun manualRefreshRequeriesSnapshotProviderAndUpdatesState() {
        var currentSnapshots = listOf(
            NetworkInterfaceSnapshot(
                interfaceName = "wlan0",
                addresses = listOf(InetAddress.getByName("192.168.1.10")),
                isVpn = false,
                transportLabel = "Wi-Fi"
            )
        )

        val observer = LocalIpObserver(snapshotProvider = { currentSnapshots })
        assertEquals(LocalIpState.Unavailable, observer.state.value)

        observer.refresh()
        val first = observer.state.value as LocalIpState.Available
        assertEquals(listOf("192.168.1.10"), first.addresses.map { it.ipAddress })

        currentSnapshots = currentSnapshots + NetworkInterfaceSnapshot(
            interfaceName = "tun0",
            addresses = listOf(InetAddress.getByName("10.8.0.5")),
            isVpn = true,
            transportLabel = "VPN"
        )
        observer.refresh()
        val second = observer.state.value as LocalIpState.Available
        assertEquals(listOf("192.168.1.10", "10.8.0.5"), second.addresses.map { it.ipAddress })

        currentSnapshots = emptyList()
        observer.refresh()
        assertEquals(LocalIpState.Unavailable, observer.state.value)
    }
}
