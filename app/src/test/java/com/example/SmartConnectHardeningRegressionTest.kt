package com.example

import com.example.data.network.MediaNetworkClient
import com.example.data.network.smartconnect.SmartConnectErrorClass
import com.example.data.network.smartconnect.SmartConnectRecoveryController
import com.example.data.network.smartconnect.SmartDnsCache
import com.example.data.network.smartconnect.SmartDnsHealthMonitor
import com.example.data.network.smartconnect.SmartDnsProtocol
import com.example.data.network.smartconnect.SmartDnsProviderId
import com.example.data.network.smartconnect.SmartDnsProviderRegistry
import com.example.data.network.smartconnect.SmartDnsQueryOutcome
import com.example.data.network.smartconnect.SmartDnsResolverEngine
import com.example.data.network.smartconnect.SmartDnsWireCodec
import com.example.data.network.smartconnect.SmartNetworkSnapshot
import com.example.data.network.smartconnect.SmartNetworkType
import okhttp3.Dns
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SmartConnectHardeningRegressionTest {

    @After
    fun tearDown() {
        MediaNetworkClient.resetToSystemDns()
    }

    @Test
    fun adGuardUnfilteredEndpointAndBootstrapAddressesVerifiedWithZeroLegacyFilteredConfig() {
        val adguard = SmartDnsProviderRegistry.ADGUARD
        assertEquals("unfiltered.adguard-dns.com", adguard.host)
        assertEquals("https://unfiltered.adguard-dns.com/dns-query", adguard.dohUrl)
        assertEquals("unfiltered.adguard-dns.com", adguard.dotHost)
        assertEquals(853, adguard.dotPort)
        assertEquals(listOf("94.140.14.140", "94.140.14.141"), adguard.bootstrapIpv4)
        assertEquals(listOf("2a10:50c0::1:ff", "2a10:50c0::2:ff"), adguard.bootstrapIpv6)

        // Bootstrap InetAddress objects must preserve hostname for TLS SNI & X.509 verification
        val bootstrap = SmartDnsProviderRegistry.bootstrapAddressesFor(adguard)
        assertEquals(4, bootstrap.size)
        assertTrue(bootstrap.all { it.hostName == "unfiltered.adguard-dns.com" })

        // Verify zero legacy filtered AdGuard host or IPs remain in main source files
        val srcMain = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val legacyMarkers = listOf("dns.adguard.com", "94.140.14.14\"", "94.140.15.15", "2a10:50c0::ad1:ff", "2a10:50c0::ad2:ff")
        val ktFiles = srcMain.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        for (f in ktFiles) {
            val text = f.readText()
            for (marker in legacyMarkers) {
                assertFalse("Legacy AdGuard marker '$marker' must be removed from ${f.name}", text.contains(marker))
            }
        }
    }

    @Test
    fun vpnActiveNeverQueriesExternalDnsEvenWhenSystemDnsFails() {
        val externalCalls = AtomicInteger(0)
        val systemCalls = AtomicInteger(0)

        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = {
                systemCalls.incrementAndGet()
                SmartDnsQueryOutcome.NetworkError(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, "UnknownHostException", 10L)
            },
            onDoH = { p, _, _ ->
                externalCalls.incrementAndGet()
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(InetAddress.getByAddress("stream.example.org", byteArrayOf(198.toByte(), 51, 100, 10))),
                    ttlSeconds = 60L,
                    providerId = p.id,
                    protocol = SmartDnsProtocol.DOH,
                    latencyMs = 10L
                )
            },
            onDoT = { p, _, _ ->
                externalCalls.incrementAndGet()
                SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.DOT, 10L)
            },
            onClassic = { p, _, _ ->
                externalCalls.incrementAndGet()
                SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.UDP_53, 10L)
            }
        )

        val vpnSnap = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.VPN, isVpnActive = true)
        val engine = SmartDnsResolverEngine(transport = transport, networkSnapshotProvider = { vpnSnap })

        try {
            engine.lookup("stream.example.org")
            fail("Expected UnknownHostException under VPN when System DNS fails")
        } catch (_: UnknownHostException) {
            // Expected
        }

        assertEquals(1, systemCalls.get())
        assertEquals("VPN active MUST NOT issue any external DNS queries even on failure", 0, externalCalls.get())
    }

    @Test
    fun privateDnsActiveNeverQueriesExternalDnsEvenWhenSystemDnsFails() {
        val externalCalls = AtomicInteger(0)
        val systemCalls = AtomicInteger(0)

        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = {
                systemCalls.incrementAndGet()
                SmartDnsQueryOutcome.NetworkError(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, "UnknownHostException", 10L)
            },
            onDoH = { p, _, _ ->
                externalCalls.incrementAndGet()
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(InetAddress.getByAddress("stream.example.org", byteArrayOf(198.toByte(), 51, 100, 11))),
                    ttlSeconds = 60L,
                    providerId = p.id,
                    protocol = SmartDnsProtocol.DOH,
                    latencyMs = 10L
                )
            },
            onDoT = { p, _, _ ->
                externalCalls.incrementAndGet()
                SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.DOT, 10L)
            },
            onClassic = { p, _, _ ->
                externalCalls.incrementAndGet()
                SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.UDP_53, 10L)
            }
        )

        val privateDnsSnap = SmartNetworkSnapshot(
            epoch = 2L,
            networkType = SmartNetworkType.WIFI,
            isPrivateDnsActive = true,
            privateDnsServerName = "dns.user-chosen.example"
        )
        val engine = SmartDnsResolverEngine(transport = transport, networkSnapshotProvider = { privateDnsSnap })
        engine.onNetworkEpochChanged(privateDnsSnap)

        try {
            engine.lookup("stream.example.org")
            fail("Expected UnknownHostException under Android Private DNS when System DNS fails")
        } catch (_: UnknownHostException) {
            // Expected
        }

        assertEquals(1, systemCalls.get())
        assertEquals("Android Private DNS MUST NOT issue any external DNS queries even on failure", 0, externalCalls.get())
    }

    @Test
    fun retryAfterLongerThan20sIsNeverShortenedAndStopsWhenExceedingBudget() {
        val now = AtomicLong(2_000_000L)
        val controller = SmartConnectRecoveryController(
            clockMs = { now.get() },
            jitterProvider = { 0.0 }
        )
        val wifi = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)

        // 1. Server sends Retry-After: 60 -> MUST parse as 60_000ms (NEVER clamped to 20s!)
        val parsed60 = controller.parseRetryAfterHeaderMs("60", now.get())
        assertEquals(60_000L, parsed60)

        // 60s exceeds the 45s recovery budget -> MUST stop automatic recovery and return clear wait message
        val s1 = controller.startSession()
        val d60 = controller.evaluateRecovery(
            sessionId = s1,
            errorClass = SmartConnectErrorClass.HTTP_429,
            networkSnapshot = wifi,
            retryAfterHeaderMs = parsed60
        )
        assertFalse("Must NOT retry early when Retry-After (60s) exceeds 45s budget", d60.shouldRetry)
        assertFalse("Must NEVER switch DNS on HTTP 429", d60.allowDnsAlternative)
        assertEquals(60_000L, d60.retryAfterMs)
        assertNotNull(d60.userWaitMessage)
        assertTrue(d60.userWaitMessage!!.contains("60 saniye"))
        assertFalse(controller.uiState.value.isOptimizing)

        // 2. Server sends Retry-After: 30 within 45s budget -> MUST wait the FULL 30_000ms (never 20s) & never switch DNS
        val parsed30 = controller.parseRetryAfterHeaderMs("30", now.get())
        assertEquals(30_000L, parsed30)
        val s2 = controller.startSession()
        val d30 = controller.evaluateRecovery(
            sessionId = s2,
            errorClass = SmartConnectErrorClass.HTTP_429,
            networkSnapshot = wifi,
            retryAfterHeaderMs = parsed30
        )
        assertTrue(d30.shouldRetry)
        assertFalse(d30.allowDnsAlternative)
        assertEquals(30_000L, d30.delayMs)
    }

    @Test
    fun dnsTtlZeroIsNeverCachedAndShortTtlIsNeverRaisedTo15Seconds() {
        val now = AtomicLong(500_000L)
        val cache = SmartDnsCache(clockMs = { now.get() })

        // 1. Wire packet with TTL = 0 -> parsed minTtlSeconds MUST be 0L and NOT cached
        val q0 = SmartDnsWireCodec.buildQuery("ttl0.example.org", SmartDnsWireCodec.TYPE_A, transactionId = 0x1111)
        val p0 = buildSingleAResponse(q0.packet, 0x1111, byteArrayOf(198.toByte(), 51, 100, 1), ttlSeconds = 0L)
        val parsed0 = SmartDnsWireCodec.parseAndValidateResponse("ttl0.example.org", q0, p0)
        assertNotNull(parsed0)
        assertEquals(0L, parsed0!!.minTtlSeconds)
        assertFalse(
            "TTL=0 MUST NEVER be cached",
            cache.putRecord(1L, "ttl0.example.org", parsed0.addresses, SmartDnsProviderId.CLOUDFLARE, SmartDnsProtocol.DOH, parsed0.minTtlSeconds)
        )
        assertNull(cache.getValidRecord(1L, "ttl0.example.org"))

        // 2. Wire packet with short TTL = 5s -> MUST stay 5s (NEVER raised to 15s!) and expire right after 5s
        val q5 = SmartDnsWireCodec.buildQuery("ttl5.example.org", SmartDnsWireCodec.TYPE_A, transactionId = 0x2222)
        val p5 = buildSingleAResponse(q5.packet, 0x2222, byteArrayOf(198.toByte(), 51, 100, 5), ttlSeconds = 5L)
        val parsed5 = SmartDnsWireCodec.parseAndValidateResponse("ttl5.example.org", q5, p5)
        assertNotNull(parsed5)
        assertEquals(5L, parsed5!!.minTtlSeconds)
        assertTrue(
            cache.putRecord(1L, "ttl5.example.org", parsed5.addresses, SmartDnsProviderId.CLOUDFLARE, SmartDnsProtocol.DOH, parsed5.minTtlSeconds)
        )
        now.addAndGet(4_000L)
        assertNotNull(cache.getValidRecord(1L, "ttl5.example.org"))
        now.addAndGet(1_001L)
        assertNull("5s TTL MUST expire after 5s (not extended to 15s)", cache.getValidRecord(1L, "ttl5.example.org"))
    }

    @Test
    fun cnameChainUsesMinimumTtlAcrossCnameAndTerminalARecordIncludingZero() {
        // Case A: CNAME TTL=7s -> A TTL=300s => effective minTtlSeconds MUST be 7s
        val q1 = SmartDnsWireCodec.buildQuery("alias.example.org", SmartDnsWireCodec.TYPE_A, transactionId = 0x3333)
        val pkt1 = buildCnameAndAResponse(
            requestPacket = q1.packet,
            txId = 0x3333,
            qname = "alias.example.org",
            cnameTarget = "edge.cdn.example.org",
            cnameTtl = 7L,
            aTtl = 300L,
            ipv4 = byteArrayOf(198.toByte(), 51, 100, 77)
        )
        val parsed1 = SmartDnsWireCodec.parseAndValidateResponse("alias.example.org", q1, pkt1)
        assertNotNull(parsed1)
        assertEquals(7L, parsed1!!.minTtlSeconds)
        assertEquals("198.51.100.77", parsed1.addresses.first().hostAddress)
        assertEquals("alias.example.org", parsed1.addresses.first().hostName)

        // Case B: CNAME TTL=0s -> A TTL=300s => effective minTtlSeconds MUST be 0s (not cacheable)
        val q2 = SmartDnsWireCodec.buildQuery("alias0.example.org", SmartDnsWireCodec.TYPE_A, transactionId = 0x4444)
        val pkt2 = buildCnameAndAResponse(
            requestPacket = q2.packet,
            txId = 0x4444,
            qname = "alias0.example.org",
            cnameTarget = "edge0.cdn.example.org",
            cnameTtl = 0L,
            aTtl = 300L,
            ipv4 = byteArrayOf(198.toByte(), 51, 100, 78)
        )
        val parsed2 = SmartDnsWireCodec.parseAndValidateResponse("alias0.example.org", q2, pkt2)
        assertNotNull(parsed2)
        assertEquals(0L, parsed2!!.minTtlSeconds)
    }

    @Test
    fun dnsSecurityFilterAndSequentialQueriesNeverBypassSecurityBlockOrNxDomainAtAnyLatency() {
        // 1. Wire parser flags 0.0.0.0 null-IP sinkhole response as SecuritySinkhole
        val qSink = SmartDnsWireCodec.buildQuery("blocked.example.test", SmartDnsWireCodec.TYPE_A, transactionId = 0x5555)
        val pSink = buildSingleAResponse(qSink.packet, 0x5555, byteArrayOf(0, 0, 0, 0), ttlSeconds = 60L)
        val parsedSink = SmartDnsWireCodec.parseAndValidateResponse("blocked.example.test", qSink, pSink)
        assertNotNull(parsedSink)
        assertTrue(parsedSink!!.isSecuritySinkhole)
        assertTrue(parsedSink.addresses.isEmpty())

        // 2. Slow (>150ms old grace window, here 250ms) SecurityFiltered response on primary ranked
        //    provider MUST stop immediately with ZERO secondary encrypted queries and ZERO classic queries!
        val encryptedCalls = AtomicInteger(0)
        val classicCalls = AtomicInteger(0)
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { SmartDnsQueryOutcome.Timeout(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, 5L) },
            onDoH = { p, host, _ ->
                encryptedCalls.incrementAndGet()
                if (p.id == SmartDnsProviderId.CLOUDFLARE) {
                    Thread.sleep(250)
                    SmartDnsQueryOutcome.SecurityFiltered(p.id, SmartDnsProtocol.DOH, "SinkholeNullAddress", 250L)
                } else {
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 99))),
                        ttlSeconds = 60L,
                        providerId = p.id,
                        protocol = SmartDnsProtocol.DOH,
                        latencyMs = 5L
                    )
                }
            },
            onClassic = { p, _, _ ->
                classicCalls.incrementAndGet()
                SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.UDP_53, 5L)
            }
        )

        val engine = SmartDnsResolverEngine(transport = transport, networkSnapshotProvider = { snapshot })
        try {
            engine.lookup("malware.example.test")
            fail("Expected UnknownHostException when primary DNS reports slow 250ms security filter block")
        } catch (_: UnknownHostException) {
            // Expected
        }
        assertTrue(engine.getLastResolutionMeta("malware.example.test")?.wasSecurityFiltered == true)
        assertEquals("Sequential evaluation must NOT consult a second provider after SecurityFiltered", 1, encryptedCalls.get())
        assertEquals("Classic DNS must NEVER be queried after security filter block", 0, classicCalls.get())
    }

    @Test
    fun preExistingOkHttpClientsFollowDynamicDnsIsolationAndKeep6s15sDefaultTimeouts() {
        val preExisting = MediaNetworkClient.createHttpClient()
        assertEquals(6_000, preExisting.connectTimeoutMillis)
        assertEquals(15_000, preExisting.readTimeoutMillis)

        val customAddr = InetAddress.getByAddress("edge.example.org", byteArrayOf(198.toByte(), 51, 100, 42))
        val customHits = AtomicInteger(0)
        MediaNetworkClient.setDnsResolver(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                customHits.incrementAndGet()
                return listOf(customAddr)
            }
        })

        // Pre-existing client MUST immediately resolve via newly installed resolver (not stuck on old DNS)
        assertEquals(listOf(customAddr), preExisting.dns.lookup("edge.example.org"))
        assertEquals(1, customHits.get())

        // Resetting returns pre-existing client back to Dns.SYSTEM cleanly
        MediaNetworkClient.resetToSystemDns()
        assertEquals(Dns.SYSTEM, MediaNetworkClient.currentDnsResolver())
    }

    @Test
    fun tcpConnectAloneDoesNotPromoteProviderUntilRealHttp2xxMediaBytesArrive() {
        val now = AtomicLong(10_000L)
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { SmartDnsQueryOutcome.Timeout(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, 5L) },
            onDoH = { p, host, qtype ->
                if (p.id == SmartDnsProviderId.CLOUDFLARE && qtype == SmartDnsWireCodec.TYPE_A) {
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 66))),
                        ttlSeconds = 60L,
                        providerId = p.id,
                        protocol = SmartDnsProtocol.DOH,
                        latencyMs = 15L
                    )
                } else {
                    SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.DOH, 15L)
                }
            }
        )

        val cache = SmartDnsCache(clockMs = { now.get() })
        val health = SmartDnsHealthMonitor(clockMs = { now.get() })
        val engine = SmartDnsResolverEngine(
            transport = transport,
            cache = cache,
            healthMonitor = health,
            networkSnapshotProvider = { snapshot },
            clockMs = { now.get() }
        )

        val addrs = engine.lookup("live-tv.example.org")
        assertEquals(SmartDnsProviderId.CLOUDFLARE, engine.getLastResolutionMeta("live-tv.example.org")?.providerId)

        // 1. Raw TCP connect alone (no HTTP 2xx / no media bytes) MUST NOT promote host profile!
        engine.recordRealMediaConnectionResult(
            host = "live-tv.example.org",
            connectedAddress = addrs.first(),
            tcpSucceeded = true,
            tlsAttempted = false,
            tlsSucceeded = false,
            mediaBytesVerified = false
        )
        assertNull("TCP connect alone must NOT create a verified host profile", cache.getVerifiedProfile(1L, "live-tv.example.org"))

        // 2. HTTP 403 or 0 bytes MUST NOT promote host profile!
        assertFalse(engine.recordVerifiedMediaStreamSuccess("live-tv.example.org", httpStatusCode = 403, bytesReceived = 512L))
        assertFalse(engine.recordVerifiedMediaStreamSuccess("live-tv.example.org", httpStatusCode = 200, bytesReceived = 0L))
        assertNull(cache.getVerifiedProfile(1L, "live-tv.example.org"))

        // 3. HTTP 200 + real media bytes (> 0) promotes exact provider (CLOUDFLARE) for this host & epoch!
        assertTrue(
            engine.recordVerifiedMediaStreamSuccess(
                host = "live-tv.example.org",
                httpStatusCode = 200,
                bytesReceived = 16_384L,
                connectedAddress = addrs.first()
            )
        )
        val profile = cache.getVerifiedProfile(1L, "live-tv.example.org")
        assertNotNull(profile)
        assertEquals(SmartDnsProviderId.CLOUDFLARE, profile!!.providerId)
        assertEquals(1, health.getHealth(SmartDnsProviderId.CLOUDFLARE).realTcpSuccesses)
    }

    @Test
    fun shared45SecondRecoveryBudgetBoundsAllRecoveryStagesTogether() {
        val now = AtomicLong(1_000_000L)
        val controller = SmartConnectRecoveryController(
            clockMs = { now.get() },
            jitterProvider = { 0.0 }
        )
        val wifi = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)

        val session = controller.startSession()
        assertEquals(45_000L, controller.remainingBudgetMs())

        // Simulate 20s spent in initial DNS + watchdog
        now.addAndGet(20_000L)
        assertEquals(25_000L, controller.remainingBudgetMs())

        val d1 = controller.evaluateRecovery(session, SmartConnectErrorClass.SOCKET_TIMEOUT, wifi)
        assertTrue(d1.shouldRetry)

        // Simulate another 24.5s spent in Media3 retry + StreamProbe -> only 500ms left (<= 1_000ms threshold)
        now.addAndGet(24_500L)
        assertEquals(500L, controller.remainingBudgetMs())

        val d2 = controller.evaluateRecovery(session, SmartConnectErrorClass.UNKNOWN_HOST, wifi)
        assertFalse("Recovery must stop once shared 45s budget is exhausted", d2.shouldRetry)
        assertFalse(controller.uiState.value.isOptimizing)
    }

    @Test
    fun channelSwitchAndNetworkChangeCancelInFlightDnsAndRecoveryOperations() {
        val startedLatch = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val transportCancelled = AtomicBoolean(false)
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)

        val blockingTransport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { SmartDnsQueryOutcome.Timeout(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, 5L) },
            onDoH = { p, _, _ ->
                startedLatch.countDown()
                try {
                    Thread.sleep(5_000L)
                } catch (_: InterruptedException) {
                    interrupted.set(true)
                }
                SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.DOH, 5_000L)
            },
            onCancelActiveQueries = { transportCancelled.set(true) }
        )

        val engine = SmartDnsResolverEngine(transport = blockingTransport, networkSnapshotProvider = { snapshot })
        val controller = SmartConnectRecoveryController()
        val sessionId = controller.startSession()
        controller.evaluateRecovery(sessionId, SmartConnectErrorClass.SOCKET_TIMEOUT, snapshot)
        assertTrue(controller.uiState.value.isOptimizing)

        val worker = Thread {
            runCatching { engine.lookup("slow-channel.example.org") }
        }.apply { isDaemon = true; start() }

        assertTrue("Expected in-flight external DNS query to start", startedLatch.await(2, TimeUnit.SECONDS))

        // Simulate channel switch / network change cancellation
        controller.cancelSession(sessionId)
        val cancelledCount = engine.cancelInFlightQueries()
        worker.join(2_000L)

        assertTrue("Expected at least one in-flight DNS future to be cancelled", cancelledCount >= 1)
        assertTrue("Underlying transport active DoH calls MUST be cancelled", transportCancelled.get())
        assertTrue("In-flight DNS query thread should be interrupted promptly", interrupted.get())
        assertFalse(controller.isSessionActive(sessionId))
        assertFalse(controller.uiState.value.isOptimizing)
    }

    @Test
    fun exhausted45sBudgetCancelsDnsAndVerifiedPlaybackOpensFreshMidStreamBudget() {
        val now = AtomicLong(1_000_000L)
        val controller = SmartConnectRecoveryController(
            clockMs = { now.get() },
            jitterProvider = { 0.0 }
        )
        val wifi = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val externalCalls = AtomicInteger(0)
        val cancelCalls = AtomicInteger(0)

        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { SmartDnsQueryOutcome.Timeout(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, 5L) },
            onDoH = { p, host, _ ->
                externalCalls.incrementAndGet()
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 12))),
                    ttlSeconds = 60L,
                    providerId = p.id,
                    protocol = SmartDnsProtocol.DOH,
                    latencyMs = 10L
                )
            },
            onCancelActiveQueries = { cancelCalls.incrementAndGet() }
        )

        val engine = SmartDnsResolverEngine(
            transport = transport,
            networkSnapshotProvider = { wifi },
            clockMs = { now.get() },
            remainingBudgetMsProvider = { controller.remainingBudgetMs() }
        )

        val session = controller.startSession()
        // Advance 46s -> shared 45s startup budget exhausted -> DNS must immediately abort & cancel transport!
        now.addAndGet(46_000L)
        assertEquals(0L, controller.remainingBudgetMs())
        try {
            engine.lookup("budget-expired.example.org")
            fail("Expected UnknownHostException when shared 45s budget is exhausted")
        } catch (_: UnknownHostException) {
            // Expected
        }
        assertEquals("External DNS must NOT be queried once 45s budget is 0ms", 0, externalCalls.get())
        assertTrue("Exhausted budget must cancel active transport queries", cancelCalls.get() >= 1)

        // Now start a new session, verify playback success, watch 10 minutes (600s), then drop mid-stream:
        val s2 = controller.startSession()
        controller.onConnectionVerifiedSuccess(s2)
        now.addAndGet(600_000L)
        // Ongoing verified playback must NOT be starved of DNS budget after 45s
        assertEquals(SmartConnectRecoveryController.MAX_TOTAL_BUDGET_MS, controller.remainingBudgetMs())
        // Mid-stream error opens a fresh bounded 45s recovery window
        val midDecision = controller.evaluateRecovery(s2, SmartConnectErrorClass.SOCKET_TIMEOUT, wifi)
        assertTrue("Mid-stream VOD/Live interruption must receive a fresh bounded 45s recovery budget", midDecision.shouldRetry)
        // Advancing another 46s exhausts the mid-stream recovery budget cleanly
        now.addAndGet(46_000L)
        val afterMidExpiry = controller.evaluateRecovery(s2, SmartConnectErrorClass.SOCKET_TIMEOUT, wifi)
        assertFalse(afterMidExpiry.shouldRetry)
    }

    @Test
    fun midQueryVpnAndPrivateDnsActivationDiscardsPreVpnExternalResultAndOldExternalCache() {
        val now = AtomicLong(2_000_000L)
        val liveSnapshot = java.util.concurrent.atomic.AtomicReference(
            SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI, isVpnActive = false)
        )
        val queryEnteredLatch = CountDownLatch(1)
        val releaseExternalLatch = CountDownLatch(1)
        val systemFallbackAddr = InetAddress.getByAddress("vpn-race.example.org", byteArrayOf(198.toByte(), 51, 100, 200.toByte()))
        val preVpnExternalAddr = InetAddress.getByAddress("vpn-race.example.org", byteArrayOf(198.toByte(), 51, 100, 1))
        val externalCalls = AtomicInteger(0)

        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = {
                if (liveSnapshot.get().shouldPreferSystemDns) {
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(systemFallbackAddr),
                        ttlSeconds = 60L,
                        providerId = SmartDnsProviderId.SYSTEM,
                        protocol = SmartDnsProtocol.SYSTEM,
                        latencyMs = 5L
                    )
                } else {
                    SmartDnsQueryOutcome.Timeout(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, 5L)
                }
            },
            onDoH = { p, _, _ ->
                externalCalls.incrementAndGet()
                queryEnteredLatch.countDown()
                releaseExternalLatch.await(2, TimeUnit.SECONDS)
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(preVpnExternalAddr),
                    ttlSeconds = 120L,
                    providerId = p.id,
                    protocol = SmartDnsProtocol.DOH,
                    latencyMs = 30L
                )
            }
        )

        val cache = SmartDnsCache(clockMs = { now.get() })
        // Pre-populate old epoch-1 external cache before VPN turns on
        cache.putRecord(1L, "cached-pre-vpn.example.org", listOf(preVpnExternalAddr), SmartDnsProviderId.CLOUDFLARE, SmartDnsProtocol.DOH, 120L)
        assertNotNull(cache.getValidRecord(1L, "cached-pre-vpn.example.org"))

        val engine = SmartDnsResolverEngine(
            transport = transport,
            cache = cache,
            networkSnapshotProvider = { liveSnapshot.get() },
            clockMs = { now.get() }
        )

        val resolvedRef = java.util.concurrent.atomic.AtomicReference<List<InetAddress>>()
        val worker = Thread {
            resolvedRef.set(engine.lookup("vpn-race.example.org"))
        }.apply { isDaemon = true; start() }

        assertTrue(queryEnteredLatch.await(2, TimeUnit.SECONDS))

        // VPN activates while external DNS query is in-flight!
        val vpnSnap = SmartNetworkSnapshot(epoch = 2L, networkType = SmartNetworkType.VPN, isVpnActive = true)
        liveSnapshot.set(vpnSnap)
        engine.onNetworkEpochChanged(vpnSnap)
        releaseExternalLatch.countDown()
        worker.join(2_000L)

        // 1. Old pre-VPN external cache MUST be completely cleared and unreachable under VPN epoch
        assertNull("Old external cache must NEVER be used after VPN activates", cache.getValidRecord(2L, "cached-pre-vpn.example.org"))
        assertNull(cache.getValidRecord(1L, "cached-pre-vpn.example.org"))

        // 2. In-flight pre-VPN external result (198.51.100.1) MUST be discarded; System DNS (198.51.100.200) returned!
        val resolved = resolvedRef.get()
        assertNotNull(resolved)
        assertEquals("Pre-VPN external DNS answer MUST be discarded when VPN activates mid-query", "198.51.100.200", resolved.first().hostAddress)
        assertEquals(SmartDnsProviderId.SYSTEM, engine.getLastResolutionMeta("vpn-race.example.org")?.providerId)
    }

    @Test
    fun http429RetryAfterBlocksMedia3AutoRetryAndManualRetryUntilCooldownExpires() {
        val now = AtomicLong(3_000_000L)
        val controller = SmartConnectRecoveryController(
            clockMs = { now.get() },
            jitterProvider = { 0.0 }
        )
        val wifi = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val dummyDataSpec = allocateDummyDataSpec()
        val ex429 = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
            429,
            "Too Many Requests",
            null,
            mapOf("Retry-After" to listOf("60")),
            dummyDataSpec,
            ByteArray(0)
        )

        // 1. Media3 LoadErrorHandlingPolicy helper detects HTTP 429 inside wrapped exceptions
        assertTrue(controller.isHttp429(RuntimeException("wrapped", ex429)))
        assertFalse(controller.isHttp429(RuntimeException("plain io")))

        // 2. evaluateRecovery records full 60s per-host cooldown and refuses early auto-retry
        val s1 = controller.startSession()
        val parsed = controller.extractRetryAfterMs(ex429)
        assertEquals(60_000L, parsed)
        val decision = controller.evaluateRecovery(
            sessionId = s1,
            errorClass = SmartConnectErrorClass.HTTP_429,
            networkSnapshot = wifi,
            retryAfterHeaderMs = parsed,
            host = "cdn.example.org"
        )
        assertFalse(decision.shouldRetry)
        assertEquals(60_000L, controller.remainingRateLimitWaitMs("cdn.example.org"))

        // 3. Manual "Yeniden Dene" click at +25s MUST STILL be blocked (35s remaining)!
        now.addAndGet(25_000L)
        assertEquals(35_000L, controller.remainingRateLimitWaitMs("CDN.EXAMPLE.ORG"))

        // 4. Another host is NOT blocked by cdn.example.org's 429 cooldown
        assertEquals(0L, controller.remainingRateLimitWaitMs("other-stream.example.org"))

        // 5. After full 60s elapse (+36s more -> 61s total), manual retry is permitted again
        now.addAndGet(36_000L)
        assertEquals(0L, controller.remainingRateLimitWaitMs("cdn.example.org"))
    }

    @Test
    fun concurrentMultiHostAndCrossEpochRequestsNeverMisattributeDnsProviderSuccess() {
        val now = AtomicLong(4_000_000L)
        val liveEpoch = AtomicLong(1L)
        val cache = SmartDnsCache(clockMs = { now.get() })
        val health = SmartDnsHealthMonitor(clockMs = { now.get() })

        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { SmartDnsQueryOutcome.Timeout(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, 5L) },
            onDoH = { p, host, qtype ->
                if (qtype != SmartDnsWireCodec.TYPE_A) {
                    SmartDnsQueryOutcome.NoData(p.id, SmartDnsProtocol.DOH, 5L)
                } else if (host == "stream-a.example.org" && p.id == SmartDnsProviderId.CLOUDFLARE) {
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 10))),
                        ttlSeconds = 60L,
                        providerId = p.id,
                        protocol = SmartDnsProtocol.DOH,
                        latencyMs = 10L
                    )
                } else if (host == "logo-cdn.example.org" && p.id == SmartDnsProviderId.GOOGLE) {
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 20))),
                        ttlSeconds = 60L,
                        providerId = p.id,
                        protocol = SmartDnsProtocol.DOH,
                        latencyMs = 10L
                    )
                } else {
                    SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.DOH, 10L)
                }
            }
        )

        val engine = SmartDnsResolverEngine(
            transport = transport,
            cache = cache,
            healthMonitor = health,
            networkSnapshotProvider = { SmartNetworkSnapshot(epoch = liveEpoch.get(), networkType = SmartNetworkType.WIFI) },
            clockMs = { now.get() }
        )

        val streamAddrs = engine.lookup("stream-a.example.org")
        val logoAddrs = engine.lookup("logo-cdn.example.org")
        val streamMeta = engine.getLastResolutionMeta("stream-a.example.org")
        val logoMeta = engine.getLastResolutionMeta("logo-cdn.example.org")
        assertNotNull(streamMeta)
        assertNotNull(logoMeta)
        assertEquals(SmartDnsProviderId.CLOUDFLARE, streamMeta!!.providerId)
        assertEquals(SmartDnsProviderId.GOOGLE, logoMeta!!.providerId)

        // 1. Mismatched host meta (logoMeta passed for stream-a) MUST be rejected!
        assertFalse(
            "Mismatched host resolution meta MUST NEVER be attributed to another host",
            engine.recordVerifiedMediaStreamSuccess(
                host = "stream-a.example.org",
                httpStatusCode = 200,
                bytesReceived = 8_192L,
                connectedAddress = streamAddrs.first(),
                explicitMeta = logoMeta
            )
        )
        assertNull(cache.getVerifiedProfile(1L, "stream-a.example.org"))

        // 2. Exact matching host + epoch promotes stream-a cleanly to CLOUDFLARE (never GOOGLE)
        assertTrue(
            engine.recordVerifiedMediaStreamSuccess(
                host = "stream-a.example.org",
                httpStatusCode = 200,
                bytesReceived = 8_192L,
                connectedAddress = streamAddrs.first(),
                explicitMeta = streamMeta
            )
        )
        assertEquals(SmartDnsProviderId.CLOUDFLARE, cache.getVerifiedProfile(1L, "stream-a.example.org")?.providerId)
        assertNull("Logo host must NOT be promoted when only stream-a succeeded", cache.getVerifiedProfile(1L, "logo-cdn.example.org"))

        // 3. After network epoch transitions 1 -> 2, stale epoch-1 meta MUST be rejected!
        liveEpoch.set(2L)
        engine.onNetworkEpochChanged(SmartNetworkSnapshot(epoch = 2L, networkType = SmartNetworkType.CELLULAR))
        assertNull("Old-epoch lastResolutionMeta must NOT be returned on new epoch", engine.getLastResolutionMeta("logo-cdn.example.org"))
        assertFalse(
            "Old-epoch meta must NEVER promote a profile in the new network epoch",
            engine.recordVerifiedMediaStreamSuccess(
                host = "logo-cdn.example.org",
                httpStatusCode = 200,
                bytesReceived = 4_096L,
                connectedAddress = logoAddrs.first(),
                explicitMeta = logoMeta
            )
        )
        assertNull(cache.getVerifiedProfile(2L, "logo-cdn.example.org"))
    }

    @Test
    fun vodReconnectAndWatchPartyAndPlayerViewGuardsRemainIntact() {
        val srcMain = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val playerViewText = File(srcMain, "java/com/example/ui/components/PlayerView.kt").readText()
        val mediaClientText = File(srcMain, "java/com/example/data/network/MediaNetworkClient.kt").readText()
        val dataSourceText = File(srcMain, "java/com/example/data/network/MediaOkHttpDataSource.kt").readText()

        // 1. Media3 policy blocks HTTP 429 auto-retry
        assertTrue(playerViewText.contains("SmartDnsResolver.recoveryController.isHttp429(loadErrorInfo.exception)"))
        // 2. Manual retry buttons enforce HTTP 429 cooldown via remainingRateLimitWaitMs
        assertTrue(playerViewText.contains("SmartDnsResolver.recoveryController.remainingRateLimitWaitMs(retryHost)"))
        // 3. In-place live recovery & failover both exclude HTTP 429
        assertTrue(playerViewText.contains("smartErrorClass != SmartConnectErrorClass.HTTP_429"))
        // 4. VOD reconnect resets readiness before smartConnectRetryNonce++ so mid-stream VOD reloads
        //    while preserving pendingResumeSeekMs and paused shouldAutoPlay state
        assertTrue(playerViewText.contains("hasReachedReady = false\n                        hasReachedReadyFlag.set(false)\n                        hasError = false\n                        isBuffering = true\n                        smartConnectPendingDelayMs = decision.delayMs\n                        smartConnectRetryNonce++"))
        // 5. Only MediaOkHttpDataSource enables VerifiedHostProfile promotion (Coil/M3U default to false)
        assertTrue(mediaClientText.contains("enableMediaProfilePromotion: Boolean = false"))
        assertTrue(dataSourceText.contains("enableMediaProfilePromotion = true"))
        // 6. Watch Party recovery path NEVER emits host playback commands from onPlayerError / SmartConnect
        val smartRecoveryBlock = playerViewText.substringAfter("Smart Connect automatic bounded recovery").substringBefore("Multi-stage automatic failover")
        assertFalse(smartRecoveryBlock.contains("onHostPlayPause"))
        assertFalse(smartRecoveryBlock.contains("onHostSeek"))
        assertFalse(smartRecoveryBlock.contains("onHostContentChanged"))
    }

    private fun buildSingleAResponse(
        requestPacket: ByteArray,
        txId: Int,
        ipv4: ByteArray,
        ttlSeconds: Long
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((txId ushr 8) and 0xFF); out.write(txId and 0xFF)
        out.write(0x81); out.write(0x80) // QR=1, RD=1, RA=1, RCODE=0
        out.write(0x00); out.write(0x01) // QDCOUNT=1
        out.write(0x00); out.write(0x01) // ANCOUNT=1
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)
        out.write(requestPacket, 12, requestPacket.size - 12)
        // Answer RR pointing to QNAME at offset 12 (0xC00C)
        out.write(0xC0); out.write(0x0C)
        out.write(0x00); out.write(0x01) // TYPE A
        out.write(0x00); out.write(0x01) // CLASS IN
        writeU32(out, ttlSeconds)
        out.write(0x00); out.write(0x04) // RDLENGTH=4
        out.write(ipv4)
        return out.toByteArray()
    }

    private fun buildCnameAndAResponse(
        requestPacket: ByteArray,
        txId: Int,
        qname: String,
        cnameTarget: String,
        cnameTtl: Long,
        aTtl: Long,
        ipv4: ByteArray
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((txId ushr 8) and 0xFF); out.write(txId and 0xFF)
        out.write(0x81); out.write(0x80)
        out.write(0x00); out.write(0x01) // QDCOUNT=1
        out.write(0x00); out.write(0x02) // ANCOUNT=2 (CNAME + A)
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)
        out.write(requestPacket, 12, requestPacket.size - 12)

        val encodedTarget = encodeDnsName(cnameTarget)
        // RR 1: qname IN CNAME cnameTarget (TTL = cnameTtl)
        out.write(encodeDnsName(qname))
        out.write(0x00); out.write(0x05) // TYPE CNAME
        out.write(0x00); out.write(0x01) // CLASS IN
        writeU32(out, cnameTtl)
        out.write((encodedTarget.size ushr 8) and 0xFF); out.write(encodedTarget.size and 0xFF)
        out.write(encodedTarget)

        // RR 2: cnameTarget IN A ipv4 (TTL = aTtl)
        out.write(encodedTarget)
        out.write(0x00); out.write(0x01) // TYPE A
        out.write(0x00); out.write(0x01) // CLASS IN
        writeU32(out, aTtl)
        out.write(0x00); out.write(0x04)
        out.write(ipv4)

        return out.toByteArray()
    }

    private fun encodeDnsName(host: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (label in host.trimEnd('.').split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0x00)
        return out.toByteArray()
    }

    private fun writeU32(out: ByteArrayOutputStream, value: Long) {
        out.write(((value ushr 24) and 0xFF).toInt())
        out.write(((value ushr 16) and 0xFF).toInt())
        out.write(((value ushr 8) and 0xFF).toInt())
        out.write((value and 0xFF).toInt())
    }

    private fun allocateDummyDataSpec(): androidx.media3.datasource.DataSpec {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        val alloc = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return alloc.invoke(unsafe, androidx.media3.datasource.DataSpec::class.java) as androidx.media3.datasource.DataSpec
    }
}
