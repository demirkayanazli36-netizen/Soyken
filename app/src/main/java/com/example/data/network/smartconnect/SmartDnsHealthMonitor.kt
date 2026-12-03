package com.example.data.network.smartconnect

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks per-provider, per-network-epoch DNS performance AND real media connection health
 * SEPARATELY so Soyken Smart Connect 2.0 can rank providers dynamically without any fixed
 * static order and without letting raw DNS speed override proven media reachability.
 *
 * Key invariants:
 * - DNS speed/success/timeout metrics are tracked independently from real media TCP/TLS/HTTP
 *   reachability metrics.
 * - Real media reachability ALWAYS carries higher weight than raw DNS query latency.
 * - Background benchmarks/pre-warms NEVER apply failure cooldowns to any provider.
 * - Per-provider foreground cooldowns never disable other providers and reset cleanly on epoch change.
 */
class SmartDnsHealthMonitor(
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        const val COOLDOWN_FIRST_MS = 15_000L
        const val COOLDOWN_SECOND_MS = 60_000L
        const val COOLDOWN_MAX_MS = 300_000L
        const val BENCHMARK_FRESHNESS_MS = 10L * 60L * 1000L
        private const val EWMA_ALPHA = 0.35
    }

    data class ProviderHealth(
        val providerId: SmartDnsProviderId,
        val ewmaLatencyMs: Double = 120.0,
        val dnsSuccesses: Int = 0,
        val dnsFailures: Int = 0,
        val dnsTimeouts: Int = 0,
        val benchmarkLatencyMs: Double = 0.0,
        val benchmarkReachable: Boolean = false,
        val benchmarkMeasuredAtMs: Long = 0L,
        val benchmarkEpoch: Long = 0L,
        val consecutiveFailures: Int = 0,
        val cooldownUntilMs: Long = 0L,
        val realTcpSuccesses: Int = 0,
        val realTcpFailures: Int = 0,
        val realTlsSuccesses: Int = 0,
        val realTlsFailures: Int = 0,
        val lastUpdatedMs: Long = 0L
    ) {
        val dnsQueriesTotal: Int
            get() = dnsSuccesses + dnsFailures

        val dnsSuccessRate: Double
            get() {
                val total = dnsQueriesTotal
                if (total <= 0) return if (benchmarkReachable) 1.0 else 0.70
                return dnsSuccesses.toDouble() / total.toDouble()
            }

        val dnsTimeoutRate: Double
            get() {
                val total = dnsQueriesTotal
                if (total <= 0) return 0.0
                return dnsTimeouts.toDouble() / total.toDouble()
            }

        val mediaAttemptsTotal: Int
            get() = realTcpSuccesses + realTcpFailures

        val mediaSuccessRate: Double
            get() {
                val total = mediaAttemptsTotal
                if (total <= 0) return 0.75
                return realTcpSuccesses.toDouble() / total.toDouble()
            }

        fun hasFreshBenchmark(epoch: Long, nowMs: Long): Boolean {
            return benchmarkEpoch == epoch &&
                benchmarkMeasuredAtMs > 0L &&
                (nowMs - benchmarkMeasuredAtMs) <= BENCHMARK_FRESHNESS_MS
        }

        fun effectiveLatencyMs(epoch: Long, nowMs: Long): Double {
            return when {
                dnsSuccesses > 0 && hasFreshBenchmark(epoch, nowMs) && benchmarkLatencyMs > 0.0 ->
                    (ewmaLatencyMs * 0.65) + (benchmarkLatencyMs * 0.35)
                dnsSuccesses > 0 -> ewmaLatencyMs
                hasFreshBenchmark(epoch, nowMs) && benchmarkLatencyMs > 0.0 -> benchmarkLatencyMs
                else -> 150.0
            }
        }
    }

    private val activeEpoch = AtomicLong(1L)
    private val lastBenchmarkEpoch = AtomicLong(0L)
    private val lastBenchmarkCompletedMs = AtomicLong(0L)
    private val metrics = ConcurrentHashMap<SmartDnsProviderId, ProviderHealth>()

    fun onNetworkEpochChanged(newEpoch: Long) {
        activeEpoch.set(newEpoch)
        lastBenchmarkEpoch.set(0L)
        lastBenchmarkCompletedMs.set(0L)
        metrics.clear()
    }

    fun clearForTesting() {
        lastBenchmarkEpoch.set(0L)
        lastBenchmarkCompletedMs.set(0L)
        metrics.clear()
    }

    fun getHealth(providerId: SmartDnsProviderId): ProviderHealth {
        return metrics[providerId] ?: ProviderHealth(providerId = providerId)
    }

    fun hasReadyBenchmark(epoch: Long, nowMs: Long = clockMs()): Boolean {
        if (epoch != activeEpoch.get()) return false
        val completedAt = lastBenchmarkCompletedMs.get()
        if (lastBenchmarkEpoch.get() != epoch || completedAt <= 0L) return false
        return (nowMs - completedAt) <= BENCHMARK_FRESHNESS_MS
    }

    fun markBenchmarkCompleted(epoch: Long, nowMs: Long = clockMs()) {
        if (epoch != activeEpoch.get()) return
        lastBenchmarkEpoch.set(epoch)
        lastBenchmarkCompletedMs.set(nowMs)
    }

    fun benchmarkCompletedAtMs(epoch: Long): Long {
        if (epoch != activeEpoch.get()) return 0L
        if (lastBenchmarkEpoch.get() != epoch) return 0L
        return lastBenchmarkCompletedMs.get()
    }

    /**
     * Records a background DNS speed benchmark sample for [providerId].
     * Strictly NEVER applies a failure cooldown (preserves Section 3 & foreground isolation).
     */
    fun recordBenchmarkResult(
        epoch: Long,
        providerId: SmartDnsProviderId,
        reachable: Boolean,
        latencyMs: Long,
        timedOut: Boolean = false
    ) {
        if (epoch != activeEpoch.get()) return
        val now = clockMs()
        val safeLatency = latencyMs.coerceIn(1L, 5_000L).toDouble()
        metrics.compute(providerId) { _, prev ->
            val current = prev ?: ProviderHealth(providerId = providerId)
            val updatedEwma = if (reachable) {
                if (current.dnsSuccesses == 0 && current.benchmarkMeasuredAtMs == 0L) {
                    safeLatency
                } else {
                    (EWMA_ALPHA * safeLatency) + ((1.0 - EWMA_ALPHA) * current.ewmaLatencyMs)
                }
            } else {
                current.ewmaLatencyMs
            }
            current.copy(
                ewmaLatencyMs = updatedEwma,
                dnsSuccesses = if (reachable) current.dnsSuccesses + 1 else current.dnsSuccesses,
                dnsFailures = if (!reachable) current.dnsFailures + 1 else current.dnsFailures,
                dnsTimeouts = if (!reachable && timedOut) current.dnsTimeouts + 1 else current.dnsTimeouts,
                benchmarkLatencyMs = if (reachable) safeLatency else current.benchmarkLatencyMs,
                benchmarkReachable = reachable,
                benchmarkMeasuredAtMs = now,
                benchmarkEpoch = epoch,
                lastUpdatedMs = now
            )
        }
    }

    fun isInCooldown(providerId: SmartDnsProviderId, nowMs: Long = clockMs()): Boolean {
        val h = metrics[providerId] ?: return false
        return h.cooldownUntilMs > nowMs
    }

    fun recordDnsSuccess(epoch: Long, providerId: SmartDnsProviderId, latencyMs: Long) {
        if (epoch != activeEpoch.get()) return
        val now = clockMs()
        val safeLatency = latencyMs.coerceIn(1L, 5_000L).toDouble()
        metrics.compute(providerId) { _, prev ->
            val current = prev ?: ProviderHealth(providerId = providerId)
            val updatedEwma = if (current.dnsSuccesses == 0) {
                safeLatency
            } else {
                (EWMA_ALPHA * safeLatency) + ((1.0 - EWMA_ALPHA) * current.ewmaLatencyMs)
            }
            current.copy(
                ewmaLatencyMs = updatedEwma,
                dnsSuccesses = current.dnsSuccesses + 1,
                consecutiveFailures = 0,
                cooldownUntilMs = 0L,
                lastUpdatedMs = now
            )
        }
    }

    /**
     * Records a transient foreground DNS failure (timeout, SERVFAIL, network error) and applies
     * bounded per-provider cooldown (15s -> 60s -> 300s).
     * Background pre-warms/benchmarks MUST pass `isBackgroundPrewarm = true` so they NEVER cool down a provider.
     */
    fun recordDnsTransientFailure(
        epoch: Long,
        providerId: SmartDnsProviderId,
        isBackgroundPrewarm: Boolean = false,
        wasTimeout: Boolean = false
    ) {
        if (epoch != activeEpoch.get()) return
        val now = clockMs()
        metrics.compute(providerId) { _, prev ->
            val current = prev ?: ProviderHealth(providerId = providerId)
            if (isBackgroundPrewarm) {
                return@compute current.copy(
                    dnsFailures = current.dnsFailures + 1,
                    dnsTimeouts = if (wasTimeout) current.dnsTimeouts + 1 else current.dnsTimeouts,
                    lastUpdatedMs = now
                )
            }
            val nextConsecutive = current.consecutiveFailures + 1
            val cooldownMs = when (nextConsecutive) {
                1 -> COOLDOWN_FIRST_MS
                2 -> COOLDOWN_SECOND_MS
                else -> COOLDOWN_MAX_MS
            }
            current.copy(
                dnsFailures = current.dnsFailures + 1,
                dnsTimeouts = if (wasTimeout) current.dnsTimeouts + 1 else current.dnsTimeouts,
                consecutiveFailures = nextConsecutive,
                cooldownUntilMs = now + cooldownMs,
                lastUpdatedMs = now
            )
        }
    }

    /**
     * Records real media-connection reachability (TCP connect + TLS handshake + verified media)
     * SEPARATELY from DNS query latency.
     */
    fun recordRealMediaConnection(
        epoch: Long,
        providerId: SmartDnsProviderId,
        tcpSucceeded: Boolean,
        tlsAttempted: Boolean,
        tlsSucceeded: Boolean
    ) {
        if (epoch != activeEpoch.get()) return
        val now = clockMs()
        metrics.compute(providerId) { _, prev ->
            val current = prev ?: ProviderHealth(providerId = providerId)
            current.copy(
                realTcpSuccesses = current.realTcpSuccesses + if (tcpSucceeded) 1 else 0,
                realTcpFailures = current.realTcpFailures + if (tcpSucceeded) 0 else 1,
                realTlsSuccesses = current.realTlsSuccesses + if (tlsAttempted && tlsSucceeded) 1 else 0,
                realTlsFailures = current.realTlsFailures + if (tlsAttempted && !tlsSucceeded) 1 else 0,
                consecutiveFailures = if (tcpSucceeded) 0 else current.consecutiveFailures,
                cooldownUntilMs = if (tcpSucceeded) 0L else current.cooldownUntilMs,
                lastUpdatedMs = now
            )
        }
    }

    /**
     * Computes a composite preference score (higher is better) combining:
     * 1. Real media connection success rate (highest priority)
     * 2. Encrypted protocol preference & reachability status
     * 3. DNS query success rate & timeout rate penalty
     * 4. Real measured DNS latency (benchmark + foreground EWMA)
     */
    fun computeScore(
        provider: SmartDnsProvider,
        snapshot: SmartNetworkSnapshot,
        nowMs: Long = clockMs()
    ): Double {
        val h = getHealth(provider.id)
        val inCooldown = h.cooldownUntilMs > nowMs
        val hasBenchmark = h.hasFreshBenchmark(snapshot.epoch, nowMs)

        // 1. Real media reachability score (highest priority: -120..+120)
        val mediaTotal = h.mediaAttemptsTotal
        val mediaScore = if (mediaTotal > 0) {
            (h.mediaSuccessRate - 0.5) * 240.0
        } else {
            0.0
        }

        // 2. TLS reliability bonus/penalty
        val tlsTotal = h.realTlsSuccesses + h.realTlsFailures
        val tlsScore = if (tlsTotal > 0) {
            val tlsRate = h.realTlsSuccesses.toDouble() / tlsTotal.toDouble()
            (tlsRate - 0.5) * 60.0
        } else {
            0.0
        }

        // 3. DNS success rate & timeout rate penalty
        val dnsTotal = h.dnsQueriesTotal
        val dnsReliabilityScore = if (dnsTotal > 0) {
            (h.dnsSuccessRate * 75.0) - (h.dnsTimeoutRate * 95.0)
        } else {
            35.0
        }

        // 4. Benchmark reachability boost / unreachability penalty
        val benchmarkReachabilityScore = when {
            hasBenchmark && h.benchmarkReachable -> 45.0
            hasBenchmark && !h.benchmarkReachable -> -110.0
            else -> 0.0
        }

        // 5. Real DNS latency score (faster = much higher score when healthy)
        val latencyMs = h.effectiveLatencyMs(snapshot.epoch, nowMs)
        val latencyPenalty = (latencyMs / 8.0).coerceAtMost(90.0)

        // 6. Encrypted DoH/DoT priority over classic UDP/53
        val encryptionBonus = if (provider.supportsEncrypted) 35.0 else 0.0

        // 7. IPv6-only/NAT64 support bonus for providers with IPv6 bootstrap
        val ipv6Bonus = if (snapshot.isIpv6OnlyOrNat64 && provider.bootstrapIpv6.isNotEmpty()) 25.0 else 0.0

        // 8. Cooldown penalty
        val cooldownPenalty = if (inCooldown) 250.0 else 0.0

        // 9. Deterministic tiny tie-breaker ONLY when two providers have identical measured metrics
        val tieBreaker = (10 - provider.priorityRank) * 0.01

        return mediaScore +
            tlsScore +
            dnsReliabilityScore +
            benchmarkReachabilityScore +
            encryptionBonus +
            ipv6Bonus -
            latencyPenalty -
            cooldownPenalty +
            tieBreaker
    }

    /**
     * Dynamically ranks [candidates] by real network speed, DNS reliability, and real media
     * connection health (descending score).
     */
    fun rankProviders(
        candidates: List<SmartDnsProvider>,
        snapshot: SmartNetworkSnapshot,
        nowMs: Long = clockMs()
    ): List<SmartDnsProvider> {
        return candidates.sortedByDescending { provider ->
            computeScore(provider, snapshot, nowMs)
        }
    }

    /**
     * Returns the fastest healthy, benchmark-verified encrypted provider for the current epoch,
     * or null if no benchmark measurements are ready yet (caller starts immediately with safe default).
     */
    fun selectFastestReadyEncryptedProvider(
        snapshot: SmartNetworkSnapshot,
        excluded: Set<SmartDnsProviderId> = emptySet(),
        nowMs: Long = clockMs()
    ): SmartDnsProvider? {
        if (snapshot.shouldPreferSystemDns || !snapshot.isConnected) return null
        if (!hasReadyBenchmark(snapshot.epoch, nowMs)) return null

        val eligible = SmartDnsProviderRegistry.encryptedProviders.filter { provider ->
            if (provider.id in excluded) return@filter false
            if (isInCooldown(provider.id, nowMs)) return@filter false
            val h = getHealth(provider.id)
            // Must have a fresh reachable benchmark measurement and not have degraded media health
            val mediaAcceptable = h.mediaAttemptsTotal == 0 || h.mediaSuccessRate >= 0.4
            h.hasFreshBenchmark(snapshot.epoch, nowMs) && h.benchmarkReachable && mediaAcceptable
        }
        if (eligible.isEmpty()) return null
        return rankProviders(eligible, snapshot, nowMs).firstOrNull()
    }
}
