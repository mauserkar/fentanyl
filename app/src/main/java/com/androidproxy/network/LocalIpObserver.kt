package com.fentanyl.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class LocalIpEntry(
    val ipAddress: String,
    val label: String,
    val interfaceName: String? = null,
    val isVpn: Boolean = false
)

data class NetworkInterfaceSnapshot(
    val interfaceName: String?,
    val addresses: List<InetAddress>,
    val isVpn: Boolean,
    val transportLabel: String
)

sealed interface LocalIpState {
    data object Unavailable : LocalIpState
    data class Available(
        val addresses: List<LocalIpEntry>
    ) : LocalIpState {
        init {
            require(addresses.isNotEmpty()) { "Available state requires at least one address" }
        }

        val ipAddress: String
            get() = addresses.first().ipAddress
    }
}

private val VPN_INTERFACE_PREFIXES = listOf("tun", "tap", "ppp", "wg", "ipsec")
private val KNOWN_TRANSPORT_LABELS = setOf("Wi-Fi", "Ethernet", "Cellular", "VPN")

internal fun isVpnInterfaceName(interfaceName: String?): Boolean {
    if (interfaceName.isNullOrBlank()) return false
    val lower = interfaceName.lowercase()
    return VPN_INTERFACE_PREFIXES.any { lower.startsWith(it) }
}

internal fun resolveTransportInfo(
    capabilities: NetworkCapabilities?,
    interfaceName: String?
): Pair<String, Boolean> {
    if (capabilities != null) {
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            return "VPN" to true
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            return "Wi-Fi" to false
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
            return "Ethernet" to false
        }
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            return "Cellular" to false
        }
    }
    val isVpn = isVpnInterfaceName(interfaceName)
    val label = if (isVpn) {
        "VPN"
    } else {
        interfaceName?.takeIf { it.isNotBlank() } ?: "Network"
    }
    return label to isVpn
}

internal fun filterInterfaceAddresses(addresses: List<InetAddress>): List<InetAddress> {
    val usable = addresses.filter { addr ->
        !addr.isLoopbackAddress && !addr.isAnyLocalAddress && !addr.isMulticastAddress
    }
    val nonLinkLocal = usable.filter { !it.isLinkLocalAddress }
    return if (nonLinkLocal.isNotEmpty()) nonLinkLocal else usable
}

private fun formatHostAddress(address: InetAddress): String? {
    val host = address.hostAddress ?: return null
    val cleaned = if (address is Inet6Address) host.substringBefore('%') else host
    return cleaned.takeIf { it.isNotBlank() }
}

private fun metadataScore(entry: LocalIpEntry): Int {
    var score = 0
    if (entry.label in KNOWN_TRANSPORT_LABELS) score += 4
    if (!entry.interfaceName.isNullOrBlank()) score += 2
    if (entry.isVpn) score += 1
    return score
}

private fun transportSortOrder(label: String): Int = when (label) {
    "Wi-Fi" -> 0
    "Ethernet" -> 1
    "Cellular" -> 2
    else -> 3
}

/**
 * Resolves all active non-loopback internal IP addresses across all interface snapshots
 * into a deduplicated, deterministically ordered [LocalIpState].
 */
fun resolveLocalIpState(snapshots: List<NetworkInterfaceSnapshot>): LocalIpState {
    val deduped = LinkedHashMap<String, Pair<LocalIpEntry, Boolean>>()

    for (snapshot in snapshots) {
        val filtered = filterInterfaceAddresses(snapshot.addresses)
        val label = snapshot.transportLabel.ifBlank {
            snapshot.interfaceName?.takeIf { it.isNotBlank() } ?: "Network"
        }
        for (addr in filtered) {
            val formatted = formatHostAddress(addr) ?: continue
            val isIpv4 = addr is Inet4Address
            val entry = LocalIpEntry(
                ipAddress = formatted,
                label = label,
                interfaceName = snapshot.interfaceName?.takeIf { it.isNotBlank() },
                isVpn = snapshot.isVpn
            )
            val existing = deduped[formatted]
            if (existing == null || metadataScore(entry) > metadataScore(existing.first)) {
                deduped[formatted] = entry to isIpv4
            }
        }
    }

    if (deduped.isEmpty()) {
        return LocalIpState.Unavailable
    }

    val sorted = deduped.values
        .sortedWith(
            compareBy<Pair<LocalIpEntry, Boolean>>(
                { (entry, isIpv4) ->
                    when {
                        isIpv4 && !entry.isVpn -> 0
                        isIpv4 && entry.isVpn -> 1
                        !isIpv4 && !entry.isVpn -> 2
                        else -> 3
                    }
                },
                { (entry, _) -> if (!entry.isVpn) transportSortOrder(entry.label) else 0 },
                { (entry, _) -> entry.label },
                { (entry, _) -> entry.ipAddress }
            )
        )
        .map { it.first }

    return LocalIpState.Available(sorted)
}

/**
 * Reactively observes all active network interfaces (including local networks and VPNs)
 * via [ConnectivityManager] and exposes their internal IP addresses as a [StateFlow].
 */
class LocalIpObserver internal constructor(
    private val connectivityManager: ConnectivityManager?,
    private val snapshotProvider: (() -> List<NetworkInterfaceSnapshot>)?
) {
    constructor(connectivityManager: ConnectivityManager) : this(
        connectivityManager = connectivityManager,
        snapshotProvider = null
    )

    constructor(context: Context) : this(
        connectivityManager = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager,
        snapshotProvider = null
    )

    internal constructor(snapshotProvider: () -> List<NetworkInterfaceSnapshot>) : this(
        connectivityManager = null,
        snapshotProvider = snapshotProvider
    )

    private val _state = MutableStateFlow<LocalIpState>(LocalIpState.Unavailable)
    val state: StateFlow<LocalIpState> = _state.asStateFlow()

    private val registered = AtomicBoolean(false)
    private val activeNetworks = ConcurrentHashMap.newKeySet<Network>()
    private val refreshLock = Any()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            activeNetworks.add(network)
            refreshInternal()
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            activeNetworks.add(network)
            refreshInternal()
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities
        ) {
            activeNetworks.add(network)
            refreshInternal()
        }

        override fun onLost(network: Network) {
            activeNetworks.remove(network)
            refreshInternal(excludedNetwork = network)
        }

        override fun onUnavailable() {
            refreshInternal()
        }
    }

    fun start() {
        if (!registered.compareAndSet(false, true)) return
        refresh()
        val cm = connectivityManager ?: return
        try {
            val request = NetworkRequest.Builder()
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(request, networkCallback)
        } catch (_: SecurityException) {
            registered.set(false)
            _state.value = LocalIpState.Unavailable
        } catch (_: RuntimeException) {
            registered.set(false)
            _state.value = LocalIpState.Unavailable
        }
    }

    fun stop() {
        if (!registered.compareAndSet(true, false)) return
        activeNetworks.clear()
        val cm = connectivityManager ?: return
        try {
            cm.unregisterNetworkCallback(networkCallback)
        } catch (_: IllegalArgumentException) {
            // Already unregistered
        }
    }

    fun refresh() {
        refreshInternal()
    }

    fun refreshCurrentNetwork() {
        refreshInternal()
    }

    private fun refreshInternal(excludedNetwork: Network? = null) {
        synchronized(refreshLock) {
            if (snapshotProvider != null) {
                _state.value = resolveLocalIpState(snapshotProvider.invoke())
                return
            }

            val cm = connectivityManager
            val cmState = if (cm != null) {
                resolveLocalIpState(collectConnectivityManagerSnapshots(cm, excludedNetwork))
            } else {
                LocalIpState.Unavailable
            }

            _state.value = if (cmState is LocalIpState.Available) {
                cmState
            } else {
                resolveLocalIpState(collectNetworkInterfaceSnapshots())
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun collectConnectivityManagerSnapshots(
        cm: ConnectivityManager,
        excludedNetwork: Network? = null
    ): List<NetworkInterfaceSnapshot> {
        val networks = LinkedHashSet<Network>()
        networks.addAll(activeNetworks)
        cm.activeNetwork?.let { networks.add(it) }
        try {
            cm.allNetworks.forEach { networks.add(it) }
        } catch (_: SecurityException) {
            // Fall back to tracked networks
        } catch (_: RuntimeException) {
            // Fall back to tracked networks
        }
        if (excludedNetwork != null) {
            networks.remove(excludedNetwork)
        }

        return networks.mapNotNull { network ->
            val linkProperties = try {
                cm.getLinkProperties(network)
            } catch (_: RuntimeException) {
                null
            } ?: return@mapNotNull null

            val capabilities = try {
                cm.getNetworkCapabilities(network)
            } catch (_: RuntimeException) {
                null
            }

            val interfaceName = linkProperties.interfaceName
            val (label, isVpn) = resolveTransportInfo(capabilities, interfaceName)
            val addresses = linkProperties.linkAddresses.map { it.address }
            NetworkInterfaceSnapshot(
                interfaceName = interfaceName,
                addresses = addresses,
                isVpn = isVpn,
                transportLabel = label
            )
        }
    }

    private fun collectNetworkInterfaceSnapshots(): List<NetworkInterfaceSnapshot> {
        val interfaces = try {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }

        return interfaces.mapNotNull { iface ->
            val usable = try {
                iface.isUp && !iface.isLoopback
            } catch (_: Exception) {
                false
            }
            if (!usable) return@mapNotNull null

            val name = iface.name
            val isVpn = isVpnInterfaceName(name)
            val label = if (isVpn) "VPN" else (name?.takeIf { it.isNotBlank() } ?: "Network")
            val addresses = iface.inetAddresses?.toList().orEmpty()
            NetworkInterfaceSnapshot(
                interfaceName = name,
                addresses = addresses,
                isVpn = isVpn,
                transportLabel = label
            )
        }
    }
}
