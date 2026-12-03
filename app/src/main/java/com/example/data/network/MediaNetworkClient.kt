package com.example.data.network

import android.content.Context
import android.content.SharedPreferences
import com.example.data.network.smartconnect.SmartDnsResolver
import com.example.data.network.smartconnect.SmartNetworkMonitor
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

/**
 * Centralized media-only HTTP/OkHttp networking layer for Soyken Play
 * (M3U playlist downloads, channel logo fetching, stream probing, and ExoPlayer playback).
 *
 * All clients created via [createHttpClient] and [createProbeHttpClient] bind to [mediaDns],
 * which dynamically delegates to the active resolver registered via [setDnsResolver].
 * Calling [setDnsResolver] updates BOTH existing and newly created media OkHttpClients
 * without affecting Firebase, Google Play Billing, Google Sign-In, App Check, or Watch Party.
 */
object MediaNetworkClient {

    private const val STREAM_SO_RCVBUF_BYTES = 512 * 1024
    private const val PREFS_NAME = "soyken_play_prefs"

    internal val LEGACY_DNS_PREF_KEYS: Set<String> = setOf(
        "dns_mode",
        "dns_provider",
        "dns_server",
        "dns_primary",
        "dns_secondary",
        "custom_dns",
        "custom_dns_host",
        "custom_dns_url",
        "custom_dns_primary",
        "custom_dns_secondary",
        "doh_url",
        "doh_enabled",
        "dot_host",
        "dot_enabled",
        "private_dns_mode",
        "smart_dns_enabled",
        "smart_connect_dns_mode",
        "dns_cache"
    )

    @Volatile
    private var dnsResolver: Dns = Dns.SYSTEM

    private val smartConnectAttached = AtomicBoolean(false)

    @Volatile
    private var transportTelemetryCallback: (
        host: String,
        address: InetAddress?,
        tcpSucceeded: Boolean,
        tlsAttempted: Boolean,
        tlsSucceeded: Boolean,
        failure: Throwable?,
        explicitMeta: com.example.data.network.smartconnect.SmartDnsResolverEngine.LastResolutionMeta?
    ) -> Unit = { _, _, _, _, _, _, _ -> }

    @Volatile
    private var verifiedMediaCallback: (
        host: String,
        httpStatusCode: Int,
        bytesReceived: Long,
        address: InetAddress?,
        tlsAttempted: Boolean,
        tlsSucceeded: Boolean,
        explicitMeta: com.example.data.network.smartconnect.SmartDnsResolverEngine.LastResolutionMeta?
    ) -> Unit = { _, _, _, _, _, _, _ -> }

    @Volatile
    private var lastResolutionLookup: (String) -> com.example.data.network.smartconnect.SmartDnsResolverEngine.LastResolutionMeta? =
        { SmartDnsResolver.engine.getLastResolutionMeta(it) }

    /**
     * Delegating [Dns] instance bound to all media [OkHttpClient] instances (both already-created
     * and future instances). Delegates directly to [dnsResolver].
     */
    val mediaDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            return dnsResolver.lookup(hostname)
        }
    }

    fun currentDnsResolver(): Dns = dnsResolver

    /**
     * Single plug-in point for registering the active media-only [Dns] resolver.
     * Immediately takes effect for both existing and newly created media OkHttpClients.
     */
    fun setDnsResolver(resolver: Dns) {
        dnsResolver = resolver
    }

    /**
     * Resets media DNS resolution back to Android's default [Dns.SYSTEM].
     */
    fun resetToSystemDns() {
        dnsResolver = Dns.SYSTEM
    }

    /**
     * Activates **Soyken Smart Connect** on the centralized media network stack:
     * - Registers [SmartDnsResolver] via [setDnsResolver]
     * - Connects per-hop OkHttp transport + verified-media telemetry to [SmartDnsResolver.engine]
     * - Hooks [SmartNetworkMonitor] epoch changes to evict idle sockets and refresh stream profiles
     */
    fun attachSmartConnect(context: Context) {
        SmartNetworkMonitor.start(context)
        setDnsResolver(SmartDnsResolver)
        transportTelemetryCallback = { host, addr, tcpOk, tlsAttempted, tlsOk, failure, meta ->
            SmartDnsResolver.engine.recordRealMediaConnectionResult(
                host = host,
                connectedAddress = addr,
                tcpSucceeded = tcpOk,
                tlsAttempted = tlsAttempted,
                tlsSucceeded = tlsOk,
                failureThrowable = failure,
                mediaBytesVerified = false,
                explicitMeta = meta
            )
        }
        verifiedMediaCallback = { host, statusCode, bytes, addr, tlsAttempted, tlsOk, meta ->
            SmartDnsResolver.engine.recordVerifiedMediaStreamSuccess(
                host = host,
                httpStatusCode = statusCode,
                bytesReceived = bytes,
                connectedAddress = addr,
                tlsAttempted = tlsAttempted,
                tlsSucceeded = tlsOk,
                explicitMeta = meta
            )
        }
        if (smartConnectAttached.compareAndSet(false, true)) {
            SmartNetworkMonitor.addEpochChangeListener { newSnapshot ->
                SmartDnsResolver.onNetworkEpochChanged(newSnapshot)
                cancelActiveMediaCallsAndEvictPools()
                StreamAccelerator.onNetworkChanged()
            }
            // Launch non-blocking, low-cost background DNS speed benchmark at startup
            // (never blocks app launch or first stream connection).
            SmartDnsResolver.triggerBackgroundBenchmark(SmartNetworkMonitor.currentSnapshot)
        }
    }

    /**
     * Reports genuine media payload reception (HTTP 2xx + non-zero stream bytes) from
     * [MediaOkHttpDataSource] so continuous live MPEG-TS streams also verify their active DNS
     * provider without waiting for stream termination.
     */
    fun reportVerifiedMediaBytes(
        host: String,
        httpStatusCode: Int,
        bytesReceived: Long,
        tlsAttempted: Boolean = false,
        tlsSucceeded: Boolean = false
    ) {
        if (host.isBlank() || httpStatusCode !in 200..299 || bytesReceived <= 0L) return
        val currentEpoch = SmartNetworkMonitor.currentEpoch
        val meta = lastResolutionLookup(host)?.takeIf {
            it.normalizedHost.equals(host.trim().trimEnd('.'), ignoreCase = true) &&
                it.epoch == currentEpoch
        }
        verifiedMediaCallback(
            host,
            httpStatusCode,
            bytesReceived,
            null,
            tlsAttempted,
            tlsSucceeded,
            meta
        )
    }

    val sharedConnectionPool: ConnectionPool by lazy {
        ConnectionPool(32, 5, TimeUnit.MINUTES)
    }

    private val isolatedAttemptPools = java.util.concurrent.CopyOnWriteArrayList<ConnectionPool>()

    fun evictIdleConnections() {
        runCatching { sharedConnectionPool.evictAll() }
        for (pool in isolatedAttemptPools) {
            runCatching { pool.evictAll() }
        }
    }

    /**
     * Cancels stale in-flight media requests and evicts pooled TCP/TLS sockets so a
     * Smart Connect 2.0 DNS rotation NEVER reuses sockets from a previously failed provider/IP.
     */
    fun cancelActiveMediaCallsAndEvictPools() {
        runCatching { sharedStreamingDispatcher.cancelAll() }
        runCatching { sharedConnectionPool.evictAll() }
        for (pool in isolatedAttemptPools) {
            runCatching { pool.evictAll() }
        }
        while (isolatedAttemptPools.size > 6) {
            runCatching { isolatedAttemptPools.removeAt(0) }
        }
    }

    /**
     * Thread-safe cookie jar shared across M3U playlist imports, StreamProbe, and ExoPlayer
     * so IPTV session cookies (`Set-Cookie` on 302 redirects) persist across HLS `.ts` segments
     * while strictly enforcing RFC 6265 domain, path, secure, and expiry rules via [Cookie.matches].
     */
    val sharedCookieJar: CookieJar = object : CookieJar {
        private val store = ConcurrentHashMap<String, MutableList<Cookie>>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val hostKey = url.host.lowercase()
            store.compute(hostKey) { _, existing ->
                val list = existing ?: mutableListOf()
                synchronized(list) {
                    for (incoming in cookies) {
                        list.removeAll { it.name == incoming.name && it.path == incoming.path }
                        if (incoming.expiresAt > System.currentTimeMillis()) {
                            list.add(incoming)
                        }
                    }
                }
                list
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            val result = mutableListOf<Cookie>()
            for ((_, bucket) in store) {
                synchronized(bucket) {
                    bucket.removeAll { it.expiresAt <= now }
                    for (cookie in bucket) {
                        if (cookie.matches(url)) {
                            result.add(cookie)
                        }
                    }
                }
            }
            return result
        }
    }

    /**
     * Guards cross-origin redirects so sensitive `Authorization` and manual `Cookie` headers
     * from an initial request are NEVER leaked to a different host, scheme, or port.
     */
    internal val crossOriginSensitiveHeaderGuard = Interceptor { chain ->
        val req = chain.request()
        val initialOrigin = req.tag(OriginHeaderTag::class.java)
        val cleanReq = if (initialOrigin != null && !sameOrigin(initialOrigin.url, req.url)) {
            req.newBuilder()
                .removeHeader("Authorization")
                .removeHeader("Proxy-Authorization")
                .removeHeader("Cookie")
                .build()
        } else {
            req
        }
        chain.proceed(cleanReq)
    }

    private class OriginHeaderTag(val url: HttpUrl)

    private val originTaggingInterceptor = Interceptor { chain ->
        val original = chain.request()
        val tagged = if (original.tag(OriginHeaderTag::class.java) == null &&
            (original.header("Authorization") != null || original.header("Cookie") != null)
        ) {
            original.newBuilder()
                .tag(OriginHeaderTag::class.java, OriginHeaderTag(original.url))
                .build()
        } else {
            original
        }
        chain.proceed(tagged)
    }

    internal fun sameOrigin(a: HttpUrl, b: HttpUrl): Boolean {
        return a.host.equals(b.host, ignoreCase = true) &&
            a.port == b.port &&
            a.scheme.equals(b.scheme, ignoreCase = true)
    }

    private fun createMediaTelemetryListenerFactory(
        enableMediaProfilePromotion: Boolean
    ): EventListener.Factory = EventListener.Factory {
        object : EventListener() {
            private var currentHopHost: String? = null
            private var currentHopEpoch: Long = -1L
            private var currentHopMeta: com.example.data.network.smartconnect.SmartDnsResolverEngine.LastResolutionMeta? = null
            private var currentHopAddress: InetAddress? = null
            private var sawTlsHandshake = false
            private var tlsVerified = false
            private var lastResponseCode = -1
            private var lastResponseHost: String? = null

            private fun resolveMatchingHopMeta(targetHost: String): com.example.data.network.smartconnect.SmartDnsResolverEngine.LastResolutionMeta? {
                val liveEpoch = SmartNetworkMonitor.currentEpoch
                val normalizedTarget = targetHost.trim().trimEnd('.')
                val captured = currentHopMeta
                if (captured != null &&
                    currentHopEpoch == liveEpoch &&
                    captured.epoch == liveEpoch &&
                    captured.normalizedHost.equals(normalizedTarget, ignoreCase = true)
                ) {
                    return captured
                }
                return lastResolutionLookup(targetHost)?.takeIf {
                    it.epoch == liveEpoch && it.normalizedHost.equals(normalizedTarget, ignoreCase = true)
                }
            }

            override fun dnsStart(call: Call, domainName: String) {
                currentHopHost = domainName
                currentHopEpoch = SmartNetworkMonitor.currentEpoch
                currentHopMeta = null
                currentHopAddress = null
                sawTlsHandshake = false
                tlsVerified = false
            }

            override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
                val liveEpoch = SmartNetworkMonitor.currentEpoch
                currentHopHost = domainName
                currentHopEpoch = liveEpoch
                val normalizedDomain = domainName.trim().trimEnd('.')
                currentHopMeta = lastResolutionLookup(domainName)?.takeIf {
                    it.epoch == liveEpoch && it.normalizedHost.equals(normalizedDomain, ignoreCase = true)
                }
            }

            override fun connectStart(
                call: Call,
                inetSocketAddress: InetSocketAddress,
                proxy: Proxy
            ) {
                currentHopAddress = inetSocketAddress.address
                sawTlsHandshake = false
                tlsVerified = false
            }

            override fun secureConnectStart(call: Call) {
                sawTlsHandshake = true
            }

            override fun secureConnectEnd(call: Call, handshake: Handshake?) {
                tlsVerified = handshake != null
            }

            override fun connectEnd(
                call: Call,
                inetSocketAddress: InetSocketAddress,
                proxy: Proxy,
                protocol: Protocol?
            ) {
                currentHopAddress = inetSocketAddress.address
                val host = currentHopHost ?: call.request().url.host
                val matchedMeta = resolveMatchingHopMeta(host)
                // Record transport state only; NEVER promote DNS provider until HTTP 2xx + media bytes!
                transportTelemetryCallback(
                    host,
                    inetSocketAddress.address,
                    true,
                    sawTlsHandshake,
                    tlsVerified,
                    null,
                    matchedMeta
                )
            }

            override fun connectFailed(
                call: Call,
                inetSocketAddress: InetSocketAddress,
                proxy: Proxy,
                protocol: Protocol?,
                ioe: IOException
            ) {
                val host = currentHopHost ?: call.request().url.host
                val matchedMeta = resolveMatchingHopMeta(host)
                transportTelemetryCallback(
                    host,
                    inetSocketAddress.address,
                    false,
                    sawTlsHandshake,
                    false,
                    ioe,
                    matchedMeta
                )
            }

            override fun responseHeadersEnd(call: Call, response: Response) {
                lastResponseCode = response.code
                lastResponseHost = response.request.url.host
            }

            override fun responseBodyEnd(call: Call, byteCount: Long) {
                // Only genuine ExoPlayer media clients promote VerifiedHostProfile entries;
                // concurrent logo (Coil), M3U playlist, and StreamProbe requests never pollute
                // or cross-attribute media host profiles.
                if (!enableMediaProfilePromotion) return
                val status = lastResponseCode
                val host = lastResponseHost ?: currentHopHost ?: call.request().url.host
                if (status in 200..299 && byteCount > 0L) {
                    val meta = resolveMatchingHopMeta(host) ?: return
                    verifiedMediaCallback(
                        host,
                        status,
                        byteCount,
                        currentHopAddress,
                        sawTlsHandshake,
                        tlsVerified,
                        meta
                    )
                }
            }
        }
    }

    /**
     * Tuned TCP [SocketFactory] for M3U playlists and live/VOD media segments:
     * - `tcpNoDelay = true`: disables Nagle buffering for fast segment requests
     * - `keepAlive = true`: keeps persistent streaming sockets healthy
     * - `receiveBufferSize = 512 KB`: widens TCP receive window for high-bitrate playback
     */
    val highThroughputSocketFactory: SocketFactory = object : SocketFactory() {
        private val delegate = getDefault()

        private fun tune(socket: Socket): Socket {
            runCatching { socket.tcpNoDelay = true }
            runCatching { socket.keepAlive = true }
            runCatching { socket.receiveBufferSize = STREAM_SO_RCVBUF_BYTES }
            return socket
        }

        override fun createSocket(): Socket = tune(delegate.createSocket())

        override fun createSocket(host: String?, port: Int): Socket =
            tune(delegate.createSocket(host, port))

        override fun createSocket(
            host: String?,
            port: Int,
            localHost: InetAddress?,
            localPort: Int
        ): Socket = tune(delegate.createSocket(host, port, localHost, localPort))

        override fun createSocket(host: InetAddress?, port: Int): Socket =
            tune(delegate.createSocket(host, port))

        override fun createSocket(
            address: InetAddress?,
            port: Int,
            localAddress: InetAddress?,
            localPort: Int
        ): Socket = tune(delegate.createSocket(address, port, localAddress, localPort))
    }

    private val sharedStreamingDispatcher: Dispatcher by lazy {
        Dispatcher().apply {
            maxRequests = 128
            maxRequestsPerHost = 32
        }
    }

    /**
     * Creates a standard media [OkHttpClient] backed by [mediaDns], shared session cookies,
     * cross-origin sensitive header protection, real TCP/TLS connection telemetry, HTTP/HTTPS
     * redirect support, and standard platform TLS certificate & hostname verification.
     */
    fun createHttpClient(
        connectTimeoutMs: Long = 6_000L,
        readTimeoutMs: Long = 15_000L,
        customDispatcher: Dispatcher? = null,
        enableMediaProfilePromotion: Boolean = false
    ): OkHttpClient {
        return OkHttpClient.Builder()
            .dns(mediaDns)
            .eventListenerFactory(createMediaTelemetryListenerFactory(enableMediaProfilePromotion))
            .addInterceptor(originTaggingInterceptor)
            .addNetworkInterceptor(crossOriginSensitiveHeaderGuard)
            .socketFactory(highThroughputSocketFactory)
            .dispatcher(customDispatcher ?: sharedStreamingDispatcher)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .cookieJar(sharedCookieJar)
            .connectionPool(sharedConnectionPool)
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Creates an isolated media [OkHttpClient] backed by a brand-new [ConnectionPool] and
     * dedicated [Dispatcher] for a Smart Connect 2.0 DNS rotation attempt.
     * Guarantees OkHttp NEVER reuses stale sockets from the previous failed DNS provider/IP,
     * while preserving original URL, Host/SNI, RFC 6265 cookies, and same-origin headers.
     */
    fun createIsolatedMediaAttemptClient(
        connectTimeoutMs: Long = 6_000L,
        readTimeoutMs: Long = 15_000L,
        callTimeoutMs: Long = 0L,
        dnsOverride: Dns? = null,
        enableMediaProfilePromotion: Boolean = true
    ): OkHttpClient {
        val freshPool = ConnectionPool(4, 1, TimeUnit.MINUTES)
        isolatedAttemptPools.add(freshPool)
        val freshDispatcher = Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 6
        }
        return OkHttpClient.Builder()
            .dns(dnsOverride ?: mediaDns)
            .eventListenerFactory(createMediaTelemetryListenerFactory(enableMediaProfilePromotion))
            .addInterceptor(originTaggingInterceptor)
            .addNetworkInterceptor(crossOriginSensitiveHeaderGuard)
            .socketFactory(highThroughputSocketFactory)
            .dispatcher(freshDispatcher)
            .protocols(listOf(Protocol.HTTP_2, Protocol.HTTP_1_1))
            .cookieJar(sharedCookieJar)
            .connectionPool(freshPool)
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .build()
    }

    /**
     * Creates a fail-fast [OkHttpClient] for stream format probing, sharing [mediaDns],
     * [sharedCookieJar], [sharedConnectionPool], and connection telemetry.
     */
    fun createProbeHttpClient(
        connectTimeoutMs: Long = 3_000L,
        readTimeoutMs: Long = 3_500L,
        callTimeoutMs: Long = 5_000L
    ): OkHttpClient {
        return OkHttpClient.Builder()
            .dns(mediaDns)
            .eventListenerFactory(createMediaTelemetryListenerFactory(enableMediaProfilePromotion = false))
            .addInterceptor(originTaggingInterceptor)
            .addNetworkInterceptor(crossOriginSensitiveHeaderGuard)
            .cookieJar(sharedCookieJar)
            .connectionPool(sharedConnectionPool)
            .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
            .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(false)
            .build()
    }

    /**
     * Safely removes any legacy custom-DNS preference keys from `soyken_play_prefs` without
     * touching playlists, favorites, playback history, theme, notifications, Turbo, PiP,
     * Premium, or Watch Party preferences.
     */
    fun cleanupLegacyDnsPreferences(context: Context): Set<String> {
        return runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            cleanupLegacyDnsPreferences(prefs)
        }.getOrDefault(emptySet())
    }

    fun cleanupLegacyDnsPreferences(prefs: SharedPreferences): Set<String> {
        val existingKeys = prefs.all.keys
        val keysToRemove = findLegacyDnsKeys(existingKeys)
        if (keysToRemove.isEmpty()) return emptySet()
        val editor = prefs.edit()
        for (key in keysToRemove) {
            editor.remove(key)
        }
        editor.apply()
        return keysToRemove
    }

    internal fun findLegacyDnsKeys(existingKeys: Collection<String>): Set<String> {
        return existingKeys.filter { key ->
            val lower = key.lowercase()
            lower in LEGACY_DNS_PREF_KEYS ||
                lower.startsWith("dns_") ||
                lower.startsWith("custom_dns_") ||
                lower.startsWith("doh_") ||
                lower.startsWith("dot_")
        }.toSet()
    }

    internal fun extractHostFromUrl(url: String): String? {
        val schemeIdx = url.indexOf("://")
        if (schemeIdx == -1) return null
        val afterScheme = url.substring(schemeIdx + 3)
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        val hostPort = authority.substringAfterLast('@')
        if (hostPort.startsWith("[")) {
            val closeIdx = hostPort.indexOf(']')
            return if (closeIdx > 0) hostPort.substring(0, closeIdx + 1) else hostPort
        }
        return hostPort.substringBefore(':').takeIf { it.isNotBlank() }
    }

    internal fun isIpLiteral(host: String): Boolean {
        val clean = host.trim().removeSurrounding("[", "]")
        if (clean.isEmpty()) return false
        if (isIpv4Literal(clean)) return true
        return clean.contains(':')
    }

    private fun isIpv4Literal(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return false
            if (part.length > 1 && part[0] == '0') return false
            val octet = part.toIntOrNull() ?: return false
            if (octet !in 0..255) return false
        }
        return true
    }
}
