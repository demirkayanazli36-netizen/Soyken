package com.example.data.network.smartconnect

import com.example.data.network.MediaNetworkClient
import com.example.data.network.StreamAccelerator
import okhttp3.Dns
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class PinnedProviderAttempt(
    val epoch: Long,
    val sessionId: Long,
    val host: String,
    val providerId: SmartDnsProviderId,
    val attemptIndex: Int,
    val totalCandidates: Int,
    val allowClassicFallback: Boolean = true
)

data class SmartDnsRotationPlan(
    val nextProviderId: SmartDnsProviderId?,
    val previousProviderId: SmartDnsProviderId?,
    val attemptIndex: Int,
    val totalCandidates: Int,
    val remainingCandidates: List<SmartDnsProviderId>,
    val exhausted: Boolean
)

/**
 * Soyken Smart Connect 2.0 adaptive DNS resolution engine implementing OkHttp [Dns].
 *
 * Architecture & Security Guarantees:
 * - Zero VPN/proxy; preserves original URL, Host header, and TLS SNI hostname on every [InetAddress].
 * - Zero static provider order when real measurements exist: uses [SmartDnsHealthMonitor] combining
 *   background DNS speed benchmarks + real media connection reachability.
 * - Starts immediately with safe default (Android System DNS) when background benchmark data is not
 *   yet ready; NEVER blocks startup or first playback waiting for benchmarks.
 * - Explicit per-attempt forced provider pinning (`prepareNextProviderForRecovery`) guarantees genuine
 *   DNS provider switching on media connect failures, with zero stale cache reuse, zero silent revert
 *   to an excluded provider, and same-IP-set loop avoidance.
 * - Strictly enforces Android System DNS ONLY when VPN, Android Private DNS, or local/LAN domain is active.
 * - Strictly never bypasses DNS security filters, authoritative NXDOMAIN, or TLS verification errors.
 * - Never downgrades from encrypted DoH/DoT to classic UDP/TCP 53 on TLS verification errors.
 */
class SmartDnsResolverEngine(
    private val transport: SmartDnsTransport = DefaultSmartDnsTransport(),
    private val networkSnapshotProvider: () -> SmartNetworkSnapshot = { SmartNetworkMonitor.currentSnapshot },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    val cache: SmartDnsCache = SmartDnsCache(clockMs = clockMs),
    val healthMonitor: SmartDnsHealthMonitor = SmartDnsHealthMonitor(clockMs = clockMs),
    private val remainingBudgetMsProvider: () -> Long = { SmartConnectRecoveryController.MAX_TOTAL_BUDGET_MS }
) : Dns {

    companion object {
        const val MAX_CONCURRENT_EXTERNAL_QUERIES = 2
        const val MAX_SAME_IP_TRANSIENT_RETRIES = 2
        private const val SINGLE_QUERY_WAIT_MS = 2_800L
        private const val MIN_REMAINING_BUDGET_FOR_EXTERNAL_DNS_MS = 500L

        private val LOCAL_SUFFIXES = listOf(
            ".local",
            ".lan",
            ".home",
            ".home.arpa",
            ".internal",
            ".intranet",
            ".localdomain",
            ".corp",
            ".private"
        )
    }

    data class LastResolutionMeta(
        val epoch: Long,
        val normalizedHost: String,
        val providerId: SmartDnsProviderId,
        val protocol: SmartDnsProtocol,
        val addresses: List<InetAddress>,
        val ttlSeconds: Long,
        val wasAuthoritativeNxDomain: Boolean = false,
        val wasSecurityFiltered: Boolean = false,
        val hadTlsVerificationError: Boolean = false,
        val resolvedAtMs: Long = System.currentTimeMillis(),
        val sessionId: Long? = null
    ) {
        val isPolicyOrAuthoritativeBlock: Boolean
            get() = wasAuthoritativeNxDomain || wasSecurityFiltered
    }

    private val externalSlots = Semaphore(MAX_CONCURRENT_EXTERNAL_QUERIES, true)
    private val queryExecutor = Executors.newFixedThreadPool(MAX_CONCURRENT_EXTERNAL_QUERIES) { r ->
        Thread(r, "SmartDnsQuery").apply { isDaemon = true }
    }
    private val activeForegroundLookups = AtomicInteger(0)
    private val inFlightExternalFutures = CopyOnWriteArraySet<Future<*>>()

    private val lastHostResolution = ConcurrentHashMap<String, LastResolutionMeta>()
    private val hostIpPreference = ConcurrentHashMap<String, IpFamilyPreference>()
    private val recoveryExcludedProviders = ConcurrentHashMap<String, MutableSet<SmartDnsProviderId>>()
    private val hostFailedIpSets = ConcurrentHashMap<String, MutableSet<String>>()
    private val hostHadTlsError = ConcurrentHashMap<String, Boolean>()
    private val pinnedAttemptByHost = ConcurrentHashMap<String, PinnedProviderAttempt>()
    private val activeMediaSessionByHost = ConcurrentHashMap<String, Pair<Long, Long>>()
    private val sameIpTransientRetriesByHost = ConcurrentHashMap<String, AtomicInteger>()

    fun isForegroundLookupActive(): Boolean = activeForegroundLookups.get() > 0

    fun isClassicPolicyAllowedForEpoch(): Boolean {
        val snap = networkSnapshotProvider()
        if (!snap.isConnected || snap.shouldPreferSystemDns) return false
        return hostHadTlsError.values.none { it }
    }

    fun onNetworkEpochChanged(snapshot: SmartNetworkSnapshot) {
        cancelInFlightQueries()
        cache.onNetworkEpochChanged(snapshot.epoch)
        healthMonitor.onNetworkEpochChanged(snapshot.epoch)
        lastHostResolution.clear()
        hostIpPreference.clear()
        recoveryExcludedProviders.clear()
        hostFailedIpSets.clear()
        hostHadTlsError.clear()
        pinnedAttemptByHost.clear()
        activeMediaSessionByHost.clear()
        sameIpTransientRetriesByHost.clear()
        transport.evictIdleConnections()
    }

    /**
     * Immediately interrupts & cancels all in-flight external DNS futures and DoH network calls.
     */
    fun cancelInFlightQueries(): Int {
        var cancelled = 0
        for (f in inFlightExternalFutures) {
            if (f.cancel(true)) cancelled++
        }
        inFlightExternalFutures.clear()
        runCatching { transport.cancelActiveQueries() }
        return cancelled
    }

    fun getLastResolutionMeta(host: String): LastResolutionMeta? {
        val norm = normalizeHost(host)
        val meta = lastHostResolution[norm] ?: return null
        val currentEpoch = networkSnapshotProvider().epoch
        return if (meta.epoch == currentEpoch) meta else null
    }

    fun getPinnedAttempt(host: String): PinnedProviderAttempt? {
        val norm = normalizeHost(host)
        val pinned = pinnedAttemptByHost[norm] ?: return null
        val currentEpoch = networkSnapshotProvider().epoch
        return if (pinned.epoch == currentEpoch) pinned else null
    }

    fun getExcludedProvidersForHost(host: String): Set<SmartDnsProviderId> {
        val norm = normalizeHost(host)
        return recoveryExcludedProviders[norm]?.toSet().orEmpty()
    }

    fun getFailedIpsForHost(host: String): Set<String> {
        val norm = normalizeHost(host)
        return hostFailedIpSets[norm]?.toSet().orEmpty()
    }

    fun bindMediaSession(host: String?, sessionId: Long) {
        if (host.isNullOrBlank() || sessionId <= 0L) return
        val norm = normalizeHost(host)
        val epoch = networkSnapshotProvider().epoch
        activeMediaSessionByHost[norm] = epoch to sessionId
    }

    fun unbindMediaSession(sessionId: Long) {
        if (sessionId <= 0L) return
        val iterator = activeMediaSessionByHost.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.second == sessionId) {
                iterator.remove()
            }
        }
    }

    fun getBoundMediaSessionId(host: String, epoch: Long = networkSnapshotProvider().epoch): Long? {
        val norm = normalizeHost(host)
        val bound = activeMediaSessionByHost[norm] ?: return null
        return if (bound.first == epoch) bound.second else null
    }

    fun clearPinnedAttemptForSession(sessionId: Long) {
        if (sessionId <= 0L) return
        val iterator = pinnedAttemptByHost.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value.sessionId == sessionId) {
                iterator.remove()
            }
        }
        unbindMediaSession(sessionId)
    }

    fun clearRecoveryExclusions(host: String) {
        val norm = normalizeHost(host)
        recoveryExcludedProviders.remove(norm)
        hostFailedIpSets.remove(norm)
        pinnedAttemptByHost.remove(norm)
        sameIpTransientRetriesByHost.remove(norm)
    }

    /**
     * Builds the dynamic candidate provider order for [host] under [snapshot].
     * - VPN / Private DNS / local domain -> strictly `[SYSTEM]` ONLY.
     * - Ready benchmark -> fastest healthy encrypted provider first, then remaining encrypted,
     *   then SYSTEM, then classic (ONLY when policy permits).
     * - No benchmark yet -> safe default `SYSTEM` first, then dynamically ranked encrypted,
     *   then classic (ONLY when policy permits).
     * - DoH and DoT of the same provider are NEVER counted as separate providers.
     */
    fun buildCandidatePlan(
        host: String,
        snapshot: SmartNetworkSnapshot = networkSnapshotProvider(),
        allowClassicFallback: Boolean = true,
        includeExcluded: Boolean = false
    ): List<SmartDnsProviderId> {
        val norm = normalizeHost(host)
        if (snapshot.shouldPreferSystemDns || isLocalOrPrivateHostname(norm)) {
            return listOf(SmartDnsProviderId.SYSTEM)
        }

        val now = clockMs()
        val excluded = if (includeExcluded) emptySet() else getExcludedProvidersForHost(norm)
        val lastMeta = getLastResolutionMeta(norm)
        val classicPermitted = allowClassicFallback &&
            hostHadTlsError[norm] != true &&
            lastMeta?.isPolicyOrAuthoritativeBlock != true &&
            lastMeta?.hadTlsVerificationError != true

        val rankedEncrypted = healthMonitor.rankProviders(
            SmartDnsProviderRegistry.encryptedProviders,
            snapshot,
            now
        ).map { it.id }

        val rankedClassic = if (classicPermitted) {
            healthMonitor.rankProviders(
                SmartDnsProviderRegistry.classicProviders,
                snapshot,
                now
            ).map { it.id }
        } else {
            emptyList()
        }

        val systemInCooldown = healthMonitor.isInCooldown(SmartDnsProviderId.SYSTEM, now)
        val fullOrder = if (healthMonitor.hasReadyBenchmark(snapshot.epoch, now) || systemInCooldown) {
            buildList {
                addAll(rankedEncrypted)
                if (!systemInCooldown) {
                    add(SmartDnsProviderId.SYSTEM)
                }
                addAll(rankedClassic)
                if (systemInCooldown) {
                    add(SmartDnsProviderId.SYSTEM)
                }
            }
        } else {
            buildList {
                add(SmartDnsProviderId.SYSTEM)
                addAll(rankedEncrypted)
                addAll(rankedClassic)
            }
        }

        return fullOrder.distinct().filter { it !in excluded }
    }

    /**
     * Returns total eligible candidate count for [host] in this epoch (for real UI `(X/Y)` progress
     * and recovery controller bounds).
     */
    fun totalEligibleCandidateCount(
        host: String,
        snapshot: SmartNetworkSnapshot = networkSnapshotProvider(),
        allowClassicFallback: Boolean = true
    ): Int {
        return buildCandidatePlan(
            host = host,
            snapshot = snapshot,
            allowClassicFallback = allowClassicFallback,
            includeExcluded = true
        ).size
    }

    /**
     * Advances a recovery session to the next distinct eligible DNS provider for [host]:
     * 1. Marks the failed provider excluded ONLY for `(epoch, host)` (never globally across hosts).
     * 2. Records failed IP addresses for duplicate-IP loop avoidance.
     * 3. Invalidates host DNS cache, failed host profile, and StreamAccelerator host profile.
     * 4. Cancels stale in-flight DNS queries.
     * 5. Pins the next eligible DNS provider so the upcoming `lookup(host)` genuinely queries it.
     */
    fun prepareNextProviderForRecovery(
        host: String,
        sessionId: Long,
        failedProviderId: SmartDnsProviderId? = null,
        failedAddresses: List<InetAddress> = emptyList(),
        preferIpv4Fallback: Boolean = false,
        allowClassicFallback: Boolean = true
    ): SmartDnsRotationPlan {
        val norm = normalizeHost(host)
        val snapshot = networkSnapshotProvider()
        val previousMeta = getLastResolutionMeta(norm)
        val previousProvider = failedProviderId
            ?: pinnedAttemptByHost[norm]?.takeIf { it.epoch == snapshot.epoch }?.providerId
            ?: previousMeta?.providerId

        val excludedSet = recoveryExcludedProviders.computeIfAbsent(norm) {
            java.util.Collections.synchronizedSet(LinkedHashSet())
        }
        if (previousProvider != null) {
            excludedSet.add(previousProvider)
        }

        val failedIps = hostFailedIpSets.computeIfAbsent(norm) {
            java.util.Collections.synchronizedSet(LinkedHashSet())
        }
        val addrsToRecord = failedAddresses.ifEmpty { previousMeta?.addresses.orEmpty() }
        for (addr in addrsToRecord) {
            addr.hostAddress?.takeIf { it.isNotBlank() }?.let { failedIps.add(it) }
        }

        // Invalidate stale cache, verified profile, CDN/server profile, and cancel active DNS queries
        cache.invalidateHostRecord(norm)
        cache.invalidateHostProfile(norm)
        StreamAccelerator.invalidateHost(norm)
        cancelInFlightQueries()

        if (preferIpv4Fallback && snapshot.hasIpv4 && !snapshot.isIpv6OnlyOrNat64) {
            hostIpPreference[norm] = IpFamilyPreference.PREFER_IPV4
        }

        if (snapshot.shouldPreferSystemDns || isLocalOrPrivateHostname(norm)) {
            pinnedAttemptByHost.remove(norm)
            return SmartDnsRotationPlan(
                nextProviderId = null,
                previousProviderId = previousProvider,
                attemptIndex = 1,
                totalCandidates = 1,
                remainingCandidates = emptyList(),
                exhausted = true
            )
        }

        val fullPlan = buildCandidatePlan(
            host = norm,
            snapshot = snapshot,
            allowClassicFallback = allowClassicFallback,
            includeExcluded = true
        )
        val remaining = fullPlan.filter { it !in excludedSet }
        if (remaining.isEmpty()) {
            pinnedAttemptByHost.remove(norm)
            return SmartDnsRotationPlan(
                nextProviderId = null,
                previousProviderId = previousProvider,
                attemptIndex = fullPlan.size,
                totalCandidates = fullPlan.size,
                remainingCandidates = emptyList(),
                exhausted = true
            )
        }

        val nextProvider = remaining.first()
        val attemptIndex = (fullPlan.size - remaining.size + 1).coerceIn(1, fullPlan.size)
        pinnedAttemptByHost[norm] = PinnedProviderAttempt(
            epoch = snapshot.epoch,
            sessionId = sessionId,
            host = norm,
            providerId = nextProvider,
            attemptIndex = attemptIndex,
            totalCandidates = fullPlan.size,
            allowClassicFallback = allowClassicFallback
        )

        return SmartDnsRotationPlan(
            nextProviderId = nextProvider,
            previousProviderId = previousProvider,
            attemptIndex = attemptIndex,
            totalCandidates = fullPlan.size,
            remainingCandidates = remaining,
            exhausted = false
        )
    }

    /**
     * Backward-compatible recovery helper that excludes the failed provider, invalidates caches,
     * and pins the next eligible DNS provider for [host].
     */
    fun prepareAlternativeForRecovery(
        host: String,
        preferIpv4Fallback: Boolean = false
    ) {
        prepareNextProviderForRecovery(
            host = host,
            sessionId = 0L,
            failedProviderId = null,
            failedAddresses = emptyList(),
            preferIpv4Fallback = preferIpv4Fallback,
            allowClassicFallback = true
        )
    }

    /**
     * Records real media connection telemetry (TCP / TLS outcome).
     * Never promotes a provider to a 15-minute VerifiedHostProfile until real HTTP 2xx + media bytes
     * are verified via [recordVerifiedMediaStreamSuccess].
     */
    fun recordRealMediaConnectionResult(
        host: String,
        connectedAddress: InetAddress?,
        tcpSucceeded: Boolean,
        tlsAttempted: Boolean,
        tlsSucceeded: Boolean,
        failureThrowable: Throwable? = null,
        mediaBytesVerified: Boolean = false,
        explicitMeta: LastResolutionMeta? = null,
        expectedSessionId: Long? = null
    ) {
        val norm = normalizeHost(host)
        val snapshot = networkSnapshotProvider()
        val meta = resolveValidatedMeta(norm, snapshot.epoch, explicitMeta, expectedSessionId) ?: return

        healthMonitor.recordRealMediaConnection(
            epoch = snapshot.epoch,
            providerId = meta.providerId,
            tcpSucceeded = tcpSucceeded,
            tlsAttempted = tlsAttempted,
            tlsSucceeded = tlsSucceeded
        )

        if (tcpSucceeded && (!tlsAttempted || tlsSucceeded) && mediaBytesVerified) {
            val ipPref = when {
                snapshot.isIpv6OnlyOrNat64 -> IpFamilyPreference.DUAL_STACK
                connectedAddress is Inet4Address && hostIpPreference[norm] == IpFamilyPreference.PREFER_IPV4 ->
                    IpFamilyPreference.PREFER_IPV4
                else -> IpFamilyPreference.DUAL_STACK
            }
            cache.putVerifiedProfile(
                epoch = snapshot.epoch,
                host = norm,
                providerId = meta.providerId,
                protocol = meta.protocol,
                ipFamilyPreference = ipPref,
                tcpVerified = true,
                tlsVerified = !tlsAttempted || tlsSucceeded
            )
            clearRecoveryExclusions(norm)
        } else if (!tcpSucceeded) {
            if (connectedAddress != null) {
                hostFailedIpSets.computeIfAbsent(norm) {
                    java.util.Collections.synchronizedSet(LinkedHashSet())
                }.add(connectedAddress.hostAddress ?: "")
            }
            if (connectedAddress is Inet6Address &&
                snapshot.hasIpv4 &&
                !snapshot.isIpv6OnlyOrNat64 &&
                isRouteOrUnreachableError(failureThrowable)
            ) {
                hostIpPreference[norm] = IpFamilyPreference.PREFER_IPV4
            }
            // Remove failed provider's host profile immediately so retries do not stick to it
            cache.invalidateHostProfile(norm)
        }
    }

    /**
     * Promotes the exact DNS provider that resolved [host] into the 15-minute VerifiedHostProfile
     * ONLY after real media playback is proven (HTTP 2xx AND bytesReceived > 0 AND valid TLS if HTTPS).
     */
    fun recordVerifiedMediaStreamSuccess(
        host: String,
        httpStatusCode: Int,
        bytesReceived: Long,
        connectedAddress: InetAddress? = null,
        tlsAttempted: Boolean = false,
        tlsSucceeded: Boolean = true,
        explicitMeta: LastResolutionMeta? = null,
        expectedSessionId: Long? = null
    ): Boolean {
        if (httpStatusCode !in 200..299 || bytesReceived <= 0L) return false
        if (tlsAttempted && !tlsSucceeded) return false
        val norm = normalizeHost(host)
        val snapshot = networkSnapshotProvider()
        val meta = resolveValidatedMeta(norm, snapshot.epoch, explicitMeta, expectedSessionId) ?: return false

        if (healthMonitor.getHealth(meta.providerId).realTcpSuccesses == 0) {
            healthMonitor.recordRealMediaConnection(
                epoch = snapshot.epoch,
                providerId = meta.providerId,
                tcpSucceeded = true,
                tlsAttempted = tlsAttempted,
                tlsSucceeded = tlsSucceeded
            )
        }
        val ipPref = when {
            snapshot.isIpv6OnlyOrNat64 -> IpFamilyPreference.DUAL_STACK
            connectedAddress is Inet4Address && hostIpPreference[norm] == IpFamilyPreference.PREFER_IPV4 ->
                IpFamilyPreference.PREFER_IPV4
            else -> IpFamilyPreference.DUAL_STACK
        }
        cache.putVerifiedProfile(
            epoch = snapshot.epoch,
            host = norm,
            providerId = meta.providerId,
            protocol = meta.protocol,
            ipFamilyPreference = ipPref,
            tcpVerified = true,
            tlsVerified = !tlsAttempted || tlsSucceeded
        )
        clearRecoveryExclusions(norm)
        return true
    }

    private fun resolveValidatedMeta(
        normalizedHost: String,
        currentEpoch: Long,
        explicitMeta: LastResolutionMeta?,
        expectedSessionId: Long? = null
    ): LastResolutionMeta? {
        val candidate = if (explicitMeta != null) {
            if (explicitMeta.epoch != currentEpoch) return null
            if (!explicitMeta.normalizedHost.equals(normalizedHost, ignoreCase = true)) return null
            explicitMeta
        } else {
            val stored = lastHostResolution[normalizedHost] ?: return null
            if (stored.epoch != currentEpoch) return null
            stored
        }
        if (expectedSessionId != null && expectedSessionId > 0L &&
            candidate.sessionId != null && candidate.sessionId > 0L &&
            candidate.sessionId != expectedSessionId
        ) {
            return null
        }
        return candidate
    }

    override fun lookup(hostname: String): List<InetAddress> {
        val trimmed = hostname.trim()
        if (trimmed.isEmpty()) throw UnknownHostException("Empty hostname")

        activeForegroundLookups.incrementAndGet()
        try {
            return resolveInternal(trimmed)
        } finally {
            activeForegroundLookups.decrementAndGet()
        }
    }

    private fun resolveInternal(hostname: String): List<InetAddress> {
        val norm = normalizeHost(hostname)
        val snapshot = networkSnapshotProvider()
        val activeSessionId = getBoundMediaSessionId(norm, snapshot.epoch)

        // 1. Direct IP literals bypass DNS completely
        if (MediaNetworkClient.isIpLiteral(norm)) {
            return Dns.SYSTEM.lookup(hostname)
        }

        // 2. VPN or Android Private DNS active -> strictly Android System DNS ONLY
        if (snapshot.shouldPreferSystemDns) {
            return resolveStrictlyViaSystemDns(hostname, norm, snapshot, cacheRecord = false, sessionId = activeSessionId)
        }

        // 3. Local/LAN/mDNS/private domains -> strictly Android System DNS ONLY
        if (isLocalOrPrivateHostname(norm)) {
            return resolveStrictlyViaSystemDns(hostname, norm, snapshot, cacheRecord = false, sessionId = activeSessionId)
        }

        val ipPref = resolveIpPreference(norm, snapshot)

        // 4. Active Smart Connect 2.0 pinned recovery attempt -> genuine forced provider resolution
        //    (NEVER serves stale RAM cache, NEVER silently reverts to an excluded provider!)
        val pinned = pinnedAttemptByHost[norm]?.takeIf { it.epoch == snapshot.epoch }
        if (pinned != null) {
            return resolvePinnedRecoveryAttempt(hostname, norm, pinned, snapshot, ipPref)
        }

        val now = clockMs()
        val excluded = getExcludedProvidersForHost(norm)
        val fastestBenchmarked = healthMonitor.selectFastestReadyEncryptedProvider(
            snapshot = snapshot,
            excluded = excluded,
            nowMs = now
        )
        val benchmarkCompletedAt = healthMonitor.benchmarkCompletedAtMs(snapshot.epoch)

        // 5. Valid in-memory TTL-bound DNS cache hit (current epoch ONLY; zero stale serving)
        //    NOTE (Checklist #2): If a pre-benchmark SYSTEM record was cached before background DNS
        //    speed measurements completed, bypass it so the newly benchmarked fastest encrypted
        //    provider handles new stream connections immediately.
        val cached = cache.getValidRecord(snapshot.epoch, norm)
        val supersededPreBenchmarkSystemCache = cached != null &&
            cached.providerId == SmartDnsProviderId.SYSTEM &&
            fastestBenchmarked != null &&
            benchmarkCompletedAt > 0L &&
            cached.cachedAtMs <= benchmarkCompletedAt
        if (cached != null && !supersededPreBenchmarkSystemCache && cached.addresses.isNotEmpty()) {
            val ordered = orderAddresses(cached.addresses, ipPref, snapshot)
            val remainingTtl = ((cached.expiresAtMs - now) / 1_000L).coerceAtLeast(1L)
            recordLastMeta(norm, snapshot.epoch, cached.providerId, cached.protocol, ordered, remainingTtl, sessionId = activeSessionId)
            SmartConnectDiagnostics.onDnsSuccess(
                host = norm,
                providerId = cached.providerId,
                protocol = cached.protocol,
                latencyMs = 0L,
                ttlSeconds = remainingTtl,
                addressCount = ordered.size,
                fromCache = true,
                epoch = snapshot.epoch,
                sessionId = activeSessionId
            )
            return ordered
        }

        // 6. Verified 15-minute Host Profile reuse (current epoch ONLY)
        //    NOTE (Checklist #2): If a pre-benchmark SYSTEM profile existed before background DNS
        //    speed measurements completed, let the newly benchmarked fastest encrypted provider win
        //    on a fresh stream connection instead of sticking to pre-benchmark SYSTEM!
        val profile = cache.getVerifiedProfile(snapshot.epoch, norm)
        val supersededPreBenchmarkSystemProfile = profile != null &&
            profile.providerId == SmartDnsProviderId.SYSTEM &&
            fastestBenchmarked != null &&
            benchmarkCompletedAt > 0L &&
            profile.updatedAtMs <= benchmarkCompletedAt
        if (profile != null &&
            !supersededPreBenchmarkSystemProfile &&
            profile.providerId !in excluded &&
            !healthMonitor.isInCooldown(profile.providerId, now)
        ) {
            val profileProvider = SmartDnsProviderRegistry.get(profile.providerId)
            val profileOutcome = queryProviderBestProtocol(
                provider = profileProvider,
                hostname = hostname,
                norm = norm,
                snapshot = snapshot,
                preferredProtocol = profile.protocol,
                sessionId = activeSessionId,
                attempt = null,
                totalCandidates = null
            )
            if (isEpochOrPolicyInvalidated(snapshot)) {
                return resolveAfterPolicyShift(hostname, norm, activeSessionId)
            }
            if (profileOutcome is SmartDnsQueryOutcome.Success && profileOutcome.addresses.isNotEmpty()) {
                return finalizeSuccess(norm, snapshot, profileOutcome, ipPref, sessionId = activeSessionId, attempt = null, totalCandidates = null)
            }
            if (profileOutcome is SmartDnsQueryOutcome.NxDomain ||
                profileOutcome is SmartDnsQueryOutcome.SecurityFiltered
            ) {
                return abortPolicyOrNxDomain(norm, snapshot.epoch, profileOutcome, activeSessionId)
            }
            // Verified profile failed transiently -> invalidate profile and fall through cleanly
            cache.invalidateHostProfile(norm)
        }

        // 7. Smart Connect 2.0 ready background benchmark fast-path (Section 3 & Checklist #2):
        //    If benchmark data is already available for this epoch, start directly on the fastest
        //    healthy encrypted provider without blocking or waiting.
        val triedInThisCall = LinkedHashSet<SmartDnsProviderId>()
        val eligibleTotal = totalEligibleCandidateCount(norm, snapshot)
        if (fastestBenchmarked != null && hasBudgetForExternalDns()) {
            triedInThisCall.add(fastestBenchmarked.id)
            SmartConnectDiagnostics.onProviderSelected(
                epoch = snapshot.epoch,
                sessionId = activeSessionId,
                providerId = fastestBenchmarked.id,
                attempt = 1,
                totalCandidates = eligibleTotal,
                host = norm,
                reason = "benchmark_fastest_encrypted"
            )
            val benchOutcome = queryEncryptedProvider(
                provider = fastestBenchmarked,
                hostname = hostname,
                norm = norm,
                snapshot = snapshot,
                sessionId = activeSessionId,
                attempt = 1,
                totalCandidates = eligibleTotal
            )
            if (isEpochOrPolicyInvalidated(snapshot)) {
                return resolveAfterPolicyShift(hostname, norm, activeSessionId)
            }
            when (benchOutcome) {
                is SmartDnsQueryOutcome.Success -> {
                    if (benchOutcome.addresses.isNotEmpty()) {
                        return finalizeSuccess(norm, snapshot, benchOutcome, ipPref, activeSessionId, 1, eligibleTotal)
                    }
                }
                is SmartDnsQueryOutcome.NxDomain,
                is SmartDnsQueryOutcome.SecurityFiltered -> {
                    return abortPolicyOrNxDomain(norm, snapshot.epoch, benchOutcome, activeSessionId)
                }
                is SmartDnsQueryOutcome.TlsVerificationError -> {
                    hostHadTlsError[norm] = true
                    recordLastMeta(
                        norm, snapshot.epoch, benchOutcome.providerId, benchOutcome.protocol,
                        emptyList(), 0L, hadTlsVerificationError = true, sessionId = activeSessionId
                    )
                    throw UnknownHostException("Encrypted DNS TLS verification failed for $norm")
                }
                else -> Unit
            }
        }

        // 8. Safe default Android System DNS (immediate when no benchmark is ready yet, and not excluded)
        if (SmartDnsProviderId.SYSTEM !in excluded && SmartDnsProviderId.SYSTEM !in triedInThisCall) {
            triedInThisCall.add(SmartDnsProviderId.SYSTEM)
            val sysAttempt = if (activeSessionId != null) 1 else null
            val sysTotal = if (activeSessionId != null) eligibleTotal else null
            val sysOutcome = querySystemTracked(hostname, norm, snapshot, activeSessionId, sysAttempt, sysTotal)
            if (sysOutcome is SmartDnsQueryOutcome.Success && sysOutcome.addresses.isNotEmpty()) {
                return finalizeSuccess(norm, snapshot, sysOutcome, ipPref, activeSessionId, sysAttempt, sysTotal)
            }
        }

        // Enforce shared 45-second budget BEFORE external DNS queries
        if (!hasBudgetForExternalDns()) {
            cancelInFlightQueries()
            throw UnknownHostException("Smart Connect recovery budget exhausted for $norm")
        }

        // 9. Dynamically ranked encrypted DNS providers (Cloudflare, Google, Quad9, AdGuard Unfiltered)
        val encryptedCandidates = healthMonitor.rankProviders(
            SmartDnsProviderRegistry.encryptedProviders.filter {
                it.id !in excluded && it.id !in triedInThisCall
            },
            snapshot,
            clockMs()
        )

        var sawTlsVerificationError = hostHadTlsError[norm] == true
        var sawNxDomainOrSecurityBlock = false

        for (provider in encryptedCandidates) {
            if (isEpochOrPolicyInvalidated(snapshot)) {
                return resolveAfterPolicyShift(hostname, norm, activeSessionId)
            }
            if (!hasBudgetForExternalDns()) {
                cancelInFlightQueries()
                throw UnknownHostException("Smart Connect recovery budget exhausted for $norm")
            }
            if (healthMonitor.isInCooldown(provider.id, clockMs())) continue
            triedInThisCall.add(provider.id)

            val outcome = queryEncryptedProvider(
                provider = provider,
                hostname = hostname,
                norm = norm,
                snapshot = snapshot,
                sessionId = activeSessionId,
                attempt = null,
                totalCandidates = null
            )
            if (isEpochOrPolicyInvalidated(snapshot)) {
                return resolveAfterPolicyShift(hostname, norm, activeSessionId)
            }
            when (outcome) {
                is SmartDnsQueryOutcome.Success -> {
                    if (outcome.addresses.isNotEmpty()) {
                        return finalizeSuccess(norm, snapshot, outcome, ipPref, activeSessionId, null, null)
                    }
                }
                is SmartDnsQueryOutcome.NxDomain -> {
                    sawNxDomainOrSecurityBlock = true
                    recordLastMeta(
                        norm, snapshot.epoch, outcome.providerId, outcome.protocol,
                        emptyList(), 0L, wasAuthoritativeNxDomain = true, sessionId = activeSessionId
                    )
                    throw UnknownHostException("Authoritative NXDOMAIN for $norm")
                }
                is SmartDnsQueryOutcome.SecurityFiltered -> {
                    sawNxDomainOrSecurityBlock = true
                    recordLastMeta(
                        norm, snapshot.epoch, outcome.providerId, outcome.protocol,
                        emptyList(), 0L, wasSecurityFiltered = true, sessionId = activeSessionId
                    )
                    throw UnknownHostException("DNS security policy blocked $norm")
                }
                is SmartDnsQueryOutcome.TlsVerificationError -> {
                    sawTlsVerificationError = true
                    hostHadTlsError[norm] = true
                    recordLastMeta(
                        norm, snapshot.epoch, outcome.providerId, outcome.protocol,
                        emptyList(), 0L, hadTlsVerificationError = true, sessionId = activeSessionId
                    )
                }
                else -> Unit
            }
        }

        // NEVER downgrade to classic UDP/TCP 53 on TLS verification error, NXDOMAIN, or security filter!
        if (sawTlsVerificationError || sawNxDomainOrSecurityBlock) {
            throw UnknownHostException("Encrypted DNS refused insecure downgrade for $norm")
        }

        // 10. Classic UDP/TCP 53 fallback (Comodo, OpenDNS) ONLY when policy allows
        val classicCandidates = healthMonitor.rankProviders(
            SmartDnsProviderRegistry.classicProviders.filter {
                it.id !in excluded && it.id !in triedInThisCall
            },
            snapshot,
            clockMs()
        )
        for (provider in classicCandidates) {
            if (isEpochOrPolicyInvalidated(snapshot)) {
                return resolveAfterPolicyShift(hostname, norm, activeSessionId)
            }
            if (!hasBudgetForExternalDns()) {
                cancelInFlightQueries()
                throw UnknownHostException("Smart Connect recovery budget exhausted for $norm")
            }
            if (healthMonitor.isInCooldown(provider.id, clockMs())) continue
            triedInThisCall.add(provider.id)

            val outcome = queryClassicProvider(
                provider = provider,
                hostname = hostname,
                norm = norm,
                snapshot = snapshot,
                sessionId = activeSessionId,
                attempt = null,
                totalCandidates = null
            )
            if (isEpochOrPolicyInvalidated(snapshot)) {
                return resolveAfterPolicyShift(hostname, norm, activeSessionId)
            }
            when (outcome) {
                is SmartDnsQueryOutcome.Success -> {
                    if (outcome.addresses.isNotEmpty()) {
                        return finalizeSuccess(norm, snapshot, outcome, ipPref, activeSessionId, null, null)
                    }
                }
                is SmartDnsQueryOutcome.NxDomain -> {
                    recordLastMeta(
                        norm, snapshot.epoch, outcome.providerId, outcome.protocol,
                        emptyList(), 0L, wasAuthoritativeNxDomain = true, sessionId = activeSessionId
                    )
                    throw UnknownHostException("Authoritative NXDOMAIN for $norm")
                }
                is SmartDnsQueryOutcome.SecurityFiltered -> {
                    recordLastMeta(
                        norm, snapshot.epoch, outcome.providerId, outcome.protocol,
                        emptyList(), 0L, wasSecurityFiltered = true, sessionId = activeSessionId
                    )
                    throw UnknownHostException("DNS security policy blocked $norm")
                }
                else -> Unit
            }
        }

        // 11. Final Android System DNS fallback ONLY if SYSTEM was NOT already excluded or tried!
        if (SmartDnsProviderId.SYSTEM !in excluded && SmartDnsProviderId.SYSTEM !in triedInThisCall) {
            val finalSys = querySystemTracked(hostname, norm, snapshot, activeSessionId, null, null)
            if (finalSys is SmartDnsQueryOutcome.Success && finalSys.addresses.isNotEmpty()) {
                return finalizeSuccess(norm, snapshot, finalSys, ipPref, activeSessionId, null, null)
            }
        }

        throw UnknownHostException("Unable to resolve host via Smart Connect: $norm")
    }

    /**
     * Executes genuine forced DNS resolution for an active recovery attempt (`SELECT_PROVIDER -> RESOLVE_HOST`).
     *
     * Key guarantees:
     * - Queries ONLY the pinned provider (and advances cleanly if the pinned provider fails DNS
     *   transiently or returns the exact same already-failed IP set — zero duplicate-IP loops!).
     * - NEVER serves stale RAM cache for this host.
     * - NEVER silently reverts to an excluded/failed provider (including SYSTEM).
     * - NEVER downgrades to classic DNS after TLS verification error, NXDOMAIN, or security filter.
     */
    private fun resolvePinnedRecoveryAttempt(
        hostname: String,
        norm: String,
        pinned: PinnedProviderAttempt,
        snapshot: SmartNetworkSnapshot,
        ipPref: IpFamilyPreference
    ): List<InetAddress> {
        val excludedSet = recoveryExcludedProviders.computeIfAbsent(norm) {
            java.util.Collections.synchronizedSet(LinkedHashSet())
        }
        val failedIps = hostFailedIpSets[norm]?.toSet().orEmpty()

        // Ordered queue starting with the exact pinned provider followed by remaining eligible providers
        val remainingPlan = buildCandidatePlan(
            host = norm,
            snapshot = snapshot,
            allowClassicFallback = pinned.allowClassicFallback,
            includeExcluded = false
        )
        val orderedQueue = buildList {
            if (pinned.providerId !in excludedSet) {
                add(pinned.providerId)
            }
            for (candidate in remainingPlan) {
                if (candidate !in this && candidate !in excludedSet) {
                    add(candidate)
                }
            }
        }

        var attemptCounter = pinned.attemptIndex
        val totalCandidates = maxOf(pinned.totalCandidates, orderedQueue.size)
        val deferredDuplicateCandidates = ArrayList<Pair<SmartDnsProviderId, SmartDnsQueryOutcome.Success>>()

        for ((idx, providerId) in orderedQueue.withIndex()) {
            if (isEpochOrPolicyInvalidated(snapshot)) {
                pinnedAttemptByHost.remove(norm)
                return resolveAfterPolicyShift(hostname, norm, pinned.sessionId)
            }
            if (providerId != SmartDnsProviderId.SYSTEM && !hasBudgetForExternalDns()) {
                cancelInFlightQueries()
                pinnedAttemptByHost.remove(norm)
                throw UnknownHostException("Smart Connect recovery budget exhausted for $norm")
            }

            val provider = SmartDnsProviderRegistry.get(providerId)
            if (provider.isClassicOnly && hostHadTlsError[norm] == true) {
                // Strictly forbid insecure classic downgrade after TLS error
                continue
            }

            SmartConnectDiagnostics.onProviderSelected(
                epoch = snapshot.epoch,
                sessionId = pinned.sessionId,
                providerId = providerId,
                attempt = attemptCounter,
                totalCandidates = totalCandidates,
                host = norm,
                reason = if (idx == 0) "pinned_recovery_attempt" else "recovery_dns_advance"
            )

            val outcome = queryProviderBestProtocol(
                provider = provider,
                hostname = hostname,
                norm = norm,
                snapshot = snapshot,
                preferredProtocol = null,
                sessionId = pinned.sessionId,
                attempt = attemptCounter,
                totalCandidates = totalCandidates
            )

            if (isEpochOrPolicyInvalidated(snapshot)) {
                pinnedAttemptByHost.remove(norm)
                return resolveAfterPolicyShift(hostname, norm, pinned.sessionId)
            }

            when (outcome) {
                is SmartDnsQueryOutcome.Success -> {
                    if (outcome.addresses.isEmpty()) {
                        excludedSet.add(providerId)
                        attemptCounter++
                        continue
                    }

                    // Same-IP loop avoidance (Section 6 & Checklist #4):
                    // 1. If this provider returned ONLY already-failed IPs AND more candidates remain,
                    //    defer it locally (do NOT permanently burn middle providers yet!) while we check
                    //    whether a subsequent DNS provider returns a distinct untried IP.
                    // 2. If a later provider DOES return a distinct untried IP, permanently exclude the
                    //    deferred duplicate-IP providers and return the fresh IP immediately.
                    // 3. If ALL remaining providers return the exact same IP (single-IP server during a
                    //    transient blip), do NOT burn all remaining providers in 10ms — allow bounded
                    //    spaced retries (max MAX_SAME_IP_TRANSIENT_RETRIES) so transient hiccups recover!
                    val untriedAddresses = if (failedIps.isNotEmpty()) {
                        outcome.addresses.filter { (it.hostAddress ?: "") !in failedIps }
                    } else {
                        outcome.addresses
                    }
                    val hasMoreCandidates = idx + 1 < orderedQueue.size
                    if (failedIps.isNotEmpty() && untriedAddresses.isEmpty()) {
                        deferredDuplicateCandidates.add(providerId to outcome)
                        if (hasMoreCandidates) {
                            val nextId = orderedQueue[idx + 1]
                            attemptCounter++
                            pinnedAttemptByHost[norm] = pinned.copy(
                                providerId = nextId,
                                attemptIndex = attemptCounter,
                                totalCandidates = totalCandidates
                            )
                            SmartConnectDiagnostics.onProviderRotated(
                                epoch = snapshot.epoch,
                                sessionId = pinned.sessionId,
                                fromProvider = providerId,
                                toProvider = nextId,
                                attempt = attemptCounter,
                                totalCandidates = totalCandidates,
                                host = norm,
                                reason = "DUPLICATE_FAILED_IP_SET"
                            )
                            continue
                        }
                        // Reached the end of orderedQueue and every candidate returned only the same IP:
                        // allow bounded transient retry (max 2 spaced attempts) without excluding middle providers.
                        val transientCount = sameIpTransientRetriesByHost
                            .computeIfAbsent(norm) { AtomicInteger(0) }
                            .incrementAndGet()
                        if (transientCount > MAX_SAME_IP_TRANSIENT_RETRIES) {
                            for ((dupId, _) in deferredDuplicateCandidates) {
                                excludedSet.add(dupId)
                            }
                            pinnedAttemptByHost.remove(norm)
                            throw UnknownHostException("Repeated identical unreachable IP set exhausted for $norm")
                        }
                        // Return the FIRST deferred provider so only 1 provider is consumed per spaced retry!
                        val (retryProviderId, retryOutcome) = deferredDuplicateCandidates.first()
                        pinnedAttemptByHost[norm] = pinned.copy(
                            providerId = retryProviderId,
                            attemptIndex = pinned.attemptIndex,
                            totalCandidates = totalCandidates
                        )
                        return finalizeSuccess(
                            norm = norm,
                            snapshot = snapshot,
                            outcome = retryOutcome,
                            ipPref = ipPref,
                            sessionId = pinned.sessionId,
                            attempt = pinned.attemptIndex,
                            totalCandidates = totalCandidates
                        )
                    }

                    // Found a provider with a genuinely untried IP! Exclude any earlier duplicate-IP providers.
                    for ((dupId, _) in deferredDuplicateCandidates) {
                        excludedSet.add(dupId)
                    }

                    // Prefer untried IPs first, preserving hostname for TLS SNI!
                    val prioritizedAddresses = if (untriedAddresses.isNotEmpty() && untriedAddresses.size < outcome.addresses.size) {
                        val rest = outcome.addresses.filter { it !in untriedAddresses }
                        untriedAddresses + rest
                    } else {
                        outcome.addresses
                    }

                    val adjustedOutcome = outcome.copy(addresses = prioritizedAddresses)
                    // Update pin to reflect the actual winning provider for this attempt
                    pinnedAttemptByHost[norm] = pinned.copy(
                        providerId = providerId,
                        attemptIndex = attemptCounter,
                        totalCandidates = totalCandidates
                    )
                    return finalizeSuccess(
                        norm = norm,
                        snapshot = snapshot,
                        outcome = adjustedOutcome,
                        ipPref = ipPref,
                        sessionId = pinned.sessionId,
                        attempt = attemptCounter,
                        totalCandidates = totalCandidates
                    )
                }
                is SmartDnsQueryOutcome.NxDomain -> {
                    pinnedAttemptByHost.remove(norm)
                    recordLastMeta(
                        norm, snapshot.epoch, outcome.providerId, outcome.protocol,
                        emptyList(), 0L, wasAuthoritativeNxDomain = true, sessionId = pinned.sessionId
                    )
                    throw UnknownHostException("Authoritative NXDOMAIN for $norm")
                }
                is SmartDnsQueryOutcome.SecurityFiltered -> {
                    pinnedAttemptByHost.remove(norm)
                    recordLastMeta(
                        norm, snapshot.epoch, outcome.providerId, outcome.protocol,
                        emptyList(), 0L, wasSecurityFiltered = true, sessionId = pinned.sessionId
                    )
                    throw UnknownHostException("DNS security policy blocked $norm")
                }
                is SmartDnsQueryOutcome.TlsVerificationError -> {
                    hostHadTlsError[norm] = true
                    excludedSet.add(providerId)
                    recordLastMeta(
                        norm, snapshot.epoch, outcome.providerId, outcome.protocol,
                        emptyList(), 0L, hadTlsVerificationError = true, sessionId = pinned.sessionId
                    )
                    pinnedAttemptByHost.remove(norm)
                    throw UnknownHostException("Encrypted DNS TLS verification failed for $norm")
                }
                else -> {
                    excludedSet.add(providerId)
                    if (idx + 1 < orderedQueue.size) {
                        val nextId = orderedQueue[idx + 1]
                        attemptCounter++
                        pinnedAttemptByHost[norm] = pinned.copy(
                            providerId = nextId,
                            attemptIndex = attemptCounter,
                            totalCandidates = totalCandidates
                        )
                        SmartConnectDiagnostics.onProviderRotated(
                            epoch = snapshot.epoch,
                            sessionId = pinned.sessionId,
                            fromProvider = providerId,
                            toProvider = nextId,
                            attempt = attemptCounter,
                            totalCandidates = totalCandidates,
                            host = norm,
                            reason = "DNS_QUERY_FAILED"
                        )
                    }
                }
            }
        }

        // If later providers failed DNS but an earlier candidate returned a valid (same) IP, allow
        // bounded transient retry instead of prematurely failing.
        if (deferredDuplicateCandidates.isNotEmpty()) {
            val transientCount = sameIpTransientRetriesByHost
                .computeIfAbsent(norm) { AtomicInteger(0) }
                .incrementAndGet()
            if (transientCount <= MAX_SAME_IP_TRANSIENT_RETRIES) {
                val (retryProviderId, retryOutcome) = deferredDuplicateCandidates.first()
                pinnedAttemptByHost[norm] = pinned.copy(
                    providerId = retryProviderId,
                    attemptIndex = pinned.attemptIndex,
                    totalCandidates = totalCandidates
                )
                return finalizeSuccess(
                    norm = norm,
                    snapshot = snapshot,
                    outcome = retryOutcome,
                    ipPref = ipPref,
                    sessionId = pinned.sessionId,
                    attempt = pinned.attemptIndex,
                    totalCandidates = totalCandidates
                )
            }
        }

        pinnedAttemptByHost.remove(norm)
        throw UnknownHostException("All eligible Smart Connect DNS providers exhausted for $norm")
    }

    private fun abortPolicyOrNxDomain(
        norm: String,
        epoch: Long,
        outcome: SmartDnsQueryOutcome,
        sessionId: Long? = null
    ): Nothing {
        when (outcome) {
            is SmartDnsQueryOutcome.NxDomain -> {
                recordLastMeta(norm, epoch, outcome.providerId, outcome.protocol, emptyList(), 0L, wasAuthoritativeNxDomain = true, sessionId = sessionId)
                throw UnknownHostException("Authoritative NXDOMAIN for $norm")
            }
            is SmartDnsQueryOutcome.SecurityFiltered -> {
                recordLastMeta(norm, epoch, outcome.providerId, outcome.protocol, emptyList(), 0L, wasSecurityFiltered = true, sessionId = sessionId)
                throw UnknownHostException("DNS security policy blocked $norm")
            }
            else -> throw UnknownHostException("DNS lookup blocked for $norm")
        }
    }

    private fun resolveStrictlyViaSystemDns(
        hostname: String,
        norm: String,
        snapshot: SmartNetworkSnapshot,
        cacheRecord: Boolean,
        sessionId: Long? = null
    ): List<InetAddress> {
        val outcome = querySystemTracked(hostname, norm, snapshot, sessionId, null, null)
        if (outcome is SmartDnsQueryOutcome.Success && outcome.addresses.isNotEmpty()) {
            val ordered = orderAddresses(outcome.addresses, resolveIpPreference(norm, snapshot), snapshot)
            if (cacheRecord) {
                cache.putRecord(snapshot.epoch, norm, ordered, outcome.providerId, outcome.protocol, outcome.ttlSeconds)
            }
            recordLastMeta(norm, snapshot.epoch, outcome.providerId, outcome.protocol, ordered, outcome.ttlSeconds, sessionId = sessionId)
            SmartConnectDiagnostics.onDnsSuccess(
                host = norm,
                providerId = outcome.providerId,
                protocol = outcome.protocol,
                latencyMs = outcome.latencyMs,
                ttlSeconds = outcome.ttlSeconds,
                addressCount = ordered.size,
                fromCache = false,
                epoch = snapshot.epoch,
                sessionId = sessionId
            )
            return ordered
        }
        throw UnknownHostException("System DNS could not resolve $norm")
    }

    private fun isEpochOrPolicyInvalidated(initialSnapshot: SmartNetworkSnapshot): Boolean {
        val live = networkSnapshotProvider()
        return live.epoch != initialSnapshot.epoch || live.shouldPreferSystemDns
    }

    private fun resolveAfterPolicyShift(hostname: String, norm: String, sessionId: Long? = null): List<InetAddress> {
        val live = networkSnapshotProvider()
        if (live.shouldPreferSystemDns || isLocalOrPrivateHostname(norm)) {
            return resolveStrictlyViaSystemDns(hostname, norm, live, cacheRecord = false, sessionId = sessionId)
        }
        throw UnknownHostException("Network epoch changed during DNS lookup for $norm")
    }

    private fun hasBudgetForExternalDns(): Boolean {
        return remainingBudgetMsProvider() >= MIN_REMAINING_BUDGET_FOR_EXTERNAL_DNS_MS
    }

    private fun finalizeSuccess(
        norm: String,
        snapshot: SmartNetworkSnapshot,
        outcome: SmartDnsQueryOutcome.Success,
        ipPref: IpFamilyPreference,
        sessionId: Long?,
        attempt: Int?,
        totalCandidates: Int?
    ): List<InetAddress> {
        val ordered = orderAddresses(outcome.addresses, ipPref, snapshot)
        if (outcome.providerId != SmartDnsProviderId.SYSTEM) {
            cache.putRecord(snapshot.epoch, norm, ordered, outcome.providerId, outcome.protocol, outcome.ttlSeconds)
        }
        recordLastMeta(norm, snapshot.epoch, outcome.providerId, outcome.protocol, ordered, outcome.ttlSeconds, sessionId = sessionId)
        SmartConnectDiagnostics.onDnsSuccess(
            host = norm,
            providerId = outcome.providerId,
            protocol = outcome.protocol,
            latencyMs = outcome.latencyMs,
            ttlSeconds = outcome.ttlSeconds,
            addressCount = ordered.size,
            fromCache = false,
            epoch = snapshot.epoch,
            sessionId = sessionId,
            attempt = attempt,
            totalCandidates = totalCandidates
        )
        return ordered
    }

    private fun querySystemTracked(
        hostname: String,
        norm: String,
        snapshot: SmartNetworkSnapshot,
        sessionId: Long?,
        attempt: Int?,
        totalCandidates: Int?
    ): SmartDnsQueryOutcome {
        SmartConnectDiagnostics.onDnsQueryStarted(
            epoch = snapshot.epoch,
            sessionId = sessionId,
            providerId = SmartDnsProviderId.SYSTEM,
            protocol = SmartDnsProtocol.SYSTEM,
            attempt = attempt,
            totalCandidates = totalCandidates,
            host = norm
        )
        val outcome = transport.querySystem(hostname)
        when (outcome) {
            is SmartDnsQueryOutcome.Success ->
                healthMonitor.recordDnsSuccess(snapshot.epoch, SmartDnsProviderId.SYSTEM, outcome.latencyMs)
            is SmartDnsQueryOutcome.Timeout ->
                healthMonitor.recordDnsTransientFailure(snapshot.epoch, SmartDnsProviderId.SYSTEM, wasTimeout = true)
            is SmartDnsQueryOutcome.NetworkError,
            is SmartDnsQueryOutcome.ServFail ->
                healthMonitor.recordDnsTransientFailure(snapshot.epoch, SmartDnsProviderId.SYSTEM)
            else -> Unit
        }
        return outcome
    }

    private fun queryProviderBestProtocol(
        provider: SmartDnsProvider,
        hostname: String,
        norm: String,
        snapshot: SmartNetworkSnapshot,
        preferredProtocol: SmartDnsProtocol?,
        sessionId: Long?,
        attempt: Int?,
        totalCandidates: Int?
    ): SmartDnsQueryOutcome {
        return when {
            provider.id == SmartDnsProviderId.SYSTEM ->
                querySystemTracked(hostname, norm, snapshot, sessionId, attempt, totalCandidates)
            provider.supportsEncrypted -> {
                if (preferredProtocol == SmartDnsProtocol.DOT) {
                    val dot = runBoundedExternalQuery(provider.id, SmartDnsProtocol.DOT, snapshot, sessionId, attempt, totalCandidates, norm) {
                        queryAddressRecords(provider, SmartDnsProtocol.DOT, hostname, snapshot)
                    }
                    if (dot is SmartDnsQueryOutcome.Success ||
                        dot is SmartDnsQueryOutcome.NxDomain ||
                        dot is SmartDnsQueryOutcome.SecurityFiltered ||
                        dot is SmartDnsQueryOutcome.TlsVerificationError
                    ) {
                        dot
                    } else {
                        runBoundedExternalQuery(provider.id, SmartDnsProtocol.DOH, snapshot, sessionId, attempt, totalCandidates, norm) {
                            queryAddressRecords(provider, SmartDnsProtocol.DOH, hostname, snapshot)
                        }
                    }
                } else {
                    queryEncryptedProvider(provider, hostname, norm, snapshot, sessionId, attempt, totalCandidates)
                }
            }
            else -> queryClassicProvider(provider, hostname, norm, snapshot, sessionId, attempt, totalCandidates)
        }
    }

    private fun queryEncryptedProvider(
        provider: SmartDnsProvider,
        hostname: String,
        norm: String,
        snapshot: SmartNetworkSnapshot,
        sessionId: Long?,
        attempt: Int?,
        totalCandidates: Int?
    ): SmartDnsQueryOutcome {
        // Prefer DoH first, then DoT on the SAME encrypted provider (counted as ONE provider!)
        val doh = runBoundedExternalQuery(provider.id, SmartDnsProtocol.DOH, snapshot, sessionId, attempt, totalCandidates, norm) {
            queryAddressRecords(provider, SmartDnsProtocol.DOH, hostname, snapshot)
        }
        when (doh) {
            is SmartDnsQueryOutcome.Success,
            is SmartDnsQueryOutcome.NxDomain,
            is SmartDnsQueryOutcome.SecurityFiltered,
            is SmartDnsQueryOutcome.TlsVerificationError -> return doh
            else -> Unit
        }

        if (provider.dotHost != null && provider.dotPort != null && hasBudgetForExternalDns()) {
            return runBoundedExternalQuery(provider.id, SmartDnsProtocol.DOT, snapshot, sessionId, attempt, totalCandidates, norm) {
                queryAddressRecords(provider, SmartDnsProtocol.DOT, hostname, snapshot)
            }
        }
        return doh
    }

    private fun queryClassicProvider(
        provider: SmartDnsProvider,
        hostname: String,
        norm: String,
        snapshot: SmartNetworkSnapshot,
        sessionId: Long?,
        attempt: Int?,
        totalCandidates: Int?
    ): SmartDnsQueryOutcome {
        return runBoundedExternalQuery(provider.id, SmartDnsProtocol.UDP_53, snapshot, sessionId, attempt, totalCandidates, norm) {
            queryAddressRecords(provider, SmartDnsProtocol.UDP_53, hostname, snapshot)
        }
    }

    private fun queryAddressRecords(
        provider: SmartDnsProvider,
        protocol: SmartDnsProtocol,
        hostname: String,
        snapshot: SmartNetworkSnapshot
    ): SmartDnsQueryOutcome {
        val qtypes = when {
            snapshot.isIpv6OnlyOrNat64 -> listOf(SmartDnsWireCodec.TYPE_AAAA, SmartDnsWireCodec.TYPE_A)
            snapshot.hasIpv4 && !snapshot.hasIpv6 -> listOf(SmartDnsWireCodec.TYPE_A)
            else -> listOf(SmartDnsWireCodec.TYPE_A, SmartDnsWireCodec.TYPE_AAAA)
        }

        val combinedAddresses = ArrayList<InetAddress>(4)
        var minTtl = Long.MAX_VALUE
        var maxLatency = 1L
        var winningProtocol = protocol
        var lastError: SmartDnsQueryOutcome? = null

        for ((index, qtype) in qtypes.withIndex()) {
            val outcome = when (protocol) {
                SmartDnsProtocol.DOH -> transport.queryDoH(provider, hostname, qtype, snapshot)
                SmartDnsProtocol.DOT -> transport.queryDoT(provider, hostname, qtype, snapshot)
                SmartDnsProtocol.UDP_53, SmartDnsProtocol.TCP_53 ->
                    transport.queryClassicUdpWithTcpFallback(provider, hostname, qtype)
                SmartDnsProtocol.SYSTEM -> transport.querySystem(hostname)
            }

            when (outcome) {
                is SmartDnsQueryOutcome.Success -> {
                    combinedAddresses.addAll(outcome.addresses)
                    minTtl = minOf(minTtl, outcome.ttlSeconds)
                    maxLatency = maxOf(maxLatency, outcome.latencyMs)
                    winningProtocol = outcome.protocol
                }
                is SmartDnsQueryOutcome.NxDomain -> {
                    if (index == 0 && combinedAddresses.isEmpty()) return outcome
                }
                is SmartDnsQueryOutcome.SecurityFiltered -> {
                    return outcome
                }
                is SmartDnsQueryOutcome.TlsVerificationError -> {
                    return outcome
                }
                is SmartDnsQueryOutcome.NoData -> {
                    lastError = outcome
                }
                is SmartDnsQueryOutcome.ServFail,
                is SmartDnsQueryOutcome.Timeout,
                is SmartDnsQueryOutcome.NetworkError -> {
                    lastError = outcome
                    if (index == 0) return outcome
                }
            }
        }

        return if (combinedAddresses.isNotEmpty()) {
            SmartDnsQueryOutcome.Success(
                addresses = combinedAddresses.distinctBy { it.hostAddress },
                ttlSeconds = if (minTtl == Long.MAX_VALUE) 0L else minTtl,
                providerId = provider.id,
                protocol = winningProtocol,
                latencyMs = maxLatency
            )
        } else {
            lastError ?: SmartDnsQueryOutcome.NoData(provider.id, protocol, maxLatency)
        }
    }

    private fun runBoundedExternalQuery(
        providerId: SmartDnsProviderId,
        protocol: SmartDnsProtocol,
        snapshot: SmartNetworkSnapshot,
        sessionId: Long?,
        attempt: Int?,
        totalCandidates: Int?,
        norm: String,
        block: () -> SmartDnsQueryOutcome
    ): SmartDnsQueryOutcome {
        if (!hasBudgetForExternalDns()) {
            return SmartDnsQueryOutcome.Timeout(providerId, protocol, 0L, "Recovery budget exhausted")
        }
        val effectiveWaitMs = minOf(SINGLE_QUERY_WAIT_MS, remainingBudgetMsProvider().coerceAtLeast(100L))
        val acquired = runCatching {
            externalSlots.tryAcquire(effectiveWaitMs, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)
        if (!acquired) {
            return SmartDnsQueryOutcome.Timeout(providerId, protocol, effectiveWaitMs, "DNS concurrency slot busy")
        }

        SmartConnectDiagnostics.onDnsQueryStarted(
            epoch = snapshot.epoch,
            sessionId = sessionId,
            providerId = providerId,
            protocol = protocol,
            attempt = attempt,
            totalCandidates = totalCandidates,
            host = norm
        )

        var future: Future<SmartDnsQueryOutcome>? = null
        return try {
            val submitted = queryExecutor.submit(Callable { block() })
            future = submitted
            inFlightExternalFutures.add(submitted)
            val outcome = submitted.get(effectiveWaitMs, TimeUnit.MILLISECONDS)
            if (networkSnapshotProvider().epoch == snapshot.epoch) {
                when (outcome) {
                    is SmartDnsQueryOutcome.Success ->
                        healthMonitor.recordDnsSuccess(snapshot.epoch, providerId, outcome.latencyMs)
                    is SmartDnsQueryOutcome.Timeout ->
                        healthMonitor.recordDnsTransientFailure(snapshot.epoch, providerId, wasTimeout = true)
                    is SmartDnsQueryOutcome.ServFail,
                    is SmartDnsQueryOutcome.NetworkError ->
                        healthMonitor.recordDnsTransientFailure(snapshot.epoch, providerId, wasTimeout = false)
                    else -> Unit
                }
            }
            outcome
        } catch (_: Exception) {
            future?.cancel(true)
            if (networkSnapshotProvider().epoch == snapshot.epoch) {
                healthMonitor.recordDnsTransientFailure(snapshot.epoch, providerId, wasTimeout = true)
            }
            SmartDnsQueryOutcome.Timeout(providerId, protocol, effectiveWaitMs)
        } finally {
            future?.let { inFlightExternalFutures.remove(it) }
            externalSlots.release()
        }
    }

    internal fun orderAddresses(
        addresses: List<InetAddress>,
        preference: IpFamilyPreference,
        snapshot: SmartNetworkSnapshot
    ): List<InetAddress> {
        if (addresses.size <= 1) return addresses
        val v4 = addresses.filterIsInstance<Inet4Address>()
        val v6 = addresses.filterIsInstance<Inet6Address>()
        return when {
            snapshot.isIpv6OnlyOrNat64 -> v6 + v4
            snapshot.hasIpv4 && !snapshot.hasIpv6 -> v4.ifEmpty { addresses }
            preference == IpFamilyPreference.PREFER_IPV4 -> v4 + v6
            preference == IpFamilyPreference.PREFER_IPV6 -> v6 + v4
            else -> addresses
        }
    }

    private fun resolveIpPreference(norm: String, snapshot: SmartNetworkSnapshot): IpFamilyPreference {
        if (snapshot.isIpv6OnlyOrNat64) return IpFamilyPreference.DUAL_STACK
        val explicit = hostIpPreference[norm]
        if (explicit != null) return explicit
        val profilePref = cache.getVerifiedProfile(snapshot.epoch, norm)?.ipFamilyPreference
        return profilePref ?: IpFamilyPreference.DUAL_STACK
    }

    private fun recordLastMeta(
        norm: String,
        epoch: Long,
        providerId: SmartDnsProviderId,
        protocol: SmartDnsProtocol,
        addresses: List<InetAddress>,
        ttlSeconds: Long,
        wasAuthoritativeNxDomain: Boolean = false,
        wasSecurityFiltered: Boolean = false,
        hadTlsVerificationError: Boolean = false,
        sessionId: Long? = null
    ) {
        if (networkSnapshotProvider().epoch != epoch) return
        lastHostResolution[norm] = LastResolutionMeta(
            epoch = epoch,
            normalizedHost = norm,
            providerId = providerId,
            protocol = protocol,
            addresses = addresses,
            ttlSeconds = ttlSeconds,
            wasAuthoritativeNxDomain = wasAuthoritativeNxDomain,
            wasSecurityFiltered = wasSecurityFiltered,
            hadTlsVerificationError = hadTlsVerificationError,
            resolvedAtMs = clockMs(),
            sessionId = sessionId
        )
    }

    internal fun isLocalOrPrivateHostname(hostname: String): Boolean {
        val h = normalizeHost(hostname)
        if (h.isEmpty()) return true
        if (h == "localhost" || h.endsWith(".localhost")) return true
        if (!h.contains('.')) return true
        if (LOCAL_SUFFIXES.any { h.endsWith(it) }) return true
        return false
    }

    internal fun normalizeHost(hostname: String): String {
        return hostname.trim().trimEnd('.').lowercase(Locale.US)
    }

    private fun isRouteOrUnreachableError(t: Throwable?): Boolean {
        var cur = t
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is java.net.NoRouteToHostException) return true
            val msg = cur.message?.lowercase().orEmpty()
            if (msg.contains("enetunreach") || msg.contains("ehostunreach") || msg.contains("network is unreachable")) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }
}

/**
 * Process-wide singleton bridging Soyken Smart Connect 2.0 into [MediaNetworkClient].
 * Strictly media-scoped: NEVER wired into Firebase, Google Play Billing, RTDN, or Watch Party APIs.
 */
object SmartDnsResolver : Dns {
    val recoveryController = SmartConnectRecoveryController()
    private val defaultTransport = DefaultSmartDnsTransport()
    val engine = SmartDnsResolverEngine(
        transport = defaultTransport,
        remainingBudgetMsProvider = { recoveryController.remainingBudgetMs() }
    )
    val benchmarker = SmartDnsSpeedBenchmarker(
        transport = defaultTransport,
        healthMonitor = engine.healthMonitor,
        networkSnapshotProvider = { SmartNetworkMonitor.currentSnapshot },
        isForegroundLookupActive = { engine.isForegroundLookupActive() },
        isClassicPolicyAllowed = { engine.isClassicPolicyAllowedForEpoch() },
        onBenchmarkCompleted = { MediaNetworkClient.evictIdleConnections() }
    )

    override fun lookup(hostname: String): List<InetAddress> = engine.lookup(hostname)

    fun onNetworkEpochChanged(snapshot: SmartNetworkSnapshot) {
        benchmarker.cancelActiveBenchmark()
        engine.onNetworkEpochChanged(snapshot)
        if (snapshot.isConnected && !snapshot.shouldPreferSystemDns) {
            benchmarker.triggerBackgroundBenchmark(snapshot)
        }
    }

    fun triggerBackgroundBenchmark(snapshot: SmartNetworkSnapshot = SmartNetworkMonitor.currentSnapshot) {
        benchmarker.triggerBackgroundBenchmark(snapshot)
    }
}
