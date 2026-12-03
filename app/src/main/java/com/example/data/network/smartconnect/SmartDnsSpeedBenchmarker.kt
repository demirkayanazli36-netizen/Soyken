package com.example.data.network.smartconnect

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Low-cost, strictly bounded, off-main-thread background DNS speed benchmarker.
 *
 * Design guarantees (Section 3):
 * - Runs automatically on app startup and whenever active network epoch changes.
 * - Uses ONLY harmless public test domains — NEVER connects to or probes user media streams.
 * - NEVER blocks app launch or first stream playback waiting for measurements.
 * - Completely skipped when offline, VPN is active, or Android Private DNS is active.
 * - Yields immediately if a foreground media lookup is active or the network epoch changes.
 * - Encrypted providers (Cloudflare, Google, AdGuard Unfiltered, Quad9) are always prioritized;
 *   classic providers (Comodo, OpenDNS) are only checked when security policy permits.
 */
class SmartDnsSpeedBenchmarker(
    private val transport: SmartDnsTransport,
    private val healthMonitor: SmartDnsHealthMonitor,
    private val networkSnapshotProvider: () -> SmartNetworkSnapshot,
    private val isForegroundLookupActive: () -> Boolean = { false },
    private val isClassicPolicyAllowed: () -> Boolean = { true },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val probeTimeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS,
    private val onBenchmarkCompleted: (Long) -> Unit = {}
) {
    companion object {
        const val DEFAULT_PROBE_TIMEOUT_MS = 1_500L
        const val MAX_BENCHMARK_TOTAL_MS = 4_500L
        private const val MIN_REBENCHMARK_INTERVAL_MS = 15_000L

        /**
         * Harmless, stable public test domains used ONLY for passive DNS resolution speed checks.
         * Never contains user IPTV/M3U domains or stream URLs.
         */
        val HARMLESS_TEST_DOMAINS: List<String> = listOf(
            "example.com",
            "connectivitycheck.gstatic.com"
        )
    }

    private val coordinatorExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SmartDnsBench-Coord").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    private val probeExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "SmartDnsBench-Probe").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    private val activeRunEpoch = AtomicLong(0L)
    private val lastStartedMsByEpoch = AtomicLong(0L)
    private val isRunning = AtomicBoolean(false)

    @Volatile
    private var activeCoordinatorFuture: Future<*>? = null

    /**
     * Triggers a non-blocking background benchmark for [snapshot].
     * Returns immediately so app startup and first playback are NEVER delayed.
     */
    fun triggerBackgroundBenchmark(snapshot: SmartNetworkSnapshot = networkSnapshotProvider()) {
        if (!snapshot.isConnected || snapshot.shouldPreferSystemDns) {
            cancelActiveBenchmark()
            return
        }
        val now = clockMs()
        if (activeRunEpoch.get() == snapshot.epoch &&
            (isRunning.get() || (now - lastStartedMsByEpoch.get()) < MIN_REBENCHMARK_INTERVAL_MS)
        ) {
            return
        }

        cancelActiveBenchmark()
        activeRunEpoch.set(snapshot.epoch)
        lastStartedMsByEpoch.set(now)

        activeCoordinatorFuture = runCatching {
            coordinatorExecutor.submit {
                runBenchmarkInternal(snapshot)
            }
        }.getOrNull()
    }

    fun cancelActiveBenchmark() {
        runCatching { activeCoordinatorFuture?.cancel(true) }
        activeCoordinatorFuture = null
        isRunning.set(false)
    }

    /**
     * Deterministic synchronous execution hook for JVM unit tests.
     */
    internal fun runBenchmarkNowForTesting(
        snapshot: SmartNetworkSnapshot = networkSnapshotProvider(),
        includeClassicIfAllowed: Boolean = true
    ): Map<SmartDnsProviderId, BenchmarkSample> {
        activeRunEpoch.set(snapshot.epoch)
        return runBenchmarkInternal(snapshot, includeClassicIfAllowed = includeClassicIfAllowed)
    }

    data class BenchmarkSample(
        val providerId: SmartDnsProviderId,
        val protocol: SmartDnsProtocol,
        val reachable: Boolean,
        val latencyMs: Long,
        val timedOut: Boolean
    )

    private fun runBenchmarkInternal(
        snapshot: SmartNetworkSnapshot,
        includeClassicIfAllowed: Boolean = true
    ): Map<SmartDnsProviderId, BenchmarkSample> {
        if (!snapshot.isConnected || snapshot.shouldPreferSystemDns) return emptyMap()
        val epoch = snapshot.epoch
        isRunning.set(true)
        val deadlineMs = clockMs() + MAX_BENCHMARK_TOTAL_MS
        val results = LinkedHashMap<SmartDnsProviderId, BenchmarkSample>()
        val probeDomain = HARMLESS_TEST_DOMAINS[0]
        val qtype = if (snapshot.isIpv6OnlyOrNat64) SmartDnsWireCodec.TYPE_AAAA else SmartDnsWireCodec.TYPE_A

        try {
            // 1. Measure encrypted providers first (max 2 concurrent to stay low-cost)
            val encryptedBatches = SmartDnsProviderRegistry.encryptedProviders.chunked(2)
            for (batch in encryptedBatches) {
                if (shouldAbort(epoch, deadlineMs)) return results
                val batchResults = probeBatch(batch, probeDomain, qtype, snapshot, deadlineMs)
                for (sample in batchResults) {
                    if (shouldAbort(epoch, deadlineMs)) return results
                    results[sample.providerId] = sample
                    recordSample(epoch, sample)
                }
            }

            // 2. Measure Android System DNS baseline
            if (!shouldAbort(epoch, deadlineMs)) {
                val sysSample = probeSingle(SmartDnsProviderRegistry.SYSTEM, probeDomain, qtype, snapshot)
                if (!shouldAbort(epoch, deadlineMs)) {
                    results[sysSample.providerId] = sysSample
                    recordSample(epoch, sysSample)
                }
            }

            // 3. Measure classic providers ONLY when policy permits and budget remains
            if (includeClassicIfAllowed &&
                isClassicPolicyAllowed() &&
                !shouldAbort(epoch, deadlineMs)
            ) {
                val classicResults = probeBatch(
                    SmartDnsProviderRegistry.classicProviders,
                    probeDomain,
                    qtype,
                    snapshot,
                    deadlineMs
                )
                for (sample in classicResults) {
                    if (shouldAbort(epoch, deadlineMs)) return results
                    results[sample.providerId] = sample
                    recordSample(epoch, sample)
                }
            }

            if (results.isNotEmpty() && !shouldAbort(epoch, deadlineMs + 1_000L)) {
                healthMonitor.markBenchmarkCompleted(epoch, clockMs())
                runCatching { onBenchmarkCompleted(epoch) }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            isRunning.set(false)
        }
        return results
    }

    private fun probeBatch(
        providers: List<SmartDnsProvider>,
        hostname: String,
        qtype: Int,
        snapshot: SmartNetworkSnapshot,
        deadlineMs: Long
    ): List<BenchmarkSample> {
        val futures = providers.map { provider ->
            provider to probeExecutor.submit(Callable {
                probeSingle(provider, hostname, qtype, snapshot)
            })
        }
        val collected = ArrayList<BenchmarkSample>(providers.size)
        for ((provider, future) in futures) {
            val remaining = (deadlineMs - clockMs()).coerceAtLeast(1L)
            val waitMs = minOf(probeTimeoutMs, remaining)
            val sample = try {
                future.get(waitMs, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
                future.cancel(true)
                BenchmarkSample(
                    providerId = provider.id,
                    protocol = defaultProtocolFor(provider),
                    reachable = false,
                    latencyMs = waitMs,
                    timedOut = true
                )
            }
            collected.add(sample)
        }
        return collected
    }

    private fun probeSingle(
        provider: SmartDnsProvider,
        hostname: String,
        qtype: Int,
        snapshot: SmartNetworkSnapshot
    ): BenchmarkSample {
        val start = clockMs()
        val outcome = when {
            provider.id == SmartDnsProviderId.SYSTEM -> transport.querySystem(hostname)
            provider.supportsEncrypted -> {
                val doh = transport.queryDoH(provider, hostname, qtype, snapshot)
                if (doh is SmartDnsQueryOutcome.Success ||
                    doh is SmartDnsQueryOutcome.TlsVerificationError ||
                    doh is SmartDnsQueryOutcome.SecurityFiltered ||
                    doh is SmartDnsQueryOutcome.NxDomain
                ) {
                    doh
                } else {
                    transport.queryDoT(provider, hostname, qtype, snapshot)
                }
            }
            else -> transport.queryClassicUdpWithTcpFallback(provider, hostname, qtype)
        }
        val elapsed = (clockMs() - start).coerceAtLeast(1L)
        return when (outcome) {
            is SmartDnsQueryOutcome.Success -> BenchmarkSample(
                providerId = provider.id,
                protocol = outcome.protocol,
                reachable = outcome.addresses.isNotEmpty(),
                latencyMs = outcome.latencyMs.coerceAtLeast(1L),
                timedOut = false
            )
            is SmartDnsQueryOutcome.Timeout -> BenchmarkSample(
                providerId = provider.id,
                protocol = outcome.protocol,
                reachable = false,
                latencyMs = outcome.latencyMs.coerceAtLeast(elapsed),
                timedOut = true
            )
            is SmartDnsQueryOutcome.TlsVerificationError -> BenchmarkSample(
                providerId = provider.id,
                protocol = outcome.protocol,
                reachable = false,
                latencyMs = elapsed,
                timedOut = false
            )
            is SmartDnsQueryOutcome.NetworkError -> BenchmarkSample(
                providerId = provider.id,
                protocol = outcome.protocol,
                reachable = false,
                latencyMs = outcome.latencyMs.coerceAtLeast(elapsed),
                timedOut = false
            )
            is SmartDnsQueryOutcome.ServFail -> BenchmarkSample(
                providerId = provider.id,
                protocol = outcome.protocol,
                reachable = false,
                latencyMs = outcome.latencyMs.coerceAtLeast(elapsed),
                timedOut = false
            )
            is SmartDnsQueryOutcome.NoData,
            is SmartDnsQueryOutcome.NxDomain,
            is SmartDnsQueryOutcome.SecurityFiltered -> BenchmarkSample(
                providerId = provider.id,
                protocol = defaultProtocolFor(provider),
                reachable = false,
                latencyMs = elapsed,
                timedOut = false
            )
        }
    }

    private fun recordSample(epoch: Long, sample: BenchmarkSample) {
        healthMonitor.recordBenchmarkResult(
            epoch = epoch,
            providerId = sample.providerId,
            reachable = sample.reachable,
            latencyMs = sample.latencyMs,
            timedOut = sample.timedOut
        )
        SmartConnectDiagnostics.onDnsSpeedResult(
            epoch = epoch,
            providerId = sample.providerId,
            protocol = sample.protocol,
            reachable = sample.reachable,
            latencyMs = sample.latencyMs,
            timedOut = sample.timedOut
        )
    }

    private fun shouldAbort(expectedEpoch: Long, deadlineMs: Long): Boolean {
        if (Thread.currentThread().isInterrupted) return true
        val live = networkSnapshotProvider()
        if (live.epoch != expectedEpoch || !live.isConnected || live.shouldPreferSystemDns) return true
        if (isForegroundLookupActive()) return true
        return clockMs() >= deadlineMs
    }

    private fun defaultProtocolFor(provider: SmartDnsProvider): SmartDnsProtocol {
        return when {
            provider.id == SmartDnsProviderId.SYSTEM -> SmartDnsProtocol.SYSTEM
            provider.dohUrl != null -> SmartDnsProtocol.DOH
            provider.dotHost != null -> SmartDnsProtocol.DOT
            else -> SmartDnsProtocol.UDP_53
        }
    }
}
