package com.example.data.network.smartconnect

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.Inet6Address
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Observes Android network changes via [ConnectivityManager.NetworkCallback] with debouncing
 * and a monotonic `networkEpoch` generation counter.
 *
 * Key guarantees (Sections 7 & 8):
 * - Detects Wi-Fi, Cellular, Ethernet, VPN, Android Private DNS, IPv4/IPv6/NAT64, and loss/return.
 * - Debounces rapid transient callbacks so minor fluctuations never churn healthy playback.
 * - Does NOT treat missing `NET_CAPABILITY_VALIDATED` alone as absolute offline (preserves LAN
 *   and captive portal playback).
 * - Invokes registered epoch-change listeners to flush DNS caches, profiles, idle pools, and
 *   stale CDN redirect caches cleanly.
 */
object SmartNetworkMonitor {

    private const val DEBOUNCE_MS = 350L

    private val epochCounter = AtomicLong(1L)
    private val started = AtomicBoolean(false)
    private val listeners = CopyOnWriteArrayList<(SmartNetworkSnapshot) -> Unit>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var debounceJob: Job? = null

    private val _snapshot = MutableStateFlow(SmartNetworkSnapshot(epoch = 1L))
    val snapshot: StateFlow<SmartNetworkSnapshot> = _snapshot.asStateFlow()

    val currentSnapshot: SmartNetworkSnapshot
        get() = _snapshot.value

    val currentEpoch: Long
        get() = _snapshot.value.epoch

    fun addEpochChangeListener(listener: (SmartNetworkSnapshot) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeEpochChangeListener(listener: (SmartNetworkSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun start(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return

        // Initial synchronous snapshot before registering callback
        runCatching {
            val initial = captureSystemSnapshot(cm, cm.activeNetwork, currentEpoch = epochCounter.get())
            _snapshot.value = initial
            SmartConnectDiagnostics.onNetworkChanged(initial)
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                scheduleRefresh(cm, network)
            }

            override fun onLost(network: Network) {
                scheduleRefresh(cm, cm.activeNetwork)
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                scheduleRefresh(cm, network)
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                scheduleRefresh(cm, network)
            }
        }

        runCatching {
            cm.registerDefaultNetworkCallback(callback)
        }.onFailure {
            started.set(false)
        }
    }

    private fun scheduleRefresh(cm: ConnectivityManager, network: Network?) {
        val immediate = runCatching {
            captureSystemSnapshot(cm, network ?: cm.activeNetwork, currentEpoch = epochCounter.get())
        }.getOrNull()
        val prev = _snapshot.value
        if (immediate != null && !prev.shouldPreferSystemDns && immediate.shouldPreferSystemDns) {
            // Immediate policy transition when VPN or Android Private DNS becomes active:
            // never wait 350ms before cancelling external DNS queries and flushing external cache.
            debounceJob?.cancel()
            applySnapshotIfChanged(immediate)
            return
        }
        debounceJob?.cancel()
        debounceJob = scope.launch {
            delay(DEBOUNCE_MS)
            val candidate = runCatching {
                captureSystemSnapshot(cm, network ?: cm.activeNetwork, currentEpoch = epochCounter.get())
            }.getOrNull() ?: return@launch
            applySnapshotIfChanged(candidate)
        }
    }

    internal fun applySnapshotIfChanged(candidate: SmartNetworkSnapshot): Boolean {
        val prev = _snapshot.value
        val meaningfulChange = prev.networkKey != candidate.networkKey ||
            prev.networkType != candidate.networkType ||
            prev.isConnected != candidate.isConnected ||
            prev.isVpnActive != candidate.isVpnActive ||
            prev.isPrivateDnsActive != candidate.isPrivateDnsActive ||
            prev.privateDnsServerName != candidate.privateDnsServerName ||
            prev.hasIpv4 != candidate.hasIpv4 ||
            prev.hasIpv6 != candidate.hasIpv6

        if (!meaningfulChange) {
            if (prev.isValidated != candidate.isValidated) {
                _snapshot.value = prev.copy(isValidated = candidate.isValidated)
            }
            return false
        }

        val nextEpoch = epochCounter.incrementAndGet()
        val committed = candidate.copy(epoch = nextEpoch)
        _snapshot.value = committed
        SmartConnectDiagnostics.onNetworkChanged(committed)
        for (listener in listeners) {
            runCatching { listener(committed) }
        }
        return true
    }

    /**
     * Deterministic testing hook to simulate network transitions (Wi-Fi -> 5G, VPN on/off,
     * Android Private DNS on/off, IPv6-only/NAT64, offline/online) without Android framework mocks.
     */
    internal fun applySnapshotForTesting(candidate: SmartNetworkSnapshot): SmartNetworkSnapshot {
        val changed = applySnapshotIfChanged(candidate)
        return if (changed) _snapshot.value else _snapshot.value
    }

    internal fun resetForTesting() {
        debounceJob?.cancel()
        epochCounter.set(1L)
        _snapshot.value = SmartNetworkSnapshot(epoch = 1L)
    }

    private fun captureSystemSnapshot(
        cm: ConnectivityManager,
        activeNetwork: Network?,
        currentEpoch: Long
    ): SmartNetworkSnapshot {
        if (activeNetwork == null) {
            return SmartNetworkSnapshot(
                epoch = currentEpoch,
                networkType = SmartNetworkType.NONE,
                isConnected = false,
                isValidated = false,
                isVpnActive = false,
                isPrivateDnsActive = false,
                hasIpv4 = false,
                hasIpv6 = false,
                networkKey = "none"
            )
        }

        val caps = cm.getNetworkCapabilities(activeNetwork)
        val linkProps = cm.getLinkProperties(activeNetwork)

        val hasInternetCapability = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        // Explicitly do NOT require NET_CAPABILITY_VALIDATED to consider the network usable
        // (supports local LAN IPTV servers and captive-portal environments).
        val isValidated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val isVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true ||
            hasAnyActiveVpnNetwork(cm)

        val networkType = when {
            isVpn -> SmartNetworkType.VPN
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> SmartNetworkType.WIFI
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> SmartNetworkType.CELLULAR
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> SmartNetworkType.ETHERNET
            hasInternetCapability || linkProps != null -> SmartNetworkType.OTHER
            else -> SmartNetworkType.NONE
        }

        val isPrivateDnsActive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            linkProps?.isPrivateDnsActive == true
        } else {
            false
        }
        val privateDnsName = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            linkProps?.privateDnsServerName?.takeIf { it.isNotBlank() }
        } else {
            null
        }

        val addresses = linkProps?.linkAddresses?.mapNotNull { it.address }.orEmpty()
        val hasV4 = addresses.any { it is Inet4Address && !it.isLoopbackAddress }
        val hasV6 = addresses.any { it is Inet6Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }
        val effectiveV4 = if (addresses.isEmpty()) true else hasV4
        val effectiveV6 = if (addresses.isEmpty()) true else hasV6

        val iface = linkProps?.interfaceName.orEmpty()
        val key = "${activeNetwork.hashCode()}|$networkType|$iface|vpn=$isVpn|pdns=$isPrivateDnsActive:$privateDnsName|v4=$effectiveV4|v6=$effectiveV6"

        return SmartNetworkSnapshot(
            epoch = currentEpoch,
            networkType = networkType,
            isConnected = networkType != SmartNetworkType.NONE,
            isValidated = isValidated,
            isVpnActive = isVpn,
            isPrivateDnsActive = isPrivateDnsActive,
            privateDnsServerName = privateDnsName,
            hasIpv4 = effectiveV4,
            hasIpv6 = effectiveV6,
            networkKey = key
        )
    }

    @Suppress("DEPRECATION")
    private fun hasAnyActiveVpnNetwork(cm: ConnectivityManager): Boolean {
        return runCatching {
            cm.allNetworks.any { net ->
                cm.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }.getOrDefault(false)
    }
}
