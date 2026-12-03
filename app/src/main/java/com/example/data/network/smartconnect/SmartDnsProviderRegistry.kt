package com.example.data.network.smartconnect

import java.net.InetAddress

/**
 * Authoritative registry of Soyken Smart Connect DNS providers.
 * Contains ONLY Android System DNS plus the 6 explicitly approved external DNS providers:
 * Cloudflare, Google, AdGuard, Quad9 (encrypted DoH/DoT), and Comodo / OpenDNS (UDP/TCP 53).
 *
 * No unverified DoH/DoT endpoints are guessed or added.
 */
object SmartDnsProviderRegistry {

    val SYSTEM = SmartDnsProvider(
        id = SmartDnsProviderId.SYSTEM,
        host = null,
        priorityRank = 0
    )

    val CLOUDFLARE = SmartDnsProvider(
        id = SmartDnsProviderId.CLOUDFLARE,
        host = "1dot1dot1dot1.cloudflare-dns.com",
        dohUrl = "https://1dot1dot1dot1.cloudflare-dns.com/dns-query",
        dotHost = "1dot1dot1dot1.cloudflare-dns.com",
        dotPort = 853,
        bootstrapIpv4 = listOf("1.1.1.1", "1.0.0.1"),
        bootstrapIpv6 = listOf("2606:4700:4700::1111", "2606:4700:4700::1001"),
        priorityRank = 1
    )

    val GOOGLE = SmartDnsProvider(
        id = SmartDnsProviderId.GOOGLE,
        host = "dns.google",
        dohUrl = "https://dns.google/dns-query",
        dotHost = "dns.google",
        dotPort = 853,
        bootstrapIpv4 = listOf("8.8.8.8", "8.8.4.4"),
        bootstrapIpv6 = listOf("2001:4860:4860::8888", "2001:4860:4860::8844"),
        priorityRank = 2
    )

    val QUAD9 = SmartDnsProvider(
        id = SmartDnsProviderId.QUAD9,
        host = "dns.quad9.net",
        dohUrl = "https://dns.quad9.net/dns-query",
        dotHost = "dns.quad9.net",
        dotPort = 853,
        bootstrapIpv4 = listOf("9.9.9.9", "149.112.112.112"),
        bootstrapIpv6 = listOf("2620:fe::fe", "2620:fe::9"),
        priorityRank = 3
    )

    val ADGUARD = SmartDnsProvider(
        id = SmartDnsProviderId.ADGUARD,
        host = "unfiltered.adguard-dns.com",
        dohUrl = "https://unfiltered.adguard-dns.com/dns-query",
        dotHost = "unfiltered.adguard-dns.com",
        dotPort = 853,
        bootstrapIpv4 = listOf("94.140.14.140", "94.140.14.141"),
        bootstrapIpv6 = listOf("2a10:50c0::1:ff", "2a10:50c0::2:ff"),
        priorityRank = 4
    )

    val COMODO = SmartDnsProvider(
        id = SmartDnsProviderId.COMODO,
        host = null,
        classicServers = listOf("8.26.56.26", "8.20.247.20"),
        classicPort = 53,
        supportsTcpFallback = true,
        priorityRank = 5
    )

    val OPENDNS = SmartDnsProvider(
        id = SmartDnsProviderId.OPENDNS,
        host = null,
        classicServers = listOf("208.67.222.222", "208.67.220.220"),
        classicPort = 53,
        supportsTcpFallback = true,
        priorityRank = 6
    )

    val encryptedProviders: List<SmartDnsProvider> = listOf(
        CLOUDFLARE,
        GOOGLE,
        QUAD9,
        ADGUARD
    )

    val classicProviders: List<SmartDnsProvider> = listOf(
        COMODO,
        OPENDNS
    )

    val externalProviders: List<SmartDnsProvider> = encryptedProviders + classicProviders

    val allProviders: List<SmartDnsProvider> = listOf(SYSTEM) + externalProviders

    private val byId: Map<SmartDnsProviderId, SmartDnsProvider> =
        allProviders.associateBy { it.id }

    private val byHostLower: Map<String, SmartDnsProvider> =
        encryptedProviders.mapNotNull { p -> p.host?.lowercase()?.let { it to p } }.toMap()

    fun get(id: SmartDnsProviderId): SmartDnsProvider = byId.getValue(id)

    fun findByHost(hostname: String): SmartDnsProvider? =
        byHostLower[hostname.trim().trimEnd('.').lowercase()]

    /**
     * Resolves static official bootstrap addresses in memory for encrypted DoH/DoT provider
     * hostnames so DoH/DoT bootstrapping never creates infinite DNS recursion.
     * Preserves the provider hostname on each [InetAddress] for TLS SNI & X.509 verification.
     */
    fun bootstrapAddressesFor(
        provider: SmartDnsProvider,
        snapshot: SmartNetworkSnapshot = SmartNetworkSnapshot()
    ): List<InetAddress> {
        val host = provider.host ?: return emptyList()
        val v4 = provider.bootstrapIpv4.mapNotNull { ip ->
            runCatching {
                val raw = parseIpv4Bytes(ip) ?: return@runCatching null
                InetAddress.getByAddress(host, raw)
            }.getOrNull()
        }
        val v6 = provider.bootstrapIpv6.mapNotNull { ip ->
            runCatching {
                val raw = InetAddress.getByName(ip).address
                InetAddress.getByAddress(host, raw)
            }.getOrNull()
        }
        return when {
            snapshot.isIpv6OnlyOrNat64 -> v6 + v4
            snapshot.hasIpv4 && !snapshot.hasIpv6 -> v4
            else -> v4 + v6
        }
    }

    internal fun parseIpv4Bytes(ip: String): ByteArray? {
        val parts = ip.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val v = parts[i].toIntOrNull() ?: return null
            if (v !in 0..255) return null
            bytes[i] = v.toByte()
        }
        return bytes
    }
}
