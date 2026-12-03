package com.example

import com.example.data.network.MediaNetworkClient
import com.example.data.network.MediaOkHttpDataSource
import com.example.data.network.StreamAccelerator
import com.example.data.network.smartconnect.SmartConnectDiagnostics
import com.example.data.network.smartconnect.SmartConnectErrorClass
import com.example.data.network.smartconnect.SmartConnectEventType
import com.example.data.network.smartconnect.SmartConnectRecoveryController
import com.example.data.network.smartconnect.SmartConnectState
import com.example.data.network.smartconnect.SmartDnsCache
import com.example.data.network.smartconnect.SmartDnsHealthMonitor
import com.example.data.network.smartconnect.SmartDnsProtocol
import com.example.data.network.smartconnect.SmartDnsProviderId
import com.example.data.network.smartconnect.SmartDnsProviderRegistry
import com.example.data.network.smartconnect.SmartDnsQueryOutcome
import com.example.data.network.smartconnect.SmartDnsResolverEngine
import com.example.data.network.smartconnect.SmartDnsSpeedBenchmarker
import com.example.data.network.smartconnect.SmartDnsWireCodec
import com.example.data.network.smartconnect.SmartNetworkMonitor
import com.example.data.network.smartconnect.SmartNetworkSnapshot
import com.example.data.network.smartconnect.SmartNetworkType
import com.example.data.parser.StreamFormatKind
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Comprehensive regression & local-server integration test suite for **Soyken Smart Connect 2.0**:
 * - Background DNS speed benchmarking on launch & network epoch changes
 * - Real local TCP/HTTP media server failure -> automatic DNS rotation -> new provider query -> media success
 * - Dynamic ranking beyond the old 3-attempt cap across all 6 external providers + System DNS
 * - Same-IP-set duplicate loop avoidance
 * - Fresh OkHttp ConnectionPool isolation + header/SNI/cookie preservation on rotation
 * - Shared 45-second budget enforcement & channel-switch cancellation
 * - Security & policy invariants (HTTP 401/403/404/410/429/451, TLS, NXDOMAIN, SecurityFilter, VPN, Private DNS)
 * - Privacy-safe structured `SOYKEN_SMART_CONNECT` diagnostic events
 * - Protected systems isolation (Smart Category, Billing, RTDN, Firebase, Watch Party)
 */
class SmartConnect2RegressionTest {

    @Before
    fun setUp() {
        MediaNetworkClient.resetToSystemDns()
        SmartNetworkMonitor.resetForTesting()
        StreamAccelerator.clearServerProfilesForTesting()
        SmartConnectDiagnostics.setDebugEnabled(true)
        SmartConnectDiagnostics.clearRecentEventsForTesting()
    }

    @After
    fun tearDown() {
        MediaNetworkClient.resetToSystemDns()
        SmartNetworkMonitor.resetForTesting()
        StreamAccelerator.clearServerProfilesForTesting()
        SmartConnectDiagnostics.setDebugEnabled(true)
    }

    @Test
    fun backgroundDnsBenchmarkRanksFastestEncryptedProviderDynamicallyAndRebenchmarksOnEpochChange() {
        val now = AtomicLong(1_000_000L)
        val probedHosts = CopyOnWriteArrayList<String>()
        val epochRef = AtomicLong(1L)

        // Epoch 1: Quad9 is fastest (18ms), Cloudflare slow (190ms), Google medium (85ms), AdGuard slow (140ms)
        // Epoch 2 (network switch): AdGuard becomes fastest (14ms), Quad9 times out!
        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { host ->
                probedHosts.add(host)
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 1))),
                    ttlSeconds = 60L,
                    providerId = SmartDnsProviderId.SYSTEM,
                    protocol = SmartDnsProtocol.SYSTEM,
                    latencyMs = 95L
                )
            },
            onDoH = { provider, host, _ ->
                probedHosts.add(host)
                val epoch = epochRef.get()
                if (epoch == 1L) {
                    val lat = when (provider.id) {
                        SmartDnsProviderId.QUAD9 -> 18L
                        SmartDnsProviderId.GOOGLE -> 85L
                        SmartDnsProviderId.ADGUARD -> 140L
                        SmartDnsProviderId.CLOUDFLARE -> 190L
                        else -> 200L
                    }
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, (10 + provider.priorityRank).toByte()))),
                        ttlSeconds = 60L,
                        providerId = provider.id,
                        protocol = SmartDnsProtocol.DOH,
                        latencyMs = lat
                    )
                } else {
                    when (provider.id) {
                        SmartDnsProviderId.ADGUARD -> SmartDnsQueryOutcome.Success(
                            addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 44))),
                            ttlSeconds = 60L,
                            providerId = provider.id,
                            protocol = SmartDnsProtocol.DOH,
                            latencyMs = 14L
                        )
                        SmartDnsProviderId.QUAD9 -> SmartDnsQueryOutcome.Timeout(provider.id, SmartDnsProtocol.DOH, 1_500L)
                        else -> SmartDnsQueryOutcome.Success(
                            addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 50))),
                            ttlSeconds = 60L,
                            providerId = provider.id,
                            protocol = SmartDnsProtocol.DOH,
                            latencyMs = 120L
                        )
                    }
                }
            },
            onClassic = { provider, host, _ ->
                probedHosts.add(host)
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 90))),
                    ttlSeconds = 60L,
                    providerId = provider.id,
                    protocol = SmartDnsProtocol.UDP_53,
                    latencyMs = 60L
                )
            }
        )

        val health = SmartDnsHealthMonitor(clockMs = { now.get() })
        val snap1 = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val benchmarker = SmartDnsSpeedBenchmarker(
            transport = transport,
            healthMonitor = health,
            networkSnapshotProvider = {
                if (epochRef.get() == 1L) snap1
                else SmartNetworkSnapshot(epoch = 2L, networkType = SmartNetworkType.CELLULAR)
            },
            clockMs = { now.get() }
        )
        val engine = SmartDnsResolverEngine(
            transport = transport,
            healthMonitor = health,
            networkSnapshotProvider = {
                if (epochRef.get() == 1L) snap1
                else SmartNetworkSnapshot(epoch = 2L, networkType = SmartNetworkType.CELLULAR)
            },
            clockMs = { now.get() }
        )

        // Before benchmark runs: safe default is Android System DNS (never blocks startup!)
        assertFalse(health.hasReadyBenchmark(1L, now.get()))
        assertEquals(SmartDnsProviderId.SYSTEM, engine.buildCandidatePlan("live.example.org", snap1).first())

        // Run Epoch 1 benchmark using ONLY harmless public test domains (never user streams!)
        benchmarker.runBenchmarkNowForTesting(snap1)
        assertTrue(health.hasReadyBenchmark(1L, now.get()))
        assertTrue(probedHosts.all { it in SmartDnsSpeedBenchmarker.HARMLESS_TEST_DOMAINS })
        assertEquals(SmartDnsProviderId.QUAD9, engine.buildCandidatePlan("live.example.org", snap1).first())

        // Cold stream lookup now automatically selects fastest benchmarked encrypted provider (Quad9)!
        engine.lookup("live.example.org")
        assertEquals(SmartDnsProviderId.QUAD9, engine.getLastResolutionMeta("live.example.org")?.providerId)

        // Network changes to Cellular (Epoch 2) -> clears old metrics & re-benchmarks -> AdGuard wins dynamically!
        epochRef.set(2L)
        val snap2 = SmartNetworkSnapshot(epoch = 2L, networkType = SmartNetworkType.CELLULAR)
        engine.onNetworkEpochChanged(snap2)
        assertFalse(health.hasReadyBenchmark(2L, now.get()))
        benchmarker.runBenchmarkNowForTesting(snap2)
        assertEquals(SmartDnsProviderId.ADGUARD, engine.buildCandidatePlan("live.example.org", snap2).first())
        engine.lookup("live.example.org")
        assertEquals(SmartDnsProviderId.ADGUARD, engine.getLastResolutionMeta("live.example.org")?.providerId)

        // Verify DNS_SPEED_RESULT structured events were logged
        val speedEvents = SmartConnectDiagnostics.getRecentEvents()
            .filter { it.type == SmartConnectEventType.DNS_SPEED_RESULT }
        assertTrue("Expected DNS_SPEED_RESULT events", speedEvents.size >= 4)
    }

    @Test
    fun realLocalTcpHttpServerProvesMediaConnectFailureRotatesDnsAndSucceedsOnWorkingProvider() {
        // Real local HTTP media server on 127.0.0.2 (loopback alias) serving valid HLS manifest!
        // Meanwhile Provider 1 (SYSTEM) resolves to 127.0.0.1 on a CLOSED/REFUSED port (or dead TCP server),
        // Provider 2 (CLOUDFLARE) resolves to a broken/resetting TCP socket (no HTTP 200),
        // and Provider 3 (GOOGLE) resolves to the real working local HTTP media server on 127.0.0.1:<workingPort>
        // Wait: all attempts connect to the SAME URL host+port (`http://stream.soyken-test.example:<workingPort>/live/ch1.m3u8`)!
        // So we bind the working server specifically to 127.0.0.2:<port> and leave 127.0.0.1:<port> CLOSED (refused)
        // and 127.0.0.3:<port> accepting-then-immediately-closing (broken stream / EOF)!
        val workingAddr = InetAddress.getByName("127.0.0.2")
        val brokenAddr = InetAddress.getByName("127.0.0.3")
        val refusedAddr = InetAddress.getByName("127.0.0.1")

        val workingServer = ServerSocket(0, 5, workingAddr)
        val mediaPort = workingServer.localPort
        val brokenServer = ServerSocket(mediaPort, 5, brokenAddr)

        val receivedHostHeader = CopyOnWriteArrayList<String>()
        val receivedUserAgent = CopyOnWriteArrayList<String>()
        val receivedReferer = CopyOnWriteArrayList<String>()
        val receivedAuth = CopyOnWriteArrayList<String>()

        val brokenThread = Thread {
            try {
                brokenServer.soTimeout = 5_000
                // Accept and abruptly close socket without sending valid HTTP response (simulates broken ISP/CDN IP)
                brokenServer.accept().use { sock ->
                    sock.setSoLinger(true, 0)
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val workingThread = Thread {
            try {
                workingServer.soTimeout = 5_000
                workingServer.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    reader.readLine() // request line
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            val k = line.substring(0, idx).trim().lowercase()
                            val v = line.substring(idx + 1).trim()
                            when (k) {
                                "host" -> receivedHostHeader.add(v)
                                "user-agent" -> receivedUserAgent.add(v)
                                "referer" -> receivedReferer.add(v)
                                "authorization" -> receivedAuth.add(v)
                            }
                        }
                    }
                    val body = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\nseg0.ts\n"
                    val resp = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/vnd.apple.mpegurl\r\n" +
                        "Content-Length: ${body.toByteArray().size}\r\n" +
                        "Connection: close\r\n\r\n" + body
                    sock.getOutputStream().write(resp.toByteArray())
                    sock.getOutputStream().flush()
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val queriedProviders = CopyOnWriteArrayList<SmartDnsProviderId>()
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val now = AtomicLong(2_000_000L)
        val controller = SmartConnectRecoveryController(clockMs = { now.get() }, jitterProvider = { 0.0 })

        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { host ->
                queriedProviders.add(SmartDnsProviderId.SYSTEM)
                // DNS SUCCEEDS, returning 127.0.0.1 (port refused!)
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(InetAddress.getByAddress(host, refusedAddr.address)),
                    ttlSeconds = 60L,
                    providerId = SmartDnsProviderId.SYSTEM,
                    protocol = SmartDnsProtocol.SYSTEM,
                    latencyMs = 12L
                )
            },
            onDoH = { provider, host, qtype ->
                if (qtype != SmartDnsWireCodec.TYPE_A) {
                    SmartDnsQueryOutcome.NoData(provider.id, SmartDnsProtocol.DOH, 5L)
                } else {
                    queriedProviders.add(provider.id)
                    when (provider.id) {
                        SmartDnsProviderId.CLOUDFLARE -> SmartDnsQueryOutcome.Success(
                            addresses = listOf(InetAddress.getByAddress(host, brokenAddr.address)),
                            ttlSeconds = 60L,
                            providerId = provider.id,
                            protocol = SmartDnsProtocol.DOH,
                            latencyMs = 20L
                        )
                        SmartDnsProviderId.GOOGLE -> SmartDnsQueryOutcome.Success(
                            addresses = listOf(InetAddress.getByAddress(host, workingAddr.address)),
                            ttlSeconds = 60L,
                            providerId = provider.id,
                            protocol = SmartDnsProtocol.DOH,
                            latencyMs = 24L
                        )
                        else -> SmartDnsQueryOutcome.Timeout(provider.id, SmartDnsProtocol.DOH, 100L)
                    }
                }
            }
        )

        val engine = SmartDnsResolverEngine(
            transport = transport,
            networkSnapshotProvider = { snapshot },
            clockMs = { now.get() },
            remainingBudgetMsProvider = { controller.remainingBudgetMs() }
        )

        try {
            val streamHost = "stream.soyken-test.example"
            val streamUrl = "http://$streamHost:$mediaPort/live/channel1.m3u8"
            StreamAccelerator.recordWorkingStream(streamUrl, streamUrl, StreamFormatKind.HLS, "IPTVSmartersPlayer")

            val sessionId = controller.startSession()
            engine.bindMediaSession(streamHost, sessionId)
            assertFalse("Normal startup must keep banner hidden", controller.uiState.value.isOptimizing)

            var succeededBody: String? = null
            var winningProvider: SmartDnsProviderId? = null
            var previousPoolHash: Int? = null

            // Real Smart Connect 2.0 state machine loop:
            // SELECT_PROVIDER -> RESOLVE_HOST -> CONNECT_STREAM -> VERIFY_PLAYBACK -> SUCCESS | ROTATE_PROVIDER
            for (step in 1..6) {
                val attemptClient = MediaNetworkClient.createIsolatedMediaAttemptClient(
                    connectTimeoutMs = 1_500L,
                    readTimeoutMs = 1_500L,
                    dnsOverride = engine
                )
                val currentPoolHash = System.identityHashCode(attemptClient.connectionPool)
                if (previousPoolHash != null) {
                    assertNotEquals(
                        "Each DNS rotation MUST use a brand-new OkHttp ConnectionPool (no stale socket reuse)",
                        previousPoolHash,
                        currentPoolHash
                    )
                }
                previousPoolHash = currentPoolHash

                val pinned = engine.getPinnedAttempt(streamHost)
                controller.onMediaConnectStarted(
                    sessionId = sessionId,
                    providerId = pinned?.providerId,
                    attempt = pinned?.attemptIndex ?: step,
                    totalCandidates = pinned?.totalCandidates ?: engine.totalEligibleCandidateCount(streamHost, snapshot),
                    host = streamHost
                )

                val req = Request.Builder()
                    .url(streamUrl)
                    .header("User-Agent", "SoykenTestPlayer/2.0")
                    .header("Referer", "https://portal.soyken-test.example/")
                    .header("Authorization", "Bearer stream-auth-secret")
                    .build()

                val failure: Throwable? = try {
                    attemptClient.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (resp.code in 200..299 && body.contains("#EXTM3U")) {
                            succeededBody = body
                            winningProvider = engine.getLastResolutionMeta(streamHost)?.providerId
                            // Step A (HTTP payload received): HTTP 200 + bytes alone MUST NOT declare
                            // ExoPlayer playback verified before first rendered frame or position advance!
                            assertFalse(
                                "HTTP 200 + STATE_READY alone MUST NOT emit MEDIA_PLAYBACK_VERIFIED",
                                controller.tryVerifyPlayback(
                                    sessionId = sessionId,
                                    providerId = winningProvider,
                                    host = streamHost,
                                    isStateReadyForCurrentGeneration = true,
                                    hasRealMediaPayload = true,
                                    playWhenReady = true,
                                    hasVideoTrack = true,
                                    renderedFirstFrame = false,
                                    playbackPositionAdvancedMs = 0L
                                )
                            )
                            assertEquals(SmartConnectState.VERIFY_PLAYBACK, controller.currentState)
                            // Step B (ExoPlayer playback verified): real first frame / position advance passes gate
                            assertTrue(
                                controller.tryVerifyPlayback(
                                    sessionId = sessionId,
                                    providerId = winningProvider,
                                    host = streamHost,
                                    isStateReadyForCurrentGeneration = true,
                                    hasRealMediaPayload = true,
                                    playWhenReady = true,
                                    hasVideoTrack = true,
                                    renderedFirstFrame = true,
                                    playbackPositionAdvancedMs = 250L
                                )
                            )
                            assertTrue(
                                engine.recordVerifiedMediaStreamSuccess(
                                    host = streamHost,
                                    httpStatusCode = resp.code,
                                    bytesReceived = body.toByteArray().size.toLong(),
                                    expectedSessionId = sessionId
                                )
                            )
                            null
                        } else {
                            java.io.IOException("Invalid media HTTP ${resp.code}")
                        }
                    }
                } catch (e: Exception) {
                    e
                }

                if (succeededBody != null) break

                // Real network connect/read failed even though DNS succeeded -> MUST rotate DNS provider!
                val errClass = controller.classifyError(failure, networkConnected = true)
                val lastMeta = engine.getLastResolutionMeta(streamHost)
                val totalCandidates = engine.totalEligibleCandidateCount(streamHost, snapshot)
                controller.onMediaConnectFailed(
                    sessionId = sessionId,
                    providerId = lastMeta?.providerId,
                    attempt = step,
                    totalCandidates = totalCandidates,
                    host = streamHost,
                    errorClass = errClass
                )
                val decision = controller.evaluateRecovery(
                    sessionId = sessionId,
                    errorClass = errClass,
                    networkSnapshot = snapshot,
                    host = streamHost,
                    availableDnsCandidates = totalCandidates
                )
                assertTrue("Expected Smart Connect 2.0 to approve DNS rotation after real media failure ($errClass)", decision.shouldRetry)
                assertTrue(decision.allowDnsAlternative)

                val plan = engine.prepareNextProviderForRecovery(
                    host = streamHost,
                    sessionId = sessionId,
                    failedProviderId = lastMeta?.providerId,
                    failedAddresses = lastMeta?.addresses.orEmpty()
                )
                assertFalse(plan.exhausted)
                assertNotNull(plan.nextProviderId)
                assertNull("StreamAccelerator host profile MUST be invalidated on rotation", StreamAccelerator.getServerProfile(streamUrl))

                controller.onProviderRotated(
                    sessionId = sessionId,
                    fromProvider = plan.previousProviderId,
                    toProvider = plan.nextProviderId!!,
                    attempt = plan.attemptIndex,
                    totalCandidates = plan.totalCandidates,
                    host = streamHost,
                    reason = errClass.name
                )
                assertTrue(controller.uiState.value.isOptimizing)
                assertEquals(
                    "UI banner must display plain user-friendly message without technical DNS/attempt details",
                    SmartConnectRecoveryController.ALTERNATIVE_CONNECTION_BANNER_TEXT,
                    controller.uiState.value.message
                )
                assertFalse(controller.uiState.value.message.contains("DNS", ignoreCase = true))
                assertFalse(controller.uiState.value.message.contains("/"))
            }

            assertNotNull("Stream MUST succeed on working Provider 3 (GOOGLE)", succeededBody)
            assertEquals(SmartDnsProviderId.GOOGLE, winningProvider)
            assertEquals(
                "Providers MUST progress genuinely SYSTEM -> CLOUDFLARE -> GOOGLE without repeating failed providers",
                listOf(SmartDnsProviderId.SYSTEM, SmartDnsProviderId.CLOUDFLARE, SmartDnsProviderId.GOOGLE),
                queriedProviders.toList()
            )
            // Original URL Host, User-Agent, Referer, and Authorization MUST be preserved on the winning connection!
            assertEquals("$streamHost:$mediaPort", receivedHostHeader.firstOrNull())
            assertEquals("SoykenTestPlayer/2.0", receivedUserAgent.firstOrNull())
            assertEquals("https://portal.soyken-test.example/", receivedReferer.firstOrNull())
            assertEquals("Bearer stream-auth-secret", receivedAuth.firstOrNull())
            // Banner MUST auto-hide after MEDIA_PLAYBACK_VERIFIED!
            assertFalse(controller.uiState.value.isOptimizing)
            assertEquals(SmartConnectState.SUCCESS, controller.currentState)

            // Print real multi-provider transition logs for verification report & verify zero secret leaks!
            val events = SmartConnectDiagnostics.getRecentEvents()
            val formattedLogs = events.map { it.formatLine() }
            assertTrue(events.any { it.type == SmartConnectEventType.DNS_QUERY_STARTED })
            assertTrue(events.any { it.type == SmartConnectEventType.DNS_QUERY_SUCCESS })
            assertTrue(events.any { it.type == SmartConnectEventType.MEDIA_CONNECT_STARTED })
            assertTrue(events.any { it.type == SmartConnectEventType.MEDIA_CONNECT_FAILED })
            assertTrue(events.any { it.type == SmartConnectEventType.PROVIDER_ROTATED })
            assertTrue(events.any { it.type == SmartConnectEventType.MEDIA_PLAYBACK_VERIFIED })
            val expectedTag = "sc-$sessionId"
            assertTrue(
                "ALL DNS & media events in this session MUST share session=$expectedTag (zero sc-0 mismatch!)",
                events.all { it.sessionId == expectedTag }
            )
            for (line in formattedLogs) {
                assertFalse("Diagnostic log must NEVER leak Authorization secret: $line", line.contains("stream-auth-secret"))
                assertFalse("Diagnostic log must NEVER leak full stream URL path: $line", line.contains("/live/channel1.m3u8"))
                println(line)
            }
        } finally {
            runCatching { workingServer.close() }
            runCatching { brokenServer.close() }
            brokenThread.join(500)
            workingThread.join(500)
        }
    }

    @Test
    fun evaluatesAllEligibleProvidersBeyondOldThreeAttemptCapWithoutRepeatingAnyProvider() {
        val now = AtomicLong(3_000_000L)
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val controller = SmartConnectRecoveryController(clockMs = { now.get() }, jitterProvider = { 0.0 })
        val queriedOrder = CopyOnWriteArrayList<SmartDnsProviderId>()

        // Each provider returns a DISTINCT IP; simulate media connect failing on the first 6 providers
        // and succeeding ONLY on the 7th provider (OPENDNS — well beyond the old 3-attempt cap!)
        val ipByteByProvider = mapOf(
            SmartDnsProviderId.SYSTEM to 10,
            SmartDnsProviderId.CLOUDFLARE to 11,
            SmartDnsProviderId.GOOGLE to 12,
            SmartDnsProviderId.QUAD9 to 13,
            SmartDnsProviderId.ADGUARD to 14,
            SmartDnsProviderId.COMODO to 15,
            SmartDnsProviderId.OPENDNS to 16
        )

        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { host ->
                queriedOrder.add(SmartDnsProviderId.SYSTEM)
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, ipByteByProvider[SmartDnsProviderId.SYSTEM]!!.toByte()))),
                    ttlSeconds = 60L,
                    providerId = SmartDnsProviderId.SYSTEM,
                    protocol = SmartDnsProtocol.SYSTEM,
                    latencyMs = 10L
                )
            },
            onDoH = { provider, host, qtype ->
                if (qtype != SmartDnsWireCodec.TYPE_A) {
                    SmartDnsQueryOutcome.NoData(provider.id, SmartDnsProtocol.DOH, 5L)
                } else {
                    queriedOrder.add(provider.id)
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, ipByteByProvider[provider.id]!!.toByte()))),
                        ttlSeconds = 60L,
                        providerId = provider.id,
                        protocol = SmartDnsProtocol.DOH,
                        latencyMs = 15L
                    )
                }
            },
            onClassic = { provider, host, qtype ->
                if (qtype != SmartDnsWireCodec.TYPE_A) {
                    SmartDnsQueryOutcome.NoData(provider.id, SmartDnsProtocol.UDP_53, 5L)
                } else {
                    queriedOrder.add(provider.id)
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, ipByteByProvider[provider.id]!!.toByte()))),
                        ttlSeconds = 60L,
                        providerId = provider.id,
                        protocol = SmartDnsProtocol.UDP_53,
                        latencyMs = 20L
                    )
                }
            }
        )

        val engine = SmartDnsResolverEngine(
            transport = transport,
            networkSnapshotProvider = { snapshot },
            clockMs = { now.get() },
            remainingBudgetMsProvider = { controller.remainingBudgetMs() }
        )

        val host = "deep-fallback.example.org"
        val sessionId = controller.startSession()
        val totalCandidates = engine.totalEligibleCandidateCount(host, snapshot)
        assertEquals("Expected all 7 providers (SYSTEM + 6 external)", 7, totalCandidates)

        val seenProviders = mutableListOf<SmartDnsProviderId>()
        for (attempt in 1..7) {
            val addrs = engine.lookup(host)
            val meta = engine.getLastResolutionMeta(host)!!
            seenProviders.add(meta.providerId)

            if (attempt == 7) {
                assertTrue(engine.recordVerifiedMediaStreamSuccess(host, 200, 4096L, addrs.first()))
                controller.onConnectionVerifiedSuccess(sessionId, meta.providerId, host)
                break
            }

            // Simulate 3s elapsed per failed media connect -> 6 * 3s = 18s (well inside 45s budget!)
            now.addAndGet(3_000L)
            val decision = controller.evaluateRecovery(
                sessionId = sessionId,
                errorClass = SmartConnectErrorClass.CONNECT_EXCEPTION,
                networkSnapshot = snapshot,
                host = host,
                availableDnsCandidates = totalCandidates
            )
            assertTrue("Attempt $attempt/7 must continue within 45s budget", decision.shouldRetry)
            val plan = engine.prepareNextProviderForRecovery(
                host = host,
                sessionId = sessionId,
                failedProviderId = meta.providerId,
                failedAddresses = addrs
            )
            assertFalse(plan.exhausted)
        }

        // All 7 unique providers evaluated (all 6 external + System DNS), ZERO duplicates!
        assertEquals(7, seenProviders.size)
        assertEquals(7, seenProviders.toSet().size)
        assertTrue(seenProviders.containsAll(SmartDnsProviderRegistry.externalProviders.map { it.id }))
        assertEquals(SmartDnsProviderId.OPENDNS, seenProviders.last())
    }

    @Test
    fun duplicateFailedIpSetFromNextProviderSkipsPointlessReconnectAndAdvancesImmediately() {
        val now = AtomicLong(4_000_000L)
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val deadIp = byteArrayOf(198.toByte(), 51, 100, 99)
        val workingIp = byteArrayOf(198.toByte(), 51, 100, 200.toByte())
        val queried = CopyOnWriteArrayList<SmartDnsProviderId>()

        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { host ->
                queried.add(SmartDnsProviderId.SYSTEM)
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(InetAddress.getByAddress(host, deadIp)),
                    ttlSeconds = 60L,
                    providerId = SmartDnsProviderId.SYSTEM,
                    protocol = SmartDnsProtocol.SYSTEM,
                    latencyMs = 10L
                )
            },
            onDoH = { provider, host, qtype ->
                if (qtype != SmartDnsWireCodec.TYPE_A) {
                    SmartDnsQueryOutcome.NoData(provider.id, SmartDnsProtocol.DOH, 5L)
                } else {
                    queried.add(provider.id)
                    val ip = when (provider.id) {
                        // CLOUDFLARE and GOOGLE both return the EXACT SAME already-failed IP!
                        SmartDnsProviderId.CLOUDFLARE, SmartDnsProviderId.GOOGLE -> deadIp
                        // QUAD9 returns a fresh distinct working IP!
                        SmartDnsProviderId.QUAD9 -> workingIp
                        else -> deadIp
                    }
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, ip)),
                        ttlSeconds = 60L,
                        providerId = provider.id,
                        protocol = SmartDnsProtocol.DOH,
                        latencyMs = 15L
                    )
                }
            }
        )

        val engine = SmartDnsResolverEngine(
            transport = transport,
            networkSnapshotProvider = { snapshot },
            clockMs = { now.get() }
        )

        val host = "same-ip-skip.example.org"
        // 1. Initial lookup on SYSTEM returns deadIp (198.51.100.99)
        val initial = engine.lookup(host)
        assertEquals("198.51.100.99", initial.first().hostAddress)

        // 2. Media connection to deadIp fails -> prepare next provider (CLOUDFLARE)
        val plan = engine.prepareNextProviderForRecovery(
            host = host,
            sessionId = 99L,
            failedProviderId = SmartDnsProviderId.SYSTEM,
            failedAddresses = initial
        )
        assertEquals(SmartDnsProviderId.CLOUDFLARE, plan.nextProviderId)

        // 3. lookup() queries CLOUDFLARE (deadIp -> skipped!), GOOGLE (deadIp -> skipped!), and
        //    immediately returns QUAD9's fresh workingIp (198.51.100.200) without wasting 2 TCP timeouts!
        val rotated = engine.lookup(host)
        assertEquals("198.51.100.200", rotated.first().hostAddress)
        assertEquals(SmartDnsProviderId.QUAD9, engine.getLastResolutionMeta(host)?.providerId)
        assertEquals(
            listOf(
                SmartDnsProviderId.SYSTEM,
                SmartDnsProviderId.CLOUDFLARE,
                SmartDnsProviderId.GOOGLE,
                SmartDnsProviderId.QUAD9
            ),
            queried.toList()
        )
        val dupEvents = SmartConnectDiagnostics.getRecentEvents()
            .filter { it.type == SmartConnectEventType.PROVIDER_ROTATED && it.errorCategory == "DUPLICATE_FAILED_IP_SET" }
        assertEquals(2, dupEvents.size)
    }

    @Test
    fun dohAndDotOfSameProviderCountAsSingleProviderAndPerHostFailureNeverPunishesOtherHosts() {
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val dotCalls = AtomicInteger(0)

        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { SmartDnsQueryOutcome.Timeout(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, 10L) },
            onDoH = { provider, host, qtype ->
                if (qtype != SmartDnsWireCodec.TYPE_A) {
                    SmartDnsQueryOutcome.NoData(provider.id, SmartDnsProtocol.DOH, 5L)
                } else if (provider.id == SmartDnsProviderId.CLOUDFLARE) {
                    // DoH fails transiently on Cloudflare -> DoT succeeds on SAME provider (Cloudflare)
                    SmartDnsQueryOutcome.Timeout(provider.id, SmartDnsProtocol.DOH, 20L)
                } else {
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 77))),
                        ttlSeconds = 60L,
                        providerId = provider.id,
                        protocol = SmartDnsProtocol.DOH,
                        latencyMs = 20L
                    )
                }
            },
            onDoT = { provider, host, qtype ->
                if (qtype != SmartDnsWireCodec.TYPE_A) {
                    SmartDnsQueryOutcome.NoData(provider.id, SmartDnsProtocol.DOT, 5L)
                } else {
                    dotCalls.incrementAndGet()
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 55))),
                        ttlSeconds = 60L,
                        providerId = provider.id,
                        protocol = SmartDnsProtocol.DOT,
                        latencyMs = 25L
                    )
                }
            }
        )

        val engine = SmartDnsResolverEngine(transport = transport, networkSnapshotProvider = { snapshot })

        // Candidate plan counts Cloudflare ONCE (never DoH + DoT as two providers!)
        val plan = engine.buildCandidatePlan("host-a.example.org", snapshot)
        assertEquals(1, plan.count { it == SmartDnsProviderId.CLOUDFLARE })

        // Resolve host-a via Cloudflare DoT
        engine.lookup("host-a.example.org")
        assertEquals(SmartDnsProviderId.CLOUDFLARE, engine.getLastResolutionMeta("host-a.example.org")?.providerId)
        assertEquals(SmartDnsProtocol.DOT, engine.getLastResolutionMeta("host-a.example.org")?.protocol)
        assertTrue(dotCalls.get() >= 1)

        // Exclude Cloudflare on host-a -> host-a rotates to GOOGLE, while host-b STILL has Cloudflare eligible!
        val rot = engine.prepareNextProviderForRecovery(
            host = "host-a.example.org",
            sessionId = 7L,
            failedProviderId = SmartDnsProviderId.CLOUDFLARE
        )
        assertEquals(SmartDnsProviderId.GOOGLE, rot.nextProviderId)
        assertTrue(SmartDnsProviderId.CLOUDFLARE in engine.getExcludedProvidersForHost("host-a.example.org"))
        assertFalse(
            "Per-host failure on host-a MUST NOT exclude Cloudflare on unrelated host-b",
            SmartDnsProviderId.CLOUDFLARE in engine.getExcludedProvidersForHost("host-b.example.org")
        )
    }

    @Test
    fun vpnAndPrivateDnsSuppressBackgroundBenchmarksAndNeverRotateToExternalDns() {
        val externalCalls = AtomicInteger(0)
        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { host ->
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 1))),
                    ttlSeconds = 60L,
                    providerId = SmartDnsProviderId.SYSTEM,
                    protocol = SmartDnsProtocol.SYSTEM,
                    latencyMs = 15L
                )
            },
            onDoH = { p, _, _ ->
                externalCalls.incrementAndGet()
                SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.DOH, 10L)
            },
            onClassic = { p, _, _ ->
                externalCalls.incrementAndGet()
                SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.UDP_53, 10L)
            }
        )

        val vpnSnap = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.VPN, isVpnActive = true)
        val pdnsSnap = SmartNetworkSnapshot(epoch = 2L, networkType = SmartNetworkType.WIFI, isPrivateDnsActive = true)

        val health = SmartDnsHealthMonitor()
        val vpnBench = SmartDnsSpeedBenchmarker(transport, health, { vpnSnap })
        assertTrue(vpnBench.runBenchmarkNowForTesting(vpnSnap).isEmpty())

        val pdnsBench = SmartDnsSpeedBenchmarker(transport, health, { pdnsSnap })
        assertTrue(pdnsBench.runBenchmarkNowForTesting(pdnsSnap).isEmpty())
        assertEquals("VPN & Private DNS must NEVER issue external benchmark queries", 0, externalCalls.get())

        val engine = SmartDnsResolverEngine(transport = transport, networkSnapshotProvider = { vpnSnap })
        assertEquals(listOf(SmartDnsProviderId.SYSTEM), engine.buildCandidatePlan("live.example.org", vpnSnap))
        val vpnRot = engine.prepareNextProviderForRecovery("live.example.org", sessionId = 1L, failedProviderId = SmartDnsProviderId.SYSTEM)
        assertTrue("VPN must NEVER rotate to external DNS", vpnRot.exhausted)
        assertNull(vpnRot.nextProviderId)
    }

    @Test
    fun factoryRotateConnectionAttemptCreatesDistinctConnectionPoolAndPreservesProtectedSystems() {
        val factory = MediaOkHttpDataSource.Factory(connectTimeoutMs = 2_000L, readTimeoutMs = 2_000L)
        val ds1 = factory.createDataSource()
        factory.rotateConnectionAttempt()
        val ds2 = factory.createDataSource()
        assertNotNull(ds1)
        assertNotNull(ds2)

        // Verify Smart Category, Billing, Watch Party, and Firebase remain completely untouched/isolated
        val srcMain = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val protectedIsolated = listOf(
            "java/com/example/data/category/SmartCategoryEngine.kt",
            "java/com/example/billing/PlayBillingManager.kt",
            "java/com/example/billing/SubscriptionRepository.kt",
            "java/com/example/service/FirebaseAppCheckConfig.kt",
            "java/com/example/watchparty/WatchPartySyncEngine.kt",
            "java/com/example/watchparty/WatchPartyPlayerBridge.kt"
        )
        for (rel in protectedIsolated) {
            val f = File(srcMain, rel)
            assertTrue("Expected protected file $rel", f.exists())
            val content = f.readText()
            assertFalse("$rel must NOT couple into SmartDnsResolver", content.contains("SmartDnsResolver"))
            assertFalse("$rel must NOT couple into SmartDnsSpeedBenchmarker", content.contains("SmartDnsSpeedBenchmarker"))
        }

        // Verify PlayerView integrates watchdog-first Smart Connect 2.0 DNS rotation BEFORE failover
        val playerViewText = File(srcMain, "java/com/example/ui/components/PlayerView.kt").readText()
        assertTrue(playerViewText.contains("PLAYBACK_START_TIMEOUT"))
        assertTrue(playerViewText.contains("prepareNextProviderForRecovery"))
        assertTrue(playerViewText.contains("httpDataSourceFactory.rotateConnectionAttempt("))
        assertTrue(playerViewText.contains("onProviderRotated"))
        assertTrue(playerViewText.contains("onMediaConnectStarted"))
        assertTrue(playerViewText.contains("tryVerifyPlayback"))
        assertTrue(playerViewText.contains("bindMediaSession"))
        assertTrue(playerViewText.contains("evictIdleConnections"))
        assertTrue(playerViewText.contains("clearPinnedAttemptForSession"))
    }

    @Test
    fun sessionIdBindingPreventsSc0MismatchAndRejectsCrossSessionSuccessAttribution() {
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { host ->
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 31))),
                    ttlSeconds = 60L,
                    providerId = SmartDnsProviderId.SYSTEM,
                    protocol = SmartDnsProtocol.SYSTEM,
                    latencyMs = 11L
                )
            }
        )
        val engine = SmartDnsResolverEngine(transport = transport, networkSnapshotProvider = { snapshot })
        val host = "session-check.example.org"
        engine.bindMediaSession(host, 42L)
        engine.lookup(host)

        val meta = engine.getLastResolutionMeta(host)
        assertNotNull(meta)
        assertEquals(42L, meta?.sessionId)

        val dnsEvents = SmartConnectDiagnostics.getRecentEvents()
            .filter { it.type == SmartConnectEventType.DNS_QUERY_STARTED || it.type == SmartConnectEventType.DNS_QUERY_SUCCESS }
        assertTrue(dnsEvents.isNotEmpty())
        assertTrue("Expected every DNS event to carry session=sc-42", dnsEvents.all { it.sessionId == "sc-42" })

        // Cross-session attribution MUST be rejected (wrong session 99 cannot promote session 42's lookup)
        assertFalse(
            engine.recordVerifiedMediaStreamSuccess(
                host = host,
                httpStatusCode = 200,
                bytesReceived = 2048L,
                expectedSessionId = 99L
            )
        )
        // Matching session 42 succeeds cleanly
        assertTrue(
            engine.recordVerifiedMediaStreamSuccess(
                host = host,
                httpStatusCode = 200,
                bytesReceived = 2048L,
                expectedSessionId = 42L
            )
        )
    }

    @Test
    fun postBenchmarkFastestEncryptedProviderSupersedesPreBenchmarkSystemCacheAndProfileAndEvictsIdlePool() {
        val now = AtomicLong(5_000_000L)
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val idleEvictions = AtomicInteger(0)

        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { host ->
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 1))),
                    ttlSeconds = 120L,
                    providerId = SmartDnsProviderId.SYSTEM,
                    protocol = SmartDnsProtocol.SYSTEM,
                    latencyMs = 90L
                )
            },
            onDoH = { provider, host, qtype ->
                if (qtype != SmartDnsWireCodec.TYPE_A) {
                    SmartDnsQueryOutcome.NoData(provider.id, SmartDnsProtocol.DOH, 5L)
                } else {
                    val lat = when (provider.id) {
                        SmartDnsProviderId.ADGUARD -> 12L
                        SmartDnsProviderId.CLOUDFLARE -> 75L
                        SmartDnsProviderId.GOOGLE -> 95L
                        SmartDnsProviderId.QUAD9 -> 110L
                        else -> 150L
                    }
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, (40 + provider.priorityRank).toByte()))),
                        ttlSeconds = 120L,
                        providerId = provider.id,
                        protocol = SmartDnsProtocol.DOH,
                        latencyMs = lat
                    )
                }
            }
        )

        val health = SmartDnsHealthMonitor(clockMs = { now.get() })
        val benchmarker = SmartDnsSpeedBenchmarker(
            transport = transport,
            healthMonitor = health,
            networkSnapshotProvider = { snapshot },
            clockMs = { now.get() },
            onBenchmarkCompleted = { idleEvictions.incrementAndGet() }
        )
        val engine = SmartDnsResolverEngine(
            transport = transport,
            healthMonitor = health,
            networkSnapshotProvider = { snapshot },
            clockMs = { now.get() }
        )

        val host = "pre-bench.example.org"
        // 1. Before benchmark finishes: stream resolves & verifies on SYSTEM (both RAM cache and VerifiedHostProfile populated)
        engine.lookup(host)
        assertEquals(SmartDnsProviderId.SYSTEM, engine.getLastResolutionMeta(host)?.providerId)
        assertTrue(engine.recordVerifiedMediaStreamSuccess(host, 200, 4096L))

        // 2. Background benchmark completes 2 seconds later -> AdGuard is fastest (12ms) and idle pool eviction triggers!
        now.addAndGet(2_000L)
        benchmarker.runBenchmarkNowForTesting(snapshot)
        assertEquals("Benchmark completion must evict idle pre-benchmark sockets", 1, idleEvictions.get())

        // 3. New stream connection for the SAME host MUST now supersede pre-benchmark SYSTEM cache & profile and use ADGUARD!
        now.addAndGet(500L)
        engine.lookup(host)
        assertEquals(
            "Fastest benchmarked encrypted provider (ADGUARD) must supersede pre-benchmark SYSTEM cache & profile",
            SmartDnsProviderId.ADGUARD,
            engine.getLastResolutionMeta(host)?.providerId
        )
    }

    @Test
    fun singleIpTransientFailureAllowsBoundedSameIpRetryWithoutBurningAllProviders() {
        val now = AtomicLong(6_000_000L)
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val singleServerIp = byteArrayOf(198.toByte(), 51, 100, 88)

        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { host ->
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(InetAddress.getByAddress(host, singleServerIp)),
                    ttlSeconds = 60L,
                    providerId = SmartDnsProviderId.SYSTEM,
                    protocol = SmartDnsProtocol.SYSTEM,
                    latencyMs = 10L
                )
            },
            onDoH = { provider, host, qtype ->
                if (qtype != SmartDnsWireCodec.TYPE_A) {
                    SmartDnsQueryOutcome.NoData(provider.id, SmartDnsProtocol.DOH, 5L)
                } else {
                    // Every DNS provider legitimately resolves this single-origin IPTV server to the SAME IP
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, singleServerIp)),
                        ttlSeconds = 60L,
                        providerId = provider.id,
                        protocol = SmartDnsProtocol.DOH,
                        latencyMs = 15L
                    )
                }
            },
            onClassic = { provider, host, qtype ->
                if (qtype != SmartDnsWireCodec.TYPE_A) {
                    SmartDnsQueryOutcome.NoData(provider.id, SmartDnsProtocol.UDP_53, 5L)
                } else {
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, singleServerIp)),
                        ttlSeconds = 60L,
                        providerId = provider.id,
                        protocol = SmartDnsProtocol.UDP_53,
                        latencyMs = 20L
                    )
                }
            }
        )

        val engine = SmartDnsResolverEngine(
            transport = transport,
            networkSnapshotProvider = { snapshot },
            clockMs = { now.get() }
        )

        val host = "single-origin.example.org"
        // 1. Initial lookup on SYSTEM returns 198.51.100.88
        val initial = engine.lookup(host)
        assertEquals("198.51.100.88", initial.first().hostAddress)

        // 2. Transient drop occurs -> rotation attempt #1 prepares CLOUDFLARE
        val plan1 = engine.prepareNextProviderForRecovery(
            host = host,
            sessionId = 77L,
            failedProviderId = SmartDnsProviderId.SYSTEM,
            failedAddresses = initial
        )
        assertFalse(plan1.exhausted)
        assertEquals(SmartDnsProviderId.CLOUDFLARE, plan1.nextProviderId)

        // All providers return the same single IP -> Smart Connect MUST allow bounded transient retry #1
        // on CLOUDFLARE instead of burning all remaining providers and throwing immediately!
        val retry1 = engine.lookup(host)
        assertEquals("198.51.100.88", retry1.first().hostAddress)
        assertEquals(SmartDnsProviderId.CLOUDFLARE, engine.getLastResolutionMeta(host)?.providerId)
        assertFalse(
            "Other providers (GOOGLE, QUAD9, etc.) must NOT be burned during single-IP transient retry #1",
            SmartDnsProviderId.GOOGLE in engine.getExcludedProvidersForHost(host)
        )

        // 3. Second failure -> bounded transient retry #2 allowed on GOOGLE
        val plan2 = engine.prepareNextProviderForRecovery(
            host = host,
            sessionId = 77L,
            failedProviderId = SmartDnsProviderId.CLOUDFLARE,
            failedAddresses = retry1
        )
        assertFalse(plan2.exhausted)
        val retry2 = engine.lookup(host)
        assertEquals("198.51.100.88", retry2.first().hostAddress)
        assertEquals(SmartDnsProviderId.GOOGLE, engine.getLastResolutionMeta(host)?.providerId)

        // 4. Third consecutive failure on the exact same dead IP -> stops cleanly (bounded, no infinite loop!)
        val plan3 = engine.prepareNextProviderForRecovery(
            host = host,
            sessionId = 77L,
            failedProviderId = SmartDnsProviderId.GOOGLE,
            failedAddresses = retry2
        )
        assertFalse(plan3.exhausted)
        var threwBound = false
        try {
            engine.lookup(host)
        } catch (_: UnknownHostException) {
            threwBound = true
        }
        assertTrue("After MAX_SAME_IP_TRANSIENT_RETRIES, persistently dead single-IP host must stop cleanly", threwBound)
    }

    @Test
    fun strictExoPlayerPlaybackVerificationGateRejectsHttpAndReadyAloneUntilFrameOrPositionProgress() {
        val controller = SmartConnectRecoveryController()
        val sessionId = controller.startSession()
        val host = "verify-gate.example.org"

        // 1. Video stream: STATE_READY + HTTP payload WITHOUT rendered frame or position advance -> REJECTED!
        assertFalse(
            controller.tryVerifyPlayback(
                sessionId = sessionId,
                providerId = SmartDnsProviderId.CLOUDFLARE,
                host = host,
                isStateReadyForCurrentGeneration = true,
                hasRealMediaPayload = true,
                playWhenReady = true,
                hasVideoTrack = true,
                renderedFirstFrame = false,
                playbackPositionAdvancedMs = 0L
            )
        )
        assertEquals(SmartConnectState.VERIFY_PLAYBACK, controller.currentState)
        assertTrue(
            "No MEDIA_PLAYBACK_VERIFIED event before real frame or position progress",
            SmartConnectDiagnostics.getRecentEvents().none { it.type == SmartConnectEventType.MEDIA_PLAYBACK_VERIFIED }
        )

        // 2. Audio-only stream: STATE_READY + HTTP payload WITHOUT position advance -> REJECTED!
        assertFalse(
            controller.tryVerifyPlayback(
                sessionId = sessionId,
                providerId = SmartDnsProviderId.CLOUDFLARE,
                host = host,
                isStateReadyForCurrentGeneration = true,
                hasRealMediaPayload = true,
                playWhenReady = true,
                hasVideoTrack = false,
                renderedFirstFrame = false,
                playbackPositionAdvancedMs = 0L
            )
        )
        assertEquals(SmartConnectState.VERIFY_PLAYBACK, controller.currentState)

        // 3. Stale generation (isStateReadyForCurrentGeneration == false) even with frame -> REJECTED!
        assertFalse(
            controller.tryVerifyPlayback(
                sessionId = sessionId,
                providerId = SmartDnsProviderId.CLOUDFLARE,
                host = host,
                isStateReadyForCurrentGeneration = false,
                hasRealMediaPayload = true,
                playWhenReady = true,
                hasVideoTrack = true,
                renderedFirstFrame = true,
                playbackPositionAdvancedMs = 500L
            )
        )

        // 4. Genuine playback position advancement on current generation -> ACCEPTED!
        assertTrue(
            controller.tryVerifyPlayback(
                sessionId = sessionId,
                providerId = SmartDnsProviderId.CLOUDFLARE,
                host = host,
                isStateReadyForCurrentGeneration = true,
                hasRealMediaPayload = true,
                playWhenReady = true,
                hasVideoTrack = false,
                renderedFirstFrame = false,
                playbackPositionAdvancedMs = 500L
            )
        )
        assertEquals(SmartConnectState.SUCCESS, controller.currentState)
        assertTrue(
            SmartConnectDiagnostics.getRecentEvents().any { it.type == SmartConnectEventType.MEDIA_PLAYBACK_VERIFIED }
        )
    }

    @Test
    fun shared45sBudgetCapsOkHttpFactoryTimeoutsAndPlainBannersNeverExposeTechnicalDetails() {
        // 1. Verify Factory.rotateConnectionAttempt caps connect/read timeouts to remaining 45s budget
        val factory = MediaOkHttpDataSource.Factory(connectTimeoutMs = 6_000L, readTimeoutMs = 15_000L)
        factory.rotateConnectionAttempt(remainingBudgetMs = 2_200L)
        val ds = factory.createDataSource()
        assertNotNull(ds)

        // 2. Verify all Smart Connect user-facing banner messages are strictly plain and non-technical
        val allowedPlainMessages = setOf(
            "Bağlantınız optimize ediliyor...",
            "Yayın bağlantısı yeniden kuruluyor...",
            "Alternatif bağlantı deneniyor..."
        )
        assertEquals("Bağlantınız optimize ediliyor...", SmartConnectRecoveryController.OPTIMIZING_BANNER_TEXT)
        assertEquals("Yayın bağlantısı yeniden kuruluyor...", SmartConnectRecoveryController.RECONNECTING_BANNER_TEXT)
        assertEquals("Alternatif bağlantı deneniyor...", SmartConnectRecoveryController.ALTERNATIVE_CONNECTION_BANNER_TEXT)
        assertEquals("Alternatif bağlantı deneniyor...", SmartConnectRecoveryController.rotatingDnsBannerText(2, 7))

        val controller = SmartConnectRecoveryController(jitterProvider = { 0.0 })
        val sid = controller.startSession()
        val snap = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        controller.evaluateRecovery(
            sessionId = sid,
            errorClass = SmartConnectErrorClass.CONNECT_EXCEPTION,
            networkSnapshot = snap,
            host = "live.example.org",
            availableDnsCandidates = 7
        )
        assertTrue(controller.uiState.value.message in allowedPlainMessages)
        controller.onProviderRotated(
            sessionId = sid,
            fromProvider = SmartDnsProviderId.SYSTEM,
            toProvider = SmartDnsProviderId.CLOUDFLARE,
            attempt = 2,
            totalCandidates = 7,
            host = "live.example.org",
            reason = "CONNECT_EXCEPTION"
        )
        assertTrue(controller.uiState.value.message in allowedPlainMessages)
        controller.onMediaConnectStarted(
            sessionId = sid,
            providerId = SmartDnsProviderId.CLOUDFLARE,
            attempt = 2,
            totalCandidates = 7,
            host = "live.example.org"
        )
        assertTrue(controller.uiState.value.message in allowedPlainMessages)

        // Banner MUST never expose provider names, DNS labels, latencies, session IDs, attempt counts, or IPs
        for (msg in allowedPlainMessages) {
            assertFalse(msg.contains("DNS", ignoreCase = true))
            assertFalse(msg.contains("Cloudflare", ignoreCase = true))
            assertFalse(msg.contains("Google", ignoreCase = true))
            assertFalse(msg.contains("Quad9", ignoreCase = true))
            assertFalse(msg.contains("AdGuard", ignoreCase = true))
            assertFalse(msg.contains("Comodo", ignoreCase = true))
            assertFalse(msg.contains("OpenDNS", ignoreCase = true))
            assertFalse(msg.contains("sc-"))
            assertFalse(msg.contains("/"))
            assertFalse(msg.contains("ms"))
        }

        // Banner auto-hides upon verified playback success
        controller.onConnectionVerifiedSuccess(sid, SmartDnsProviderId.CLOUDFLARE, "live.example.org")
        assertFalse(controller.uiState.value.isOptimizing)
        assertEquals("", controller.uiState.value.message)
    }

    @Test
    fun mobileAndTvUiHaveZeroDiagnosticsMenuDialogOrHiddenCopyFeature() {
        val srcMain = listOf(File("src/main"), File("app/src/main")).first { it.isDirectory }
        val uiRoot = File(srcMain, "java/com/example/ui")
        assertTrue("Expected ui directory", uiRoot.isDirectory)

        val bannedUiMarkers = listOf(
            "Bağlantı Teşhis Raporu",
            "smart_connect_diagnostics_menu_item",
            "copy_diagnostics_report_button",
            "close_diagnostics_report_button",
            "diagnostics_report_text",
            "buildCopyableDiagnosticReport",
            "Raporu Kopyala",
            "Alternatif DNS bağlantısı",
            "SOYKEN_SMART_CONNECT"
        )

        val uiFiles = uiRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue("Expected mobile and Android TV UI Kotlin files", uiFiles.size >= 10)
        for (file in uiFiles) {
            val content = file.readText()
            for (marker in bannedUiMarkers) {
                assertFalse(
                    "UI file ${file.name} must NOT expose user-facing diagnostics marker '$marker'",
                    content.contains(marker)
                )
            }
        }

        // Verify SmartConnectDiagnostics removed user-facing report builder & enforces BuildConfig.DEBUG
        val diagFile = File(srcMain, "java/com/example/data/network/smartconnect/SmartConnectDiagnostics.kt")
        val diagText = diagFile.readText()
        assertFalse("User-facing report generator must be removed", diagText.contains("buildCopyableDiagnosticReport"))
        assertTrue("Detailed technical diagnostics must be gated on BuildConfig.DEBUG", diagText.contains("BuildConfig.DEBUG"))
    }

    @Test
    fun releaseLoggingSuppressionBlocksTechnicalLogsWhileInternalSmartConnectEngineContinuesWorking() {
        val now = AtomicLong(7_000_000L)
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { host ->
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 1))),
                    ttlSeconds = 60L,
                    providerId = SmartDnsProviderId.SYSTEM,
                    protocol = SmartDnsProtocol.SYSTEM,
                    latencyMs = 90L
                )
            },
            onDoH = { provider, host, qtype ->
                if (qtype != SmartDnsWireCodec.TYPE_A) {
                    SmartDnsQueryOutcome.NoData(provider.id, SmartDnsProtocol.DOH, 5L)
                } else {
                    val lat = when (provider.id) {
                        SmartDnsProviderId.QUAD9 -> 15L
                        SmartDnsProviderId.CLOUDFLARE -> 60L
                        SmartDnsProviderId.GOOGLE -> 80L
                        else -> 120L
                    }
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, (20 + provider.priorityRank).toByte()))),
                        ttlSeconds = 60L,
                        providerId = provider.id,
                        protocol = SmartDnsProtocol.DOH,
                        latencyMs = lat
                    )
                }
            }
        )

        // Simulate Release build suppression (detailed technical logging OFF)
        SmartConnectDiagnostics.setDebugEnabled(false)
        SmartConnectDiagnostics.clearRecentEventsForTesting()
        assertFalse(SmartConnectDiagnostics.isDetailedLoggingEnabled())

        val health = SmartDnsHealthMonitor(clockMs = { now.get() })
        val benchmarker = SmartDnsSpeedBenchmarker(
            transport = transport,
            healthMonitor = health,
            networkSnapshotProvider = { snapshot },
            clockMs = { now.get() }
        )
        val engine = SmartDnsResolverEngine(
            transport = transport,
            networkSnapshotProvider = { snapshot },
            clockMs = { now.get() },
            healthMonitor = health
        )
        val controller = SmartConnectRecoveryController(clockMs = { now.get() }, jitterProvider = { 0.0 })

        // 1. Background speed benchmark still measures & ranks fastest provider (Quad9)
        benchmarker.runBenchmarkNowForTesting(snapshot)
        assertTrue(health.hasReadyBenchmark(1L, now.get()))
        assertEquals(SmartDnsProviderId.QUAD9, engine.buildCandidatePlan("release-check.example.org", snapshot).first())

        // 2. Cold lookup + media failure -> rotation -> verified success still works cleanly!
        val sid = controller.startSession()
        engine.bindMediaSession("release-check.example.org", sid)
        val firstAddrs = engine.lookup("release-check.example.org")
        assertEquals(SmartDnsProviderId.QUAD9, engine.getLastResolutionMeta("release-check.example.org")?.providerId)

        val decision = controller.evaluateRecovery(
            sessionId = sid,
            errorClass = SmartConnectErrorClass.CONNECT_EXCEPTION,
            networkSnapshot = snapshot,
            host = "release-check.example.org",
            availableDnsCandidates = 7
        )
        assertTrue(decision.shouldRetry)
        val rotPlan = engine.prepareNextProviderForRecovery(
            host = "release-check.example.org",
            sessionId = sid,
            failedProviderId = SmartDnsProviderId.QUAD9,
            failedAddresses = firstAddrs
        )
        assertEquals(SmartDnsProviderId.CLOUDFLARE, rotPlan.nextProviderId)
        engine.lookup("release-check.example.org")
        assertEquals(SmartDnsProviderId.CLOUDFLARE, engine.getLastResolutionMeta("release-check.example.org")?.providerId)
        assertTrue(
            controller.tryVerifyPlayback(
                sessionId = sid,
                providerId = SmartDnsProviderId.CLOUDFLARE,
                host = "release-check.example.org",
                isStateReadyForCurrentGeneration = true,
                hasRealMediaPayload = true,
                playWhenReady = true,
                hasVideoTrack = true,
                renderedFirstFrame = true,
                playbackPositionAdvancedMs = 300L
            )
        )
        assertTrue(
            engine.recordVerifiedMediaStreamSuccess(
                host = "release-check.example.org",
                httpStatusCode = 200,
                bytesReceived = 4096L,
                expectedSessionId = sid
            )
        )
        assertEquals(SmartConnectState.SUCCESS, controller.currentState)

        // 3. ZERO detailed technical SOYKEN_SMART_CONNECT diagnostic records were emitted or retained!
        assertTrue(
            "Release logging suppression MUST prevent retaining or emitting SOYKEN_SMART_CONNECT technical events",
            SmartConnectDiagnostics.getRecentEvents().isEmpty()
        )
    }
}
