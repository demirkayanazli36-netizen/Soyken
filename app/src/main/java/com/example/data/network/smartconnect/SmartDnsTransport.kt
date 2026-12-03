package com.example.data.network.smartconnect

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Abstraction for executing DNS queries across System DNS, DoH (RFC 8484), DoT (RFC 7858),
 * and classic UDP/TCP port 53 so unit tests can run deterministically against mock transports
 * and local test servers.
 */
interface SmartDnsTransport {
    fun querySystem(hostname: String): SmartDnsQueryOutcome
    fun queryDoH(
        provider: SmartDnsProvider,
        hostname: String,
        qtype: Int,
        snapshot: SmartNetworkSnapshot
    ): SmartDnsQueryOutcome

    fun queryDoT(
        provider: SmartDnsProvider,
        hostname: String,
        qtype: Int,
        snapshot: SmartNetworkSnapshot
    ): SmartDnsQueryOutcome

    fun queryClassicUdpWithTcpFallback(
        provider: SmartDnsProvider,
        hostname: String,
        qtype: Int
    ): SmartDnsQueryOutcome

    fun evictIdleConnections()
    fun cancelActiveQueries() {}
}

/**
 * Production DNS transport for Soyken Smart Connect.
 *
 * Security invariants (Section 5):
 * - DoH uses dedicated bootstrap OkHttpClient with HTTP/2 + HTTP/1.1 (essential for Quad9 HTTP/2)
 *   and static official provider IP bootstrap (zero DNS recursion loop).
 * - DoH & DoT enforce standard Android X.509 certificate validation and strict hostname/SNI checks.
 *   TLS verification errors return [SmartDnsQueryOutcome.TlsVerificationError] and are NEVER bypassed.
 * - Classic UDP/53 validates source IP, source port (53), Transaction ID, and Question QNAME/QTYPE,
 *   falling back cleanly to TCP/53 on truncation (TC=1) or UDP transport error.
 */
class DefaultSmartDnsTransport(
    private val dohConnectTimeoutMs: Long = DOH_CONNECT_TIMEOUT_MS,
    private val dohReadTimeoutMs: Long = DOH_READ_TIMEOUT_MS,
    private val dohCallTimeoutMs: Long = DOH_CALL_TIMEOUT_MS,
    private val dotConnectTimeoutMs: Int = DOT_CONNECT_TIMEOUT_MS,
    private val dotReadTimeoutMs: Int = DOT_READ_TIMEOUT_MS,
    private val classicUdpTimeoutMs: Int = CLASSIC_UDP_TIMEOUT_MS,
    private val classicTcpTimeoutMs: Int = CLASSIC_TCP_TIMEOUT_MS
) : SmartDnsTransport {

    companion object {
        const val DOH_CONNECT_TIMEOUT_MS = 1_800L
        const val DOH_READ_TIMEOUT_MS = 2_000L
        const val DOH_CALL_TIMEOUT_MS = 2_500L
        const val DOT_CONNECT_TIMEOUT_MS = 1_800
        const val DOT_READ_TIMEOUT_MS = 2_000
        const val CLASSIC_UDP_TIMEOUT_MS = 1_600
        const val CLASSIC_TCP_TIMEOUT_MS = 1_800

        private val DNS_MESSAGE_MEDIA_TYPE by lazy { "application/dns-message".toMediaType() }
    }

    private val dohConnectionPool = ConnectionPool(8, 3, TimeUnit.MINUTES)

    private val dohDispatcher = Dispatcher().apply {
        maxRequests = 16
        maxRequestsPerHost = 4
    }

    /**
     * Static anti-recursion bootstrap DNS for DoH provider endpoints ONLY.
     * Never delegates back into [SmartDnsResolver] or `MediaNetworkClient.mediaDns`.
     */
    private val antiRecursionBootstrapDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val provider = SmartDnsProviderRegistry.findByHost(hostname)
            if (provider != null) {
                val addrs = SmartDnsProviderRegistry.bootstrapAddressesFor(
                    provider,
                    SmartNetworkMonitor.currentSnapshot
                )
                if (addrs.isNotEmpty()) return addrs
            }
            return Dns.SYSTEM.lookup(hostname)
        }
    }

    private val dohClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(antiRecursionBootstrapDns)
            .dispatcher(dohDispatcher)
            .connectionPool(dohConnectionPool)
            // HTTP/2 MUST be enabled first: Quad9 DoH requires HTTP/2 (HTTP/1.1 yields HTTP 505)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .connectTimeout(dohConnectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(dohReadTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(dohConnectTimeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(dohCallTimeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    override fun evictIdleConnections() {
        runCatching { dohConnectionPool.evictAll() }
    }

    override fun cancelActiveQueries() {
        runCatching { dohDispatcher.cancelAll() }
    }

    override fun querySystem(hostname: String): SmartDnsQueryOutcome {
        val startMs = System.currentTimeMillis()
        return try {
            val addresses = Dns.SYSTEM.lookup(hostname)
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            if (addresses.isNotEmpty()) {
                SmartDnsQueryOutcome.Success(
                    addresses = addresses,
                    // Android's OS resolver (netd) enforces real upstream TTLs; do not artificially
                    // extend System DNS lifetime inside app RAM cache.
                    ttlSeconds = 0L,
                    providerId = SmartDnsProviderId.SYSTEM,
                    protocol = SmartDnsProtocol.SYSTEM,
                    latencyMs = elapsed
                )
            } else {
                SmartDnsQueryOutcome.NoData(
                    providerId = SmartDnsProviderId.SYSTEM,
                    protocol = SmartDnsProtocol.SYSTEM,
                    latencyMs = elapsed
                )
            }
        } catch (e: UnknownHostException) {
            SmartDnsQueryOutcome.NetworkError(
                providerId = SmartDnsProviderId.SYSTEM,
                protocol = SmartDnsProtocol.SYSTEM,
                causeClass = e.javaClass.simpleName,
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
        } catch (e: Exception) {
            SmartDnsQueryOutcome.NetworkError(
                providerId = SmartDnsProviderId.SYSTEM,
                protocol = SmartDnsProtocol.SYSTEM,
                causeClass = e.javaClass.simpleName,
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
        }
    }

    override fun queryDoH(
        provider: SmartDnsProvider,
        hostname: String,
        qtype: Int,
        snapshot: SmartNetworkSnapshot
    ): SmartDnsQueryOutcome {
        val dohUrl = provider.dohUrl ?: return SmartDnsQueryOutcome.NetworkError(
            providerId = provider.id,
            protocol = SmartDnsProtocol.DOH,
            causeClass = "UnsupportedProtocol",
            latencyMs = 0L
        )
        val startMs = System.currentTimeMillis()
        val encoded = SmartDnsWireCodec.buildQuery(
            hostname = hostname,
            qtype = qtype,
            transactionId = SmartDnsWireCodec.nextTransactionId(forDoH = true)
        )
        val request = Request.Builder()
            .url(dohUrl)
            .header("Accept", "application/dns-message")
            .post(encoded.packet.toRequestBody(DNS_MESSAGE_MEDIA_TYPE))
            .build()

        return try {
            dohClient.newCall(request).execute().use { resp ->
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                if (!resp.isSuccessful) {
                    return SmartDnsQueryOutcome.NetworkError(
                        providerId = provider.id,
                        protocol = SmartDnsProtocol.DOH,
                        causeClass = "HTTP_${resp.code}",
                        latencyMs = elapsed
                    )
                }
                val bytes = resp.body?.bytes() ?: return SmartDnsQueryOutcome.NetworkError(
                    providerId = provider.id,
                    protocol = SmartDnsProtocol.DOH,
                    causeClass = "EmptyBody",
                    latencyMs = elapsed
                )
                toOutcome(
                    providerId = provider.id,
                    protocol = SmartDnsProtocol.DOH,
                    hostname = hostname,
                    expectedQuery = encoded,
                    responseBytes = bytes,
                    validateTxId = true,
                    latencyMs = elapsed
                )
            }
        } catch (e: SSLHandshakeException) {
            SmartDnsQueryOutcome.TlsVerificationError(provider.id, SmartDnsProtocol.DOH, e.javaClass.simpleName)
        } catch (e: SSLPeerUnverifiedException) {
            SmartDnsQueryOutcome.TlsVerificationError(provider.id, SmartDnsProtocol.DOH, e.javaClass.simpleName)
        } catch (e: SSLException) {
            SmartDnsQueryOutcome.TlsVerificationError(provider.id, SmartDnsProtocol.DOH, e.javaClass.simpleName)
        } catch (e: SocketTimeoutException) {
            SmartDnsQueryOutcome.Timeout(
                providerId = provider.id,
                protocol = SmartDnsProtocol.DOH,
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
                message = "DoH timeout"
            )
        } catch (e: IOException) {
            SmartDnsQueryOutcome.NetworkError(
                providerId = provider.id,
                protocol = SmartDnsProtocol.DOH,
                causeClass = e.javaClass.simpleName,
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
        }
    }

    override fun queryDoT(
        provider: SmartDnsProvider,
        hostname: String,
        qtype: Int,
        snapshot: SmartNetworkSnapshot
    ): SmartDnsQueryOutcome {
        val dotHost = provider.dotHost
        val dotPort = provider.dotPort
        if (dotHost == null || dotPort == null) {
            return SmartDnsQueryOutcome.NetworkError(
                providerId = provider.id,
                protocol = SmartDnsProtocol.DOT,
                causeClass = "UnsupportedProtocol",
                latencyMs = 0L
            )
        }

        val targets = SmartDnsProviderRegistry.bootstrapAddressesFor(provider, snapshot)
        if (targets.isEmpty()) {
            return SmartDnsQueryOutcome.NetworkError(
                providerId = provider.id,
                protocol = SmartDnsProtocol.DOT,
                causeClass = "NoBootstrapAddresses",
                latencyMs = 0L
            )
        }

        val startMs = System.currentTimeMillis()
        val encoded = SmartDnsWireCodec.buildQuery(
            hostname = hostname,
            qtype = qtype,
            transactionId = SmartDnsWireCodec.nextTransactionId(forDoH = false)
        )

        var lastOutcome: SmartDnsQueryOutcome = SmartDnsQueryOutcome.NetworkError(
            providerId = provider.id,
            protocol = SmartDnsProtocol.DOT,
            causeClass = "DoTUnreachable",
            latencyMs = 0L
        )

        for (targetAddr in targets.take(2)) {
            val outcome = executeSingleDoT(provider, dotHost, dotPort, targetAddr, hostname, encoded, startMs)
            when (outcome) {
                is SmartDnsQueryOutcome.Success,
                is SmartDnsQueryOutcome.NxDomain,
                is SmartDnsQueryOutcome.NoData,
                is SmartDnsQueryOutcome.TlsVerificationError -> return outcome
                else -> lastOutcome = outcome
            }
        }
        return lastOutcome
    }

    private fun executeSingleDoT(
        provider: SmartDnsProvider,
        dotHost: String,
        dotPort: Int,
        targetAddr: InetAddress,
        hostname: String,
        encoded: SmartDnsWireCodec.EncodedDnsQuery,
        startMs: Long
    ): SmartDnsQueryOutcome {
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        var rawSocket: Socket? = null
        var sslSocket: SSLSocket? = null
        return try {
            rawSocket = Socket()
            rawSocket.connect(InetSocketAddress(targetAddr, dotPort), dotConnectTimeoutMs)
            rawSocket.soTimeout = dotReadTimeoutMs

            sslSocket = sslFactory.createSocket(rawSocket, dotHost, dotPort, true) as SSLSocket
            val sslParams = SSLParameters().apply {
                serverNames = listOf(SNIHostName(dotHost))
                endpointIdentificationAlgorithm = "HTTPS"
            }
            sslSocket.sslParameters = sslParams
            sslSocket.soTimeout = dotReadTimeoutMs
            sslSocket.startHandshake()

            val verified = HttpsURLConnection.getDefaultHostnameVerifier()
                .verify(dotHost, sslSocket.session)
            if (!verified) {
                return SmartDnsQueryOutcome.TlsVerificationError(
                    providerId = provider.id,
                    protocol = SmartDnsProtocol.DOT,
                    causeClass = "SSLPeerUnverifiedException"
                )
            }

            val dos = DataOutputStream(sslSocket.outputStream)
            dos.writeShort(encoded.packet.size)
            dos.write(encoded.packet)
            dos.flush()

            val dis = DataInputStream(sslSocket.inputStream)
            val respLen = dis.readUnsignedShort()
            if (respLen < 12 || respLen > 65_535) {
                return SmartDnsQueryOutcome.NetworkError(
                    providerId = provider.id,
                    protocol = SmartDnsProtocol.DOT,
                    causeClass = "InvalidDoTLength",
                    latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                )
            }
            val respBytes = ByteArray(respLen)
            dis.readFully(respBytes)
            val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            toOutcome(
                providerId = provider.id,
                protocol = SmartDnsProtocol.DOT,
                hostname = hostname,
                expectedQuery = encoded,
                responseBytes = respBytes,
                validateTxId = true,
                latencyMs = elapsed
            )
        } catch (e: SSLHandshakeException) {
            SmartDnsQueryOutcome.TlsVerificationError(provider.id, SmartDnsProtocol.DOT, e.javaClass.simpleName)
        } catch (e: SSLPeerUnverifiedException) {
            SmartDnsQueryOutcome.TlsVerificationError(provider.id, SmartDnsProtocol.DOT, e.javaClass.simpleName)
        } catch (e: SSLException) {
            SmartDnsQueryOutcome.TlsVerificationError(provider.id, SmartDnsProtocol.DOT, e.javaClass.simpleName)
        } catch (e: SocketTimeoutException) {
            SmartDnsQueryOutcome.Timeout(
                providerId = provider.id,
                protocol = SmartDnsProtocol.DOT,
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
                message = "DoT timeout"
            )
        } catch (e: IOException) {
            SmartDnsQueryOutcome.NetworkError(
                providerId = provider.id,
                protocol = SmartDnsProtocol.DOT,
                causeClass = e.javaClass.simpleName,
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
        } finally {
            runCatching { sslSocket?.close() }
            runCatching { rawSocket?.close() }
        }
    }

    override fun queryClassicUdpWithTcpFallback(
        provider: SmartDnsProvider,
        hostname: String,
        qtype: Int
    ): SmartDnsQueryOutcome {
        if (provider.classicServers.isEmpty()) {
            return SmartDnsQueryOutcome.NetworkError(
                providerId = provider.id,
                protocol = SmartDnsProtocol.UDP_53,
                causeClass = "NoClassicServers",
                latencyMs = 0L
            )
        }

        var lastFailure: SmartDnsQueryOutcome = SmartDnsQueryOutcome.NetworkError(
            providerId = provider.id,
            protocol = SmartDnsProtocol.UDP_53,
            causeClass = "ClassicUnreachable",
            latencyMs = 0L
        )

        for (serverIp in provider.classicServers) {
            val serverAddr = runCatching { InetAddress.getByName(serverIp) }.getOrNull() ?: continue
            val outcome = executeClassicUdpThenTcp(
                providerId = provider.id,
                serverAddress = serverAddr,
                port = provider.classicPort,
                supportsTcpFallback = provider.supportsTcpFallback,
                hostname = hostname,
                qtype = qtype
            )
            when (outcome) {
                is SmartDnsQueryOutcome.Success,
                is SmartDnsQueryOutcome.NxDomain,
                is SmartDnsQueryOutcome.NoData -> return outcome
                else -> lastFailure = outcome
            }
        }
        return lastFailure
    }

    internal fun executeClassicUdpThenTcp(
        providerId: SmartDnsProviderId,
        serverAddress: InetAddress,
        port: Int,
        supportsTcpFallback: Boolean,
        hostname: String,
        qtype: Int
    ): SmartDnsQueryOutcome {
        val startMs = System.currentTimeMillis()
        val encoded = SmartDnsWireCodec.buildQuery(
            hostname = hostname,
            qtype = qtype,
            transactionId = SmartDnsWireCodec.nextTransactionId(forDoH = false)
        )

        var shouldFallbackToTcp = false
        var udpFailure: SmartDnsQueryOutcome? = null

        try {
            DatagramSocket().use { socket ->
                socket.soTimeout = classicUdpTimeoutMs
                val sendPacket = DatagramPacket(encoded.packet, encoded.packet.size, serverAddress, port)
                socket.send(sendPacket)

                val recvBuf = ByteArray(1500)
                val deadline = System.currentTimeMillis() + classicUdpTimeoutMs
                while (System.currentTimeMillis() < deadline) {
                    val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(100L).toInt()
                    socket.soTimeout = remaining
                    val recvPacket = DatagramPacket(recvBuf, recvBuf.size)
                    socket.receive(recvPacket)

                    // Strict UDP source IP + port verification against spoofing
                    if (recvPacket.address != serverAddress || recvPacket.port != port) {
                        continue
                    }

                    val respBytes = recvPacket.data.copyOf(recvPacket.length)
                    val parsed = SmartDnsWireCodec.parseAndValidateResponse(
                        originalHostname = hostname,
                        expectedQuery = encoded,
                        data = respBytes,
                        validateTransactionId = true
                    ) ?: continue // Ignore packets with wrong TXID / wrong Question

                    val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                    if (parsed.isTruncated) {
                        shouldFallbackToTcp = true
                        break
                    }
                    return parsedToOutcome(providerId, SmartDnsProtocol.UDP_53, parsed, elapsed)
                }
            }
        } catch (e: SocketTimeoutException) {
            shouldFallbackToTcp = true
            udpFailure = SmartDnsQueryOutcome.Timeout(
                providerId = providerId,
                protocol = SmartDnsProtocol.UDP_53,
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
                message = "UDP DNS timeout"
            )
        } catch (e: IOException) {
            shouldFallbackToTcp = true
            udpFailure = SmartDnsQueryOutcome.NetworkError(
                providerId = providerId,
                protocol = SmartDnsProtocol.UDP_53,
                causeClass = e.javaClass.simpleName,
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
        }

        if (shouldFallbackToTcp && supportsTcpFallback) {
            return executeClassicTcp(providerId, serverAddress, port, hostname, qtype)
        }

        return udpFailure ?: SmartDnsQueryOutcome.Timeout(
            providerId = providerId,
            protocol = SmartDnsProtocol.UDP_53,
            latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
            message = "UDP DNS validation timeout"
        )
    }

    internal fun executeClassicTcp(
        providerId: SmartDnsProviderId,
        serverAddress: InetAddress,
        port: Int,
        hostname: String,
        qtype: Int
    ): SmartDnsQueryOutcome {
        val startMs = System.currentTimeMillis()
        val encoded = SmartDnsWireCodec.buildQuery(
            hostname = hostname,
            qtype = qtype,
            transactionId = SmartDnsWireCodec.nextTransactionId(forDoH = false)
        )
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(serverAddress, port), classicTcpTimeoutMs)
                socket.soTimeout = classicTcpTimeoutMs
                val dos = DataOutputStream(socket.outputStream)
                dos.writeShort(encoded.packet.size)
                dos.write(encoded.packet)
                dos.flush()

                val dis = DataInputStream(socket.inputStream)
                val len = dis.readUnsignedShort()
                if (len < 12 || len > 65_535) {
                    return SmartDnsQueryOutcome.NetworkError(
                        providerId = providerId,
                        protocol = SmartDnsProtocol.TCP_53,
                        causeClass = "InvalidTcpDnsLength",
                        latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                    )
                }
                val bytes = ByteArray(len)
                dis.readFully(bytes)
                val elapsed = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                toOutcome(
                    providerId = providerId,
                    protocol = SmartDnsProtocol.TCP_53,
                    hostname = hostname,
                    expectedQuery = encoded,
                    responseBytes = bytes,
                    validateTxId = true,
                    latencyMs = elapsed
                )
            }
        } catch (e: SocketTimeoutException) {
            SmartDnsQueryOutcome.Timeout(
                providerId = providerId,
                protocol = SmartDnsProtocol.TCP_53,
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L),
                message = "TCP DNS timeout"
            )
        } catch (e: IOException) {
            SmartDnsQueryOutcome.NetworkError(
                providerId = providerId,
                protocol = SmartDnsProtocol.TCP_53,
                causeClass = e.javaClass.simpleName,
                latencyMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            )
        }
    }

    private fun toOutcome(
        providerId: SmartDnsProviderId,
        protocol: SmartDnsProtocol,
        hostname: String,
        expectedQuery: SmartDnsWireCodec.EncodedDnsQuery,
        responseBytes: ByteArray,
        validateTxId: Boolean,
        latencyMs: Long
    ): SmartDnsQueryOutcome {
        val parsed = SmartDnsWireCodec.parseAndValidateResponse(
            originalHostname = hostname,
            expectedQuery = expectedQuery,
            data = responseBytes,
            validateTransactionId = validateTxId
        ) ?: return SmartDnsQueryOutcome.NetworkError(
            providerId = providerId,
            protocol = protocol,
            causeClass = "InvalidDnsResponse",
            latencyMs = latencyMs
        )
        return parsedToOutcome(providerId, protocol, parsed, latencyMs)
    }

    private fun parsedToOutcome(
        providerId: SmartDnsProviderId,
        protocol: SmartDnsProtocol,
        parsed: SmartDnsWireCodec.ParsedDnsResponse,
        latencyMs: Long
    ): SmartDnsQueryOutcome {
        return when (parsed.rcode) {
            SmartDnsWireCodec.RCODE_NOERROR -> {
                if (parsed.isSecuritySinkhole) {
                    SmartDnsQueryOutcome.SecurityFiltered(
                        providerId = providerId,
                        protocol = protocol,
                        reason = "SinkholeNullAddress",
                        latencyMs = latencyMs
                    )
                } else if (parsed.addresses.isNotEmpty()) {
                    SmartDnsQueryOutcome.Success(
                        addresses = parsed.addresses,
                        ttlSeconds = parsed.minTtlSeconds,
                        providerId = providerId,
                        protocol = protocol,
                        latencyMs = latencyMs
                    )
                } else {
                    SmartDnsQueryOutcome.NoData(
                        providerId = providerId,
                        protocol = protocol,
                        latencyMs = latencyMs
                    )
                }
            }
            SmartDnsWireCodec.RCODE_NXDOMAIN -> SmartDnsQueryOutcome.NxDomain(
                providerId = providerId,
                protocol = protocol,
                latencyMs = latencyMs
            )
            else -> SmartDnsQueryOutcome.ServFail(
                providerId = providerId,
                protocol = protocol,
                rcode = parsed.rcode,
                latencyMs = latencyMs
            )
        }
    }
}
