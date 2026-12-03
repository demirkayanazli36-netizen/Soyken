package com.example.data.network.smartconnect

import java.net.InetAddress
import java.util.LinkedHashMap

/**
 * RAM-only, network-epoch-isolated DNS record cache and verified host connection profile memory.
 *
 * Strict invariants:
 * - DNS records strictly honor TTL (`expiresAtMs`). Zero stale serving (no 6-hour stale cache).
 * - Successful host profiles expire after 15 minutes and are capped at 100 entries (LRU).
 * - Only normalized hostnames are stored — never full URLs, credentials, tokens, or cookies.
 * - Writes carrying an outdated `networkEpoch` are silently discarded so old-network queries
 *   can never pollute the new network's cache.
 */
class SmartDnsCache(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val maxProfiles: Int = MAX_HOST_PROFILES,
    private val profileTtlMs: Long = HOST_PROFILE_TTL_MS,
    private val maxDnsRecords: Int = MAX_DNS_RECORDS
) {

    companion object {
        const val HOST_PROFILE_TTL_MS = 15L * 60L * 1_000L // 15 minutes
        const val MAX_HOST_PROFILES = 100
        const val MAX_DNS_RECORDS = 256
    }

    data class CachedDnsRecord(
        val epoch: Long,
        val normalizedHost: String,
        val addresses: List<InetAddress>,
        val providerId: SmartDnsProviderId,
        val protocol: SmartDnsProtocol,
        val expiresAtMs: Long,
        val cachedAtMs: Long
    )

    data class VerifiedHostProfile(
        val epoch: Long,
        val normalizedHost: String,
        val providerId: SmartDnsProviderId,
        val protocol: SmartDnsProtocol,
        val ipFamilyPreference: IpFamilyPreference,
        val tcpVerified: Boolean,
        val tlsVerified: Boolean,
        val expiresAtMs: Long,
        val updatedAtMs: Long
    )

    private val lock = Any()

    @Volatile
    private var activeEpoch: Long = 1L

    private val dnsRecords = object : LinkedHashMap<String, CachedDnsRecord>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedDnsRecord>?): Boolean {
            return size > maxDnsRecords
        }
    }

    private val hostProfiles = object : LinkedHashMap<String, VerifiedHostProfile>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VerifiedHostProfile>?): Boolean {
            return size > maxProfiles
        }
    }

    fun currentEpoch(): Long = activeEpoch

    fun onNetworkEpochChanged(newEpoch: Long) {
        synchronized(lock) {
            if (newEpoch != activeEpoch) {
                activeEpoch = newEpoch
                dnsRecords.clear()
                hostProfiles.clear()
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            dnsRecords.clear()
            hostProfiles.clear()
        }
    }

    fun getValidRecord(epoch: Long, host: String): CachedDnsRecord? {
        val key = sanitizeKey(host) ?: return null
        val now = clockMs()
        synchronized(lock) {
            if (epoch != activeEpoch) return null
            val entry = dnsRecords[key] ?: return null
            if (entry.epoch != activeEpoch || now >= entry.expiresAtMs || entry.addresses.isEmpty()) {
                dnsRecords.remove(key)
                return null
            }
            return entry
        }
    }

    /**
     * Stores a TTL-bounded DNS record ONLY if [epoch] matches [activeEpoch].
     * Returns `true` if stored, `false` if rejected due to stale epoch or invalid TTL/addresses.
     */
    fun putRecord(
        epoch: Long,
        host: String,
        addresses: List<InetAddress>,
        providerId: SmartDnsProviderId,
        protocol: SmartDnsProtocol,
        ttlSeconds: Long
    ): Boolean {
        val key = sanitizeKey(host) ?: return false
        // Strictly honor DNS TTL: NEVER cache TTL=0 records and NEVER extend short TTLs.
        if (addresses.isEmpty() || ttlSeconds <= 0L) return false
        val cappedTtlSec = ttlSeconds.coerceAtMost(SmartDnsWireCodec.MAX_TTL_SECONDS)
        val now = clockMs()
        synchronized(lock) {
            if (epoch != activeEpoch) return false
            dnsRecords[key] = CachedDnsRecord(
                epoch = epoch,
                normalizedHost = key,
                addresses = addresses.toList(),
                providerId = providerId,
                protocol = protocol,
                expiresAtMs = now + (cappedTtlSec * 1_000L),
                cachedAtMs = now
            )
            return true
        }
    }

    fun invalidateHostRecord(host: String) {
        val key = sanitizeKey(host) ?: return
        synchronized(lock) {
            dnsRecords.remove(key)
        }
    }

    fun getVerifiedProfile(epoch: Long, host: String): VerifiedHostProfile? {
        val key = sanitizeKey(host) ?: return null
        val now = clockMs()
        synchronized(lock) {
            if (epoch != activeEpoch) return null
            val profile = hostProfiles[key] ?: return null
            if (profile.epoch != activeEpoch || now >= profile.expiresAtMs) {
                hostProfiles.remove(key)
                return null
            }
            return profile
        }
    }

    fun putVerifiedProfile(
        epoch: Long,
        host: String,
        providerId: SmartDnsProviderId,
        protocol: SmartDnsProtocol,
        ipFamilyPreference: IpFamilyPreference,
        tcpVerified: Boolean,
        tlsVerified: Boolean
    ): Boolean {
        val key = sanitizeKey(host) ?: return false
        val now = clockMs()
        synchronized(lock) {
            if (epoch != activeEpoch) return false
            hostProfiles[key] = VerifiedHostProfile(
                epoch = epoch,
                normalizedHost = key,
                providerId = providerId,
                protocol = protocol,
                ipFamilyPreference = ipFamilyPreference,
                tcpVerified = tcpVerified,
                tlsVerified = tlsVerified,
                expiresAtMs = now + profileTtlMs,
                updatedAtMs = now
            )
            return true
        }
    }

    fun updateIpFamilyPreference(
        epoch: Long,
        host: String,
        preference: IpFamilyPreference
    ): Boolean {
        val key = sanitizeKey(host) ?: return false
        val now = clockMs()
        synchronized(lock) {
            if (epoch != activeEpoch) return false
            val existing = hostProfiles[key]
            if (existing != null && existing.epoch == activeEpoch && now < existing.expiresAtMs) {
                hostProfiles[key] = existing.copy(
                    ipFamilyPreference = preference,
                    updatedAtMs = now,
                    expiresAtMs = now + profileTtlMs
                )
            } else {
                hostProfiles[key] = VerifiedHostProfile(
                    epoch = epoch,
                    normalizedHost = key,
                    providerId = SmartDnsProviderId.SYSTEM,
                    protocol = SmartDnsProtocol.SYSTEM,
                    ipFamilyPreference = preference,
                    tcpVerified = false,
                    tlsVerified = false,
                    expiresAtMs = now + profileTtlMs,
                    updatedAtMs = now
                )
            }
            return true
        }
    }

    fun invalidateHostProfile(host: String) {
        val key = sanitizeKey(host) ?: return
        synchronized(lock) {
            hostProfiles.remove(key)
        }
    }

    fun dnsRecordCount(): Int = synchronized(lock) { dnsRecords.size }

    fun profileCount(): Int = synchronized(lock) { hostProfiles.size }

    private fun sanitizeKey(host: String): String? {
        val clean = host.trim()
            .substringBefore('|')
            .substringAfter("://", host.trim())
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('@')
            .substringBefore(':')
            .trimEnd('.')
            .lowercase()
        return clean.takeIf { it.isNotEmpty() }
    }
}
