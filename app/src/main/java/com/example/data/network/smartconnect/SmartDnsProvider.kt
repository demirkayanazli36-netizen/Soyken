package com.example.data.network.smartconnect

import java.net.InetAddress

enum class SmartDnsProviderId(val displayName: String) {
    SYSTEM("Android Sistem DNS"),
    CLOUDFLARE("Cloudflare DNS"),
    GOOGLE("Google DNS"),
    ADGUARD("AdGuard DNS"),
    QUAD9("Quad9 DNS"),
    COMODO("Comodo Secure DNS"),
    OPENDNS("OpenDNS")
}

enum class SmartDnsProtocol(val isEncrypted: Boolean) {
    SYSTEM(isEncrypted = false),
    DOH(isEncrypted = true),
    DOT(isEncrypted = true),
    UDP_53(isEncrypted = false),
    TCP_53(isEncrypted = false)
}

enum class IpFamilyPreference {
    DUAL_STACK,
    PREFER_IPV4,
    PREFER_IPV6
}

enum class SmartNetworkType {
    WIFI,
    CELLULAR,
    ETHERNET,
    VPN,
    OTHER,
    NONE
}

data class SmartNetworkSnapshot(
    val epoch: Long = 1L,
    val networkType: SmartNetworkType = SmartNetworkType.OTHER,
    val isConnected: Boolean = true,
    val isValidated: Boolean = true,
    val isVpnActive: Boolean = false,
    val isPrivateDnsActive: Boolean = false,
    val privateDnsServerName: String? = null,
    val hasIpv4: Boolean = true,
    val hasIpv6: Boolean = true,
    val networkKey: String = "default"
) {
    val isIpv6OnlyOrNat64: Boolean
        get() = hasIpv6 && !hasIpv4

    val shouldPreferSystemDns: Boolean
        get() = isVpnActive || isPrivateDnsActive
}

data class SmartDnsProvider(
    val id: SmartDnsProviderId,
    val host: String?,
    val dohUrl: String? = null,
    val dotHost: String? = null,
    val dotPort: Int? = null,
    val classicServers: List<String> = emptyList(),
    val classicPort: Int = 53,
    val bootstrapIpv4: List<String> = emptyList(),
    val bootstrapIpv6: List<String> = emptyList(),
    val supportsTcpFallback: Boolean = false,
    val priorityRank: Int = 0
) {
    val supportsEncrypted: Boolean
        get() = dohUrl != null || (dotHost != null && dotPort != null)

    val isClassicOnly: Boolean
        get() = !supportsEncrypted && classicServers.isNotEmpty()
}

sealed class SmartDnsQueryOutcome {
    data class Success(
        val addresses: List<InetAddress>,
        val ttlSeconds: Long,
        val providerId: SmartDnsProviderId,
        val protocol: SmartDnsProtocol,
        val latencyMs: Long
    ) : SmartDnsQueryOutcome()

    data class NxDomain(
        val providerId: SmartDnsProviderId,
        val protocol: SmartDnsProtocol,
        val latencyMs: Long
    ) : SmartDnsQueryOutcome()

    data class SecurityFiltered(
        val providerId: SmartDnsProviderId,
        val protocol: SmartDnsProtocol,
        val reason: String,
        val latencyMs: Long
    ) : SmartDnsQueryOutcome()

    data class NoData(
        val providerId: SmartDnsProviderId,
        val protocol: SmartDnsProtocol,
        val latencyMs: Long
    ) : SmartDnsQueryOutcome()

    data class ServFail(
        val providerId: SmartDnsProviderId,
        val protocol: SmartDnsProtocol,
        val rcode: Int,
        val latencyMs: Long
    ) : SmartDnsQueryOutcome()

    data class Timeout(
        val providerId: SmartDnsProviderId,
        val protocol: SmartDnsProtocol,
        val latencyMs: Long,
        val message: String = "DNS timeout"
    ) : SmartDnsQueryOutcome()

    data class TlsVerificationError(
        val providerId: SmartDnsProviderId,
        val protocol: SmartDnsProtocol,
        val causeClass: String
    ) : SmartDnsQueryOutcome()

    data class NetworkError(
        val providerId: SmartDnsProviderId,
        val protocol: SmartDnsProtocol,
        val causeClass: String,
        val latencyMs: Long
    ) : SmartDnsQueryOutcome()
}
