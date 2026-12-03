package com.example

import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import android.net.Uri
import com.example.data.network.MediaNetworkClient
import com.example.data.network.smartconnect.IpFamilyPreference
import com.example.data.network.smartconnect.SmartConnectDiagnostics
import com.example.data.network.smartconnect.SmartConnectErrorClass
import com.example.data.network.smartconnect.SmartConnectRecoveryController
import com.example.data.network.smartconnect.SmartDnsProtocol
import com.example.data.network.smartconnect.SmartDnsProviderId
import com.example.data.network.smartconnect.SmartDnsQueryOutcome
import com.example.data.network.smartconnect.SmartDnsResolverEngine
import com.example.data.network.smartconnect.SmartDnsWireCodec
import com.example.data.network.smartconnect.SmartNetworkMonitor
import com.example.data.network.smartconnect.SmartNetworkSnapshot
import com.example.data.network.smartconnect.SmartNetworkType
import okhttp3.Cookie
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ConnectException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLHandshakeException

class SmartConnectNetworkAndSecurityTest {

    @After
    fun tearDown() {
        MediaNetworkClient.resetToSystemDns()
        SmartNetworkMonitor.resetForTesting()
    }

    @Test
    fun existingAndNewlyCreatedMediaClientsBothUseResolverRegisteredViaSetDnsResolver() {
        // Create an OkHttpClient BEFORE registering the custom resolver
        val preExistingClient = MediaNetworkClient.createHttpClient()
        val hits = AtomicInteger(0)
        val expected = InetAddress.getByAddress("live.example.org", byteArrayOf(198.toByte(), 51, 100, 71))

        MediaNetworkClient.setDnsResolver(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                hits.incrementAndGet()
                return listOf(expected)
            }
        })

        val newlyCreatedClient = MediaNetworkClient.createHttpClient()

        assertEquals(listOf(expected), preExistingClient.dns.lookup("live.example.org"))
        assertEquals(listOf(expected), newlyCreatedClient.dns.lookup("live.example.org"))
        assertEquals(2, hits.get())
    }

    @Test
    fun dualStackIpv6RouteFallbackAndNat64CompatibilityPreserveSniHostname() {
        val v6 = InetAddress.getByAddress("media.example.org", InetAddress.getByName("2001:db8::10").address)
        val v4 = InetAddress.getByAddress("media.example.org", byteArrayOf(198.toByte(), 51, 100, 10))

        // Dual-stack network with verified IPv6 NoRouteToHostException -> controlled IPv4 preference
        val dualStack = SmartNetworkSnapshot(epoch = 1L, hasIpv4 = true, hasIpv6 = true)
        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = {
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(v6, v4),
                    ttlSeconds = 60L,
                    providerId = SmartDnsProviderId.SYSTEM,
                    protocol = SmartDnsProtocol.SYSTEM,
                    latencyMs = 10L
                )
            }
        )
        val engine = SmartDnsResolverEngine(transport = transport, networkSnapshotProvider = { dualStack })
        val initial = engine.lookup("media.example.org")
        assertTrue(initial.first() is Inet6Address)
        assertEquals("media.example.org", initial.first().hostName)

        // Simulate verified IPv6 route failure
        engine.recordRealMediaConnectionResult(
            host = "media.example.org",
            connectedAddress = v6,
            tcpSucceeded = false,
            tlsAttempted = false,
            tlsSucceeded = false,
            failureThrowable = NoRouteToHostException("Network is unreachable")
        )
        val afterFallback = engine.lookup("media.example.org")
        assertTrue(afterFallback.first() is Inet4Address)
        assertEquals("media.example.org", afterFallback.first().hostName)

        // IPv6-only / NAT64 network: NEVER force IPv4-only!
        val nat64 = SmartNetworkSnapshot(epoch = 2L, hasIpv4 = false, hasIpv6 = true)
        val nat64Engine = SmartDnsResolverEngine(transport = transport, networkSnapshotProvider = { nat64 })
        nat64Engine.onNetworkEpochChanged(nat64)
        nat64Engine.prepareAlternativeForRecovery("media.example.org", preferIpv4Fallback = true)
        val nat64Ordered = nat64Engine.orderAddresses(listOf(v4, v6), IpFamilyPreference.PREFER_IPV4, nat64)
        assertTrue(nat64Ordered.first() is Inet6Address)
    }

    @Test
    fun vpnPrivateDnsAndLocalDomainsStrictlyPrioritizeSystemDns() {
        val externalCalls = AtomicInteger(0)
        val systemAddr = InetAddress.getByAddress("portal.example.org", byteArrayOf(198.toByte(), 51, 100, 61))
        val transport = SmartConnectDnsCoreTest.FakeSmartDnsTransport(
            onSystem = { host ->
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(InetAddress.getByAddress(host, systemAddr.address)),
                    ttlSeconds = 60L,
                    providerId = SmartDnsProviderId.SYSTEM,
                    protocol = SmartDnsProtocol.SYSTEM,
                    latencyMs = 10L
                )
            },
            onDoH = { p, _, _ ->
                externalCalls.incrementAndGet()
                SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.DOH, 10L)
            }
        )

        // 1. VPN active -> strictly System DNS
        val vpnSnap = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.VPN, isVpnActive = true)
        val vpnEngine = SmartDnsResolverEngine(transport = transport, networkSnapshotProvider = { vpnSnap })
        vpnEngine.lookup("portal.example.org")
        assertEquals(0, externalCalls.get())
        assertEquals(SmartDnsProviderId.SYSTEM, vpnEngine.getLastResolutionMeta("portal.example.org")?.providerId)

        // 2. Android Private DNS active -> strictly System DNS
        val pdnsSnap = SmartNetworkSnapshot(epoch = 2L, isPrivateDnsActive = true, privateDnsServerName = "dns.example")
        val pdnsEngine = SmartDnsResolverEngine(transport = transport, networkSnapshotProvider = { pdnsSnap })
        pdnsEngine.onNetworkEpochChanged(pdnsSnap)
        pdnsEngine.lookup("portal.example.org")
        assertEquals(0, externalCalls.get())

        // 3. Local/LAN domain on normal Wi-Fi without NET_CAPABILITY_VALIDATED -> stays connected & System DNS only
        val lanSnap = SmartNetworkSnapshot(epoch = 3L, networkType = SmartNetworkType.WIFI, isConnected = true, isValidated = false)
        assertTrue(lanSnap.isConnected)
        val lanEngine = SmartDnsResolverEngine(transport = transport, networkSnapshotProvider = { lanSnap })
        lanEngine.onNetworkEpochChanged(lanSnap)
        lanEngine.lookup("nas.local")
        lanEngine.lookup("iptv-box.lan")
        assertEquals(0, externalCalls.get())
    }

    @Test
    fun recoveryControllerEnforces45sBudgetRetryAfterAndSecurityPolicies() {
        val now = AtomicLong(1_000_000L)
        val controller = SmartConnectRecoveryController(
            clockMs = { now.get() },
            jitterProvider = { 0.0 }
        )
        val sessionId = controller.startSession()
        val wifi = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI, hasIpv4 = true, hasIpv6 = true)

        // Normal startup: UI banner MUST remain completely invisible
        assertFalse(controller.uiState.value.isOptimizing)
        assertEquals("", controller.uiState.value.message)

        // Security, auth, access-denied, and legal blocks NEVER allow DNS alternative switching
        val forbidden = listOf(
            SmartConnectErrorClass.SSL_HANDSHAKE,
            SmartConnectErrorClass.HTTP_401,
            SmartConnectErrorClass.HTTP_403,
            SmartConnectErrorClass.HTTP_404,
            SmartConnectErrorClass.HTTP_410,
            SmartConnectErrorClass.HTTP_451,
            SmartConnectErrorClass.MANIFEST_OR_DECODER
        )
        for (err in forbidden) {
            val d = controller.evaluateRecovery(sessionId, err, wifi)
            assertFalse("$err must never retry via DNS switch", d.allowDnsAlternative)
            assertFalse("$err must not blindly retry", d.shouldRetry)
        }

        // HTTP 429 Retry-After respected without switching DNS
        assertEquals(4_000L, controller.parseRetryAfterHeaderMs("4", now.get()))
        val d429 = controller.evaluateRecovery(sessionId, SmartConnectErrorClass.HTTP_429, wifi, retryAfterHeaderMs = 4_000L)
        assertTrue(d429.shouldRetry)
        assertFalse(d429.allowDnsAlternative)
        assertEquals(4_000L, d429.delayMs)
        assertTrue(controller.uiState.value.isOptimizing)
        assertEquals(SmartConnectRecoveryController.OPTIMIZING_BANNER_TEXT, controller.uiState.value.message)

        // Verified connection success immediately hides optimizing banner
        controller.onConnectionVerifiedSuccess(sessionId)
        assertFalse(controller.uiState.value.isOptimizing)

        // Transient UnknownHost -> bounded max 3 attempts and respects 45s budget
        val s2 = controller.startSession()
        val r1 = controller.evaluateRecovery(s2, SmartConnectErrorClass.UNKNOWN_HOST, wifi)
        assertTrue(r1.shouldRetry && r1.allowDnsAlternative)
        val r2 = controller.evaluateRecovery(s2, SmartConnectErrorClass.NO_ROUTE_TO_HOST, wifi, failedOnIpv6 = true)
        assertTrue(r2.shouldRetry && r2.preferIpv4Fallback)
        val r3 = controller.evaluateRecovery(s2, SmartConnectErrorClass.SOCKET_TIMEOUT, wifi)
        assertTrue(r3.shouldRetry)
        val r4 = controller.evaluateRecovery(s2, SmartConnectErrorClass.CONNECT_EXCEPTION, wifi)
        assertFalse("4th attempt must stop to avoid infinite loops", r4.shouldRetry)

        // Budget exhaustion at >= 45s stops immediately
        val s3 = controller.startSession()
        now.addAndGet(SmartConnectRecoveryController.MAX_TOTAL_BUDGET_MS)
        val afterBudget = controller.evaluateRecovery(s3, SmartConnectErrorClass.UNKNOWN_HOST, wifi)
        assertFalse(afterBudget.shouldRetry)

        // Cancelling session (channel change / player close) immediately stops recovery & hides UI
        val s4 = controller.startSession()
        controller.evaluateRecovery(s4, SmartConnectErrorClass.SOCKET_TIMEOUT, wifi)
        assertTrue(controller.uiState.value.isOptimizing)
        controller.cancelSession(s4)
        assertFalse(controller.uiState.value.isOptimizing)
        assertFalse(controller.evaluateRecovery(s4, SmartConnectErrorClass.SOCKET_TIMEOUT, wifi).shouldRetry)
    }

    @Test
    fun errorClassifierCoversAllRequiredNetworkHttpAndSslCategories() {
        val controller = SmartConnectRecoveryController()
        assertEquals(SmartConnectErrorClass.NETWORK_LOST, controller.classifyError(null, networkConnected = false))
        assertEquals(SmartConnectErrorClass.SSL_HANDSHAKE, controller.classifyError(SSLHandshakeException("cert")))
        assertEquals(SmartConnectErrorClass.UNKNOWN_HOST, controller.classifyError(UnknownHostException("host")))
        assertEquals(SmartConnectErrorClass.NO_ROUTE_TO_HOST, controller.classifyError(NoRouteToHostException("no route")))
        assertEquals(SmartConnectErrorClass.CONNECT_EXCEPTION, controller.classifyError(ConnectException("refused")))
        assertEquals(SmartConnectErrorClass.SOCKET_TIMEOUT, controller.classifyError(SocketTimeoutException("timeout")))
        assertEquals(SmartConnectErrorClass.HTTP_401, controller.classifyError(null, fallbackHttpStatus = 401))
        assertEquals(SmartConnectErrorClass.HTTP_403, controller.classifyError(null, fallbackHttpStatus = 403))
        assertEquals(SmartConnectErrorClass.HTTP_404, controller.classifyError(null, fallbackHttpStatus = 404))
        assertEquals(SmartConnectErrorClass.HTTP_410, controller.classifyError(null, fallbackHttpStatus = 410))
        assertEquals(SmartConnectErrorClass.HTTP_429, controller.classifyError(null, fallbackHttpStatus = 429))
        assertEquals(SmartConnectErrorClass.HTTP_451, controller.classifyError(null, fallbackHttpStatus = 451))
        assertEquals(SmartConnectErrorClass.HTTP_5XX, controller.classifyError(null, fallbackHttpStatus = 503))
    }

    @Test
    fun crossOriginRedirectStripsAuthorizationAndCookieJarEnforcesDomainRules() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val targetServer = ServerSocket(0, 5, loopback)
        val originServer = ServerSocket(0, 5, loopback)
        val targetPort = targetServer.localPort
        val originPort = originServer.localPort
        val receivedTargetHeaders = mutableMapOf<String, String>()

        val originThread = Thread {
            try {
                originServer.soTimeout = 3_000
                originServer.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val resp = "HTTP/1.1 302 Found\r\n" +
                        "Location: http://127.0.0.1:$targetPort/stream.ts\r\n" +
                        "Content-Length: 0\r\n\r\n"
                    sock.getOutputStream().write(resp.toByteArray())
                    sock.getOutputStream().flush()
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val targetThread = Thread {
            try {
                targetServer.soTimeout = 3_000
                targetServer.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    reader.readLine() // request line
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            receivedTargetHeaders[line.substring(0, idx).trim().lowercase()] =
                                line.substring(idx + 1).trim()
                        }
                    }
                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK"
                    sock.getOutputStream().write(resp.toByteArray())
                    sock.getOutputStream().flush()
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val client = MediaNetworkClient.createHttpClient(connectTimeoutMs = 2_000L, readTimeoutMs = 2_000L)
            val req = Request.Builder()
                .url("http://127.0.0.1:$originPort/live/channel.m3u8")
                .header("Authorization", "Bearer top-secret-token")
                .header("Cookie", "session=super-secret-cookie")
                .build()
            client.newCall(req).execute().use { resp ->
                assertEquals(200, resp.code)
            }
            assertNull("Authorization MUST be stripped across different origin/port", receivedTargetHeaders["authorization"])
            assertNull("Manual Cookie header MUST be stripped across different origin/port", receivedTargetHeaders["cookie"])
        } finally {
            runCatching { originServer.close() }
            runCatching { targetServer.close() }
            originThread.join(500)
            targetThread.join(500)
        }

        // Verify sharedCookieJar enforces RFC 6265 domain & secure rules
        val secureCookie = Cookie.Builder()
            .name("cdn_session")
            .value("abc123")
            .domain("alpha.example.org")
            .path("/live")
            .secure()
            .expiresAt(System.currentTimeMillis() + 60_000L)
            .build()
        MediaNetworkClient.sharedCookieJar.saveFromResponse(
            "https://alpha.example.org/live/index.m3u8".toHttpUrl(),
            listOf(secureCookie)
        )
        assertTrue(
            MediaNetworkClient.sharedCookieJar.loadForRequest("https://alpha.example.org/live/seg1.ts".toHttpUrl())
                .any { it.name == "cdn_session" }
        )
        assertTrue(
            MediaNetworkClient.sharedCookieJar.loadForRequest("http://alpha.example.org/live/seg1.ts".toHttpUrl())
                .none { it.name == "cdn_session" }
        )
        assertTrue(
            MediaNetworkClient.sharedCookieJar.loadForRequest("https://beta.example.org/live/seg1.ts".toHttpUrl())
                .none { it.name == "cdn_session" }
        )
    }

    @Test
    fun credentialsAndTokensAreNeverLeakedInDiagnosticsOrDnsCache() {
        val secretUrl = "https://myuser:mypassword@iptv.example.org:8443/live/alice/secretpass/1234.m3u8?token=tok_9999&password=pw"
        val safeHost = SmartConnectDiagnostics.sanitizeHostForLog(secretUrl)
        assertEquals("iptv.example.org", safeHost)
        assertFalse(safeHost.contains("myuser"))
        assertFalse(safeHost.contains("mypassword"))
        assertFalse(safeHost.contains("tok_9999"))

        val safeMsg = SmartConnectDiagnostics.sanitizeMessageForLog("Failed opening $secretUrl")
        assertFalse(safeMsg.contains("myuser"))
        assertFalse(safeMsg.contains("mypassword"))
        assertFalse(safeMsg.contains("secretpass"))
        assertFalse(safeMsg.contains("tok_9999"))
    }

    @Test
    fun backendBillingWatchPartyIsolationAndZeroManualDnsSelectionUi() {
        val projectRoot = locateAppSrcMain()
        assertNotNull("Expected app/src/main directory", projectRoot)

        // 1. Protected backend/billing/Watch Party files MUST NOT wire into SmartDnsResolver or MediaNetworkClient
        val isolatedFiles = listOf(
            "java/com/example/billing/PlayBillingManager.kt",
            "java/com/example/billing/SubscriptionRepository.kt",
            "java/com/example/service/FirebaseAppCheckConfig.kt",
            "java/com/example/watchparty/WatchPartyApiClient.kt",
            "java/com/example/watchparty/WatchPartyFirestoreService.kt",
            "java/com/example/watchparty/WatchPartyRealtimeService.kt",
            "java/com/example/watchparty/WatchPartySyncEngine.kt",
            "java/com/example/watchparty/WatchPartyPlayerBridge.kt"
        )
        for (rel in isolatedFiles) {
            val f = File(projectRoot, rel)
            assertTrue("Expected file $rel to exist", f.exists())
            val content = f.readText()
            assertFalse("$rel must not reference SmartDnsResolver", content.contains("SmartDnsResolver"))
            assertFalse("$rel must not reference MediaNetworkClient", content.contains("MediaNetworkClient"))
        }

        // 2. UI files MUST NOT contain any manual DNS picker, custom DNS input, or IPv4/IPv6 selector
        val uiDir = File(projectRoot, "java/com/example/ui")
        val uiFiles = uiDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(uiFiles.isNotEmpty())
        val bannedUiMarkers = listOf(
            "dns_selector",
            "dns_picker",
            "manual_dns",
            "custom_dns_input",
            "DNS Değiştir",
            "DNS Sağlayıcısı Seç",
            "IPv4 / IPv6 Seç"
        )
        for (uiFile in uiFiles) {
            val content = uiFile.readText()
            for (marker in bannedUiMarkers) {
                assertFalse("${uiFile.name} must not expose manual DNS UI ($marker)", content.contains(marker))
            }
        }
    }

    private fun locateAppSrcMain(): File? {
        val candidates = listOf(
            File("src/main"),
            File("app/src/main")
        )
        return candidates.firstOrNull { it.isDirectory }
    }
}
