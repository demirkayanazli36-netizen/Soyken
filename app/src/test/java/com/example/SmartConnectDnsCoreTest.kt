package com.example

import com.example.data.network.StreamAccelerator
import com.example.data.network.smartconnect.DefaultSmartDnsTransport
import com.example.data.network.smartconnect.IpFamilyPreference
import com.example.data.network.smartconnect.SmartDnsCache
import com.example.data.network.smartconnect.SmartDnsHealthMonitor
import com.example.data.network.smartconnect.SmartDnsProtocol
import com.example.data.network.smartconnect.SmartDnsProvider
import com.example.data.network.smartconnect.SmartDnsProviderId
import com.example.data.network.smartconnect.SmartDnsProviderRegistry
import com.example.data.network.smartconnect.SmartDnsQueryOutcome
import com.example.data.network.smartconnect.SmartDnsResolverEngine
import com.example.data.network.smartconnect.SmartDnsTransport
import com.example.data.network.smartconnect.SmartDnsWireCodec
import com.example.data.network.smartconnect.SmartNetworkSnapshot
import com.example.data.network.smartconnect.SmartNetworkType
import com.example.data.parser.StreamFormatKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SmartConnectDnsCoreTest {

    @Test
    fun registryContainsExactSixApprovedExternalProvidersPlusSystemDns() {
        assertEquals(6, SmartDnsProviderRegistry.externalProviders.size)
        assertEquals(7, SmartDnsProviderRegistry.allProviders.size)

        // Cloudflare
        assertEquals("1dot1dot1dot1.cloudflare-dns.com", SmartDnsProviderRegistry.CLOUDFLARE.host)
        assertEquals("https://1dot1dot1dot1.cloudflare-dns.com/dns-query", SmartDnsProviderRegistry.CLOUDFLARE.dohUrl)
        assertEquals("1dot1dot1dot1.cloudflare-dns.com", SmartDnsProviderRegistry.CLOUDFLARE.dotHost)
        assertEquals(853, SmartDnsProviderRegistry.CLOUDFLARE.dotPort)

        // Google
        assertEquals("dns.google", SmartDnsProviderRegistry.GOOGLE.host)
        assertEquals("https://dns.google/dns-query", SmartDnsProviderRegistry.GOOGLE.dohUrl)
        assertEquals("dns.google", SmartDnsProviderRegistry.GOOGLE.dotHost)
        assertEquals(853, SmartDnsProviderRegistry.GOOGLE.dotPort)

        // AdGuard Unfiltered (official unfiltered.adguard-dns.com + unfiltered bootstrap IPs)
        assertEquals("unfiltered.adguard-dns.com", SmartDnsProviderRegistry.ADGUARD.host)
        assertEquals("https://unfiltered.adguard-dns.com/dns-query", SmartDnsProviderRegistry.ADGUARD.dohUrl)
        assertEquals("unfiltered.adguard-dns.com", SmartDnsProviderRegistry.ADGUARD.dotHost)
        assertEquals(853, SmartDnsProviderRegistry.ADGUARD.dotPort)
        assertEquals(listOf("94.140.14.140", "94.140.14.141"), SmartDnsProviderRegistry.ADGUARD.bootstrapIpv4)
        assertEquals(listOf("2a10:50c0::1:ff", "2a10:50c0::2:ff"), SmartDnsProviderRegistry.ADGUARD.bootstrapIpv6)

        // Quad9
        assertEquals("dns.quad9.net", SmartDnsProviderRegistry.QUAD9.host)
        assertEquals("https://dns.quad9.net/dns-query", SmartDnsProviderRegistry.QUAD9.dohUrl)
        assertEquals("dns.quad9.net", SmartDnsProviderRegistry.QUAD9.dotHost)
        assertEquals(853, SmartDnsProviderRegistry.QUAD9.dotPort)

        // Comodo Secure DNS — strictly classic UDP/TCP 53, NO guessed DoH/DoT
        assertEquals(listOf("8.26.56.26", "8.20.247.20"), SmartDnsProviderRegistry.COMODO.classicServers)
        assertEquals(53, SmartDnsProviderRegistry.COMODO.classicPort)
        assertTrue(SmartDnsProviderRegistry.COMODO.supportsTcpFallback)
        assertNull(SmartDnsProviderRegistry.COMODO.dohUrl)
        assertNull(SmartDnsProviderRegistry.COMODO.dotHost)

        // OpenDNS — strictly classic UDP/TCP 53, NO guessed DoH/DoT
        assertEquals(listOf("208.67.222.222", "208.67.220.220"), SmartDnsProviderRegistry.OPENDNS.classicServers)
        assertEquals(53, SmartDnsProviderRegistry.OPENDNS.classicPort)
        assertTrue(SmartDnsProviderRegistry.OPENDNS.supportsTcpFallback)
        assertNull(SmartDnsProviderRegistry.OPENDNS.dohUrl)
        assertNull(SmartDnsProviderRegistry.OPENDNS.dotHost)
    }

    @Test
    fun automaticSelectionPrefersRealMediaReachabilityOverRawDnsSpeed() {
        val now = AtomicLong(10_000L)
        val health = SmartDnsHealthMonitor(clockMs = { now.get() })
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)

        // Cloudflare responds very fast in DNS (10ms) but real media TCP connections fail repeatedly
        repeat(4) {
            health.recordDnsSuccess(1L, SmartDnsProviderId.CLOUDFLARE, latencyMs = 10L)
            health.recordRealMediaConnection(1L, SmartDnsProviderId.CLOUDFLARE, tcpSucceeded = false, tlsAttempted = false, tlsSucceeded = false)
        }
        // Quad9 is slower in DNS (140ms) but real media TCP+TLS connections succeed 100%
        repeat(4) {
            health.recordDnsSuccess(1L, SmartDnsProviderId.QUAD9, latencyMs = 140L)
            health.recordRealMediaConnection(1L, SmartDnsProviderId.QUAD9, tcpSucceeded = true, tlsAttempted = true, tlsSucceeded = true)
        }

        val ranked = health.rankProviders(
            listOf(SmartDnsProviderRegistry.CLOUDFLARE, SmartDnsProviderRegistry.QUAD9),
            snapshot,
            now.get()
        )
        assertEquals(SmartDnsProviderId.QUAD9, ranked.first().id)
    }

    @Test
    fun verifiedProviderProfileIsReusedFor15MinutesAndCappedAt100Entries() {
        val now = AtomicLong(1_000_000L)
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val queriedProviders = CopyOnWriteArrayList<SmartDnsProviderId>()

        val mockTransport = FakeSmartDnsTransport(
            onSystem = {
                queriedProviders.add(SmartDnsProviderId.SYSTEM)
                SmartDnsQueryOutcome.Timeout(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, 50L)
            },
            onDoH = { provider, host, qtype ->
                queriedProviders.add(provider.id)
                if (provider.id == SmartDnsProviderId.GOOGLE && qtype == SmartDnsWireCodec.TYPE_A) {
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 20))),
                        ttlSeconds = 30L,
                        providerId = provider.id,
                        protocol = SmartDnsProtocol.DOH,
                        latencyMs = 25L
                    )
                } else {
                    SmartDnsQueryOutcome.Timeout(provider.id, SmartDnsProtocol.DOH, 80L)
                }
            }
        )

        val cache = SmartDnsCache(clockMs = { now.get() })
        val health = SmartDnsHealthMonitor(clockMs = { now.get() })
        val engine = SmartDnsResolverEngine(
            transport = mockTransport,
            cache = cache,
            healthMonitor = health,
            networkSnapshotProvider = { snapshot },
            clockMs = { now.get() }
        )

        // First lookup falls back to Google DoH
        val addrs = engine.lookup("stream.example.org")
        assertEquals("198.51.100.20", addrs.first().hostAddress)

        // Real HTTP 200 + media bytes verified -> promotes Google into 15-minute verified host profile
        assertTrue(
            engine.recordVerifiedMediaStreamSuccess(
                host = "stream.example.org",
                httpStatusCode = 200,
                bytesReceived = 65_536L,
                connectedAddress = addrs.first(),
                tlsAttempted = true,
                tlsSucceeded = true
            )
        )

        // Advance time beyond 30s DNS TTL (cache expires) but well inside 15m profile window
        now.addAndGet(60_000L)
        queriedProviders.clear()

        // Second lookup reuses Google directly WITHOUT touching System DNS or racing other providers!
        val addrs2 = engine.lookup("stream.example.org")
        assertEquals("198.51.100.20", addrs2.first().hostAddress)
        assertTrue(queriedProviders.all { it == SmartDnsProviderId.GOOGLE })

        // Verify 15-minute expiry + 100-entry LRU cap on SmartDnsCache
        for (i in 1..120) {
            cache.putVerifiedProfile(
                epoch = 1L,
                host = "host$i.example.org",
                providerId = SmartDnsProviderId.CLOUDFLARE,
                protocol = SmartDnsProtocol.DOH,
                ipFamilyPreference = IpFamilyPreference.DUAL_STACK,
                tcpVerified = true,
                tlsVerified = true
            )
        }
        assertEquals(100, cache.profileCount())

        now.addAndGet(SmartDnsCache.HOST_PROFILE_TTL_MS + 1_000L)
        assertNull(cache.getVerifiedProfile(1L, "host120.example.org"))
    }

    @Test
    fun encryptedDoHPreferredThenDoTAndTlsErrorNeverDowngradesToClassicDns() {
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val calledClassic = AtomicInteger(0)
        val calledDoT = AtomicInteger(0)

        // Case 1: DoH times out transiently -> DoT succeeds on same encrypted provider
        val dotFallbackTransport = FakeSmartDnsTransport(
            onSystem = { SmartDnsQueryOutcome.Timeout(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, 20L) },
            onDoH = { p, _, _ -> SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.DOH, 30L) },
            onDoT = { p, host, qtype ->
                calledDoT.incrementAndGet()
                if (qtype == SmartDnsWireCodec.TYPE_A) {
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 33))),
                        ttlSeconds = 60L,
                        providerId = p.id,
                        protocol = SmartDnsProtocol.DOT,
                        latencyMs = 40L
                    )
                } else {
                    SmartDnsQueryOutcome.NoData(p.id, SmartDnsProtocol.DOT, 40L)
                }
            },
            onClassic = { p, _, _ ->
                calledClassic.incrementAndGet()
                SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.UDP_53, 50L)
            }
        )
        val engine1 = SmartDnsResolverEngine(transport = dotFallbackTransport, networkSnapshotProvider = { snapshot })
        val dotRes = engine1.lookup("dot-test.example.org")
        assertEquals("198.51.100.33", dotRes.first().hostAddress)
        assertTrue(calledDoT.get() > 0)
        assertEquals(0, calledClassic.get())
        assertEquals(SmartDnsProtocol.DOT, engine1.getLastResolutionMeta("dot-test.example.org")?.protocol)

        // Case 2: Encrypted DoH returns TlsVerificationError -> MUST NOT downgrade to classic UDP/TCP!
        val tlsErrorTransport = FakeSmartDnsTransport(
            onSystem = { SmartDnsQueryOutcome.Timeout(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, 20L) },
            onDoH = { p, _, _ -> SmartDnsQueryOutcome.TlsVerificationError(p.id, SmartDnsProtocol.DOH, "SSLHandshakeException") },
            onClassic = { p, host, _ ->
                calledClassic.incrementAndGet()
                SmartDnsQueryOutcome.Success(
                    addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 99))),
                    ttlSeconds = 60L,
                    providerId = p.id,
                    protocol = SmartDnsProtocol.UDP_53,
                    latencyMs = 15L
                )
            }
        )
        val engine2 = SmartDnsResolverEngine(transport = tlsErrorTransport, networkSnapshotProvider = { snapshot })
        try {
            engine2.lookup("tls-intercepted.example.org")
            fail("Expected UnknownHostException when encrypted DNS fails TLS verification")
        } catch (_: UnknownHostException) {
            // Expected
        }
        assertEquals(0, calledClassic.get())
    }

    @Test
    fun udpResponseValidatesTxIdQuestionAndFallsBackToTcpOnTruncation() {
        val loopback = InetAddress.getByName("127.0.0.1")

        // Spin up a local mock UDP + TCP server on the same ephemeral port
        val tcpServer = ServerSocket(0, 5, loopback)
        val port = tcpServer.localPort
        val udpServer = DatagramSocket(port, loopback)
        val tcpHits = AtomicInteger(0)

        val udpThread = Thread {
            try {
                val buf = ByteArray(512)
                val pkt = DatagramPacket(buf, buf.size)
                udpServer.soTimeout = 3_000
                udpServer.receive(pkt)
                val reqBytes = pkt.data.copyOf(pkt.length)
                val reqTxId = ((reqBytes[0].toInt() and 0xFF) shl 8) or (reqBytes[1].toInt() and 0xFF)

                // 1. Send spoofed packet with WRONG TXID first — client MUST reject it!
                val badTxPacket = buildMockAResponsePacket(reqBytes, reqTxId xor 0x00FF, byteArrayOf(10, 0, 0, 1), truncated = false)
                udpServer.send(DatagramPacket(badTxPacket, badTxPacket.size, pkt.address, pkt.port))

                // 2. Send truncated (TC=1) valid-TXID packet — client MUST switch to TCP!
                val truncatedPacket = buildMockAResponsePacket(reqBytes, reqTxId, byteArrayOf(198.toByte(), 51, 100, 77), truncated = true)
                udpServer.send(DatagramPacket(truncatedPacket, truncatedPacket.size, pkt.address, pkt.port))
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        val tcpThread = Thread {
            try {
                tcpServer.soTimeout = 3_000
                tcpServer.accept().use { client ->
                    tcpHits.incrementAndGet()
                    val dis = DataInputStream(client.getInputStream())
                    val len = dis.readUnsignedShort()
                    val reqBytes = ByteArray(len)
                    dis.readFully(reqBytes)
                    val reqTxId = ((reqBytes[0].toInt() and 0xFF) shl 8) or (reqBytes[1].toInt() and 0xFF)
                    val fullResp = buildMockAResponsePacket(reqBytes, reqTxId, byteArrayOf(198.toByte(), 51, 100, 88), truncated = false)
                    val dos = DataOutputStream(client.getOutputStream())
                    dos.writeShort(fullResp.size)
                    dos.write(fullResp)
                    dos.flush()
                }
            } catch (_: Exception) {
            }
        }.apply { isDaemon = true; start() }

        try {
            val transport = DefaultSmartDnsTransport(classicUdpTimeoutMs = 1_500, classicTcpTimeoutMs = 1_500)
            val outcome = transport.executeClassicUdpThenTcp(
                providerId = SmartDnsProviderId.COMODO,
                serverAddress = loopback,
                port = port,
                supportsTcpFallback = true,
                hostname = "video.example.org",
                qtype = SmartDnsWireCodec.TYPE_A
            )
            assertTrue(outcome is SmartDnsQueryOutcome.Success)
            val success = outcome as SmartDnsQueryOutcome.Success
            assertEquals(SmartDnsProtocol.TCP_53, success.protocol)
            assertEquals("198.51.100.88", success.addresses.first().hostAddress)
            assertEquals("video.example.org", success.addresses.first().hostName)
            assertEquals(1, tcpHits.get())
        } finally {
            runCatching { udpServer.close() }
            runCatching { tcpServer.close() }
            udpThread.join(500)
            tcpThread.join(500)
        }
    }

    @Test
    fun nxDomainStopsWithoutBypassWhileServFailTriggersBoundedFallback() {
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val callsOnNxDomain = AtomicInteger(0)

        val nxTransport = FakeSmartDnsTransport(
            onSystem = { SmartDnsQueryOutcome.Timeout(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, 10L) },
            onDoH = { p, _, _ ->
                callsOnNxDomain.incrementAndGet()
                SmartDnsQueryOutcome.NxDomain(p.id, SmartDnsProtocol.DOH, 15L)
            },
            onClassic = { p, _, _ ->
                callsOnNxDomain.incrementAndGet()
                SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.UDP_53, 15L)
            }
        )
        val nxEngine = SmartDnsResolverEngine(transport = nxTransport, networkSnapshotProvider = { snapshot })
        try {
            nxEngine.lookup("nonexistent.example.invalid")
            fail("Expected UnknownHostException on NXDOMAIN")
        } catch (_: UnknownHostException) {
            // Expected
        }
        assertTrue(nxEngine.getLastResolutionMeta("nonexistent.example.invalid")?.wasAuthoritativeNxDomain == true)
        // Must not keep querying all 6 providers after authoritative NXDOMAIN
        assertTrue(callsOnNxDomain.get() <= 2)

        // SERVFAIL on primary encrypted providers falls back cleanly to another healthy provider
        val servFailTransport = FakeSmartDnsTransport(
            onSystem = { SmartDnsQueryOutcome.Timeout(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, 10L) },
            onDoH = { p, host, qtype ->
                if (p.id == SmartDnsProviderId.QUAD9 && qtype == SmartDnsWireCodec.TYPE_A) {
                    SmartDnsQueryOutcome.Success(
                        addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 55))),
                        ttlSeconds = 60L,
                        providerId = p.id,
                        protocol = SmartDnsProtocol.DOH,
                        latencyMs = 20L
                    )
                } else {
                    SmartDnsQueryOutcome.ServFail(p.id, SmartDnsProtocol.DOH, SmartDnsWireCodec.RCODE_SERVFAIL, 15L)
                }
            },
            onDoT = { p, _, _ ->
                SmartDnsQueryOutcome.ServFail(p.id, SmartDnsProtocol.DOT, SmartDnsWireCodec.RCODE_SERVFAIL, 15L)
            }
        )
        val servFailEngine = SmartDnsResolverEngine(transport = servFailTransport, networkSnapshotProvider = { snapshot })
        val resolved = servFailEngine.lookup("recoverable.example.org")
        assertEquals("198.51.100.55", resolved.first().hostAddress)
    }

    @Test
    fun ttlStrictlyHonoredWithZeroStaleServing() {
        val now = AtomicLong(50_000L)
        val cache = SmartDnsCache(clockMs = { now.get() })
        val addr = InetAddress.getByAddress("cdn.example.org", byteArrayOf(198.toByte(), 51, 100, 11))

        assertTrue(
            cache.putRecord(
                epoch = 1L,
                host = "cdn.example.org",
                addresses = listOf(addr),
                providerId = SmartDnsProviderId.CLOUDFLARE,
                protocol = SmartDnsProtocol.DOH,
                ttlSeconds = 20L
            )
        )
        assertNotNull(cache.getValidRecord(1L, "cdn.example.org"))

        // Advance past 20s TTL -> must immediately expire (NO 6-hour stale serving!)
        now.addAndGet(21_000L)
        assertNull(cache.getValidRecord(1L, "cdn.example.org"))
    }

    @Test
    fun concurrencyIsStrictlyCappedAtTwoExternalQueries() {
        val snapshot = SmartNetworkSnapshot(epoch = 1L, networkType = SmartNetworkType.WIFI)
        val inFlight = AtomicInteger(0)
        val peakInFlight = AtomicInteger(0)

        val slowTransport = FakeSmartDnsTransport(
            onSystem = { SmartDnsQueryOutcome.Timeout(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, 5L) },
            onDoH = { p, host, qtype ->
                val cur = inFlight.incrementAndGet()
                peakInFlight.accumulateAndGet(cur, ::maxOf)
                try {
                    Thread.sleep(60)
                    if (p.id == SmartDnsProviderId.CLOUDFLARE && qtype == SmartDnsWireCodec.TYPE_A) {
                        SmartDnsQueryOutcome.Success(
                            addresses = listOf(InetAddress.getByAddress(host, byteArrayOf(198.toByte(), 51, 100, 44))),
                            ttlSeconds = 60L,
                            providerId = p.id,
                            protocol = SmartDnsProtocol.DOH,
                            latencyMs = 60L
                        )
                    } else {
                        SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.DOH, 60L)
                    }
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        )

        val engine = SmartDnsResolverEngine(transport = slowTransport, networkSnapshotProvider = { snapshot })
        val res = engine.lookup("race-cap.example.org")
        assertEquals("198.51.100.44", res.first().hostAddress)
        assertTrue("Peak concurrent external DNS queries must be <= 2, was ${peakInFlight.get()}", peakInFlight.get() <= 2)
    }

    @Test
    fun perProviderCooldownDoesNotDisableOtherProvidersAndBackgroundPrewarmNeverCoolsDown() {
        val now = AtomicLong(100_000L)
        val health = SmartDnsHealthMonitor(clockMs = { now.get() })

        // Background pre-warm failure must NOT cool down Cloudflare
        health.recordDnsTransientFailure(1L, SmartDnsProviderId.CLOUDFLARE, isBackgroundPrewarm = true)
        assertFalse(health.isInCooldown(SmartDnsProviderId.CLOUDFLARE, now.get()))

        // Foreground failure cools down ONLY Cloudflare, leaving Google/Quad9/AdGuard healthy
        health.recordDnsTransientFailure(1L, SmartDnsProviderId.CLOUDFLARE, isBackgroundPrewarm = false)
        assertTrue(health.isInCooldown(SmartDnsProviderId.CLOUDFLARE, now.get()))
        assertFalse(health.isInCooldown(SmartDnsProviderId.GOOGLE, now.get()))
        assertFalse(health.isInCooldown(SmartDnsProviderId.QUAD9, now.get()))
        assertFalse(health.isInCooldown(SmartDnsProviderId.ADGUARD, now.get()))

        // Cooldown expires after 15s on first transient failure
        now.addAndGet(16_000L)
        assertFalse(health.isInCooldown(SmartDnsProviderId.CLOUDFLARE, now.get()))
    }

    @Test
    fun networkEpochChangeClearsCachesAndRejectsOldEpochWrites() {
        val cache = SmartDnsCache()
        val health = SmartDnsHealthMonitor()
        val addrOld = InetAddress.getByAddress("edge.example.org", byteArrayOf(198.toByte(), 51, 100, 1))
        val addrNew = InetAddress.getByAddress("edge.example.org", byteArrayOf(198.toByte(), 51, 100, 2))

        cache.putRecord(1L, "edge.example.org", listOf(addrOld), SmartDnsProviderId.CLOUDFLARE, SmartDnsProtocol.DOH, 120L)
        cache.putVerifiedProfile(1L, "edge.example.org", SmartDnsProviderId.CLOUDFLARE, SmartDnsProtocol.DOH, IpFamilyPreference.DUAL_STACK, true, true)
        health.recordDnsTransientFailure(1L, SmartDnsProviderId.GOOGLE)
        StreamAccelerator.recordWorkingStream("http://edge.example.org/live/1.m3u8", "http://edge.example.org/live/1.m3u8", StreamFormatKind.HLS, "UA")

        // Simulate Wi-Fi -> Cellular transition (epoch 1 -> epoch 2)
        cache.onNetworkEpochChanged(2L)
        health.onNetworkEpochChanged(2L)
        StreamAccelerator.onNetworkChanged()

        assertEquals(0, cache.dnsRecordCount())
        assertEquals(0, cache.profileCount())
        assertFalse(health.isInCooldown(SmartDnsProviderId.GOOGLE))
        assertNull(StreamAccelerator.getServerProfile("http://edge.example.org/live/1.m3u8"))

        // Stale in-flight query from epoch 1 MUST be rejected from polluting epoch 2 cache!
        assertFalse(
            cache.putRecord(1L, "edge.example.org", listOf(addrOld), SmartDnsProviderId.CLOUDFLARE, SmartDnsProtocol.DOH, 120L)
        )
        assertFalse(
            cache.putVerifiedProfile(1L, "edge.example.org", SmartDnsProviderId.CLOUDFLARE, SmartDnsProtocol.DOH, IpFamilyPreference.DUAL_STACK, true, true)
        )
        assertNull(cache.getValidRecord(2L, "edge.example.org"))

        // Fresh epoch 2 write succeeds cleanly
        assertTrue(
            cache.putRecord(2L, "edge.example.org", listOf(addrNew), SmartDnsProviderId.GOOGLE, SmartDnsProtocol.DOH, 120L)
        )
        assertEquals("198.51.100.2", cache.getValidRecord(2L, "edge.example.org")?.addresses?.first()?.hostAddress)
    }

    private fun buildMockAResponsePacket(
        requestPacket: ByteArray,
        txId: Int,
        ipv4Bytes: ByteArray,
        truncated: Boolean
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val flagsHi = if (truncated) 0x83 else 0x81 // QR=1, RD=1, TC=1/0
        out.write((txId ushr 8) and 0xFF)
        out.write(txId and 0xFF)
        out.write(flagsHi)
        out.write(0x80) // RA=1, RCODE=0
        out.write(0x00); out.write(0x01) // QDCOUNT=1
        out.write(0x00); out.write(if (truncated) 0x00 else 0x01) // ANCOUNT
        out.write(0x00); out.write(0x00)
        out.write(0x00); out.write(0x00)
        // Copy Question section verbatim
        out.write(requestPacket, 12, requestPacket.size - 12)
        if (!truncated) {
            out.write(
                byteArrayOf(
                    0xC0.toByte(), 0x0C, // Pointer to QNAME
                    0x00, 0x01, // TYPE A
                    0x00, 0x01, // CLASS IN
                    0x00, 0x00, 0x00, 0x78, // TTL 120s
                    0x00, 0x04 // RDLENGTH 4
                )
            )
            out.write(ipv4Bytes)
        }
        return out.toByteArray()
    }

    internal class FakeSmartDnsTransport(
        private val onSystem: (String) -> SmartDnsQueryOutcome = {
            SmartDnsQueryOutcome.NetworkError(SmartDnsProviderId.SYSTEM, SmartDnsProtocol.SYSTEM, "UnknownHostException", 10L)
        },
        private val onDoH: (SmartDnsProvider, String, Int) -> SmartDnsQueryOutcome = { p, _, _ ->
            SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.DOH, 20L)
        },
        private val onDoT: (SmartDnsProvider, String, Int) -> SmartDnsQueryOutcome = { p, _, _ ->
            SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.DOT, 20L)
        },
        private val onClassic: (SmartDnsProvider, String, Int) -> SmartDnsQueryOutcome = { p, _, _ ->
            SmartDnsQueryOutcome.Timeout(p.id, SmartDnsProtocol.UDP_53, 20L)
        },
        private val onCancelActiveQueries: () -> Unit = {}
    ) : SmartDnsTransport {
        override fun querySystem(hostname: String): SmartDnsQueryOutcome = onSystem(hostname)
        override fun queryDoH(provider: SmartDnsProvider, hostname: String, qtype: Int, snapshot: SmartNetworkSnapshot) =
            onDoH(provider, hostname, qtype)
        override fun queryDoT(provider: SmartDnsProvider, hostname: String, qtype: Int, snapshot: SmartNetworkSnapshot) =
            onDoT(provider, hostname, qtype)
        override fun queryClassicUdpWithTcpFallback(provider: SmartDnsProvider, hostname: String, qtype: Int) =
            onClassic(provider, hostname, qtype)
        override fun evictIdleConnections() = Unit
        override fun cancelActiveQueries() = onCancelActiveQueries()
    }
}
