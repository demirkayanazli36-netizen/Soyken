package com.example.ui.components

import android.content.Context
import android.net.Uri
import com.example.data.network.MediaNetworkClient
import com.example.data.network.StreamDiagnostics
import com.example.data.network.StreamFailureDiagnosis
import com.example.data.parser.M3uParser
import com.example.data.parser.StreamFormatKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.SocketTimeoutException
import java.net.URI

internal data class ResolvedStreamCandidate(
    val url: String,
    val formatKind: StreamFormatKind,
    val userAgent: String,
    val customHeaders: Map<String, String>
)

internal data class ProbeResolutionResult(
    val resolved: ResolvedStreamCandidate? = null,
    val confirmedHttpStatus: Int? = null,
    val sslDiagnosis: StreamFailureDiagnosis? = null
)

object StreamProbe {

    const val UA_SMARTERS = "IPTVSmartersPlayer"
    const val UA_VLC = "VLC/3.0.20 LibVLC/3.0.20"
    const val UA_CHROME_ANDROID =
        "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    val UA_DALVIK: String =
        System.getProperty("http.agent")?.takeIf { it.isNotBlank() }
            ?: "Dalvik/2.1.0 (Linux; U; Android 14; Pixel 8 Build/UQ1A.240205.004)"

    private val DIRECT_M3U8_REGEX =
        Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
    private val DIRECT_MPD_REGEX =
        Regex("""https?://[^\s"'<>\\]+\.mpd[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
    private val DIRECT_VOD_REGEX =
        Regex("""https?://[^\s"'<>\\]+\.(?:mp4|mkv|webm|m4v)(?:[?#][^\s"'<>\\]*)?""", RegexOption.IGNORE_CASE)
    private val PLAYER_SOURCE_PROP_REGEX =
        Regex("""(?:file|source|src|stream|streamUrl|hls|url)\s*[:=]\s*["'](https?://[^"'\s<>]+)["']""", RegexOption.IGNORE_CASE)
    private val IFRAME_SRC_REGEX =
        Regex("""<iframe[^>]+src\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    private val HLS_URI_ATTR_REGEX =
        Regex("""URI="([^"]+)"""")

    private const val PROBE_TOTAL_BUDGET_MS = 10_000L

    private val probeClient: OkHttpClient by lazy {
        MediaNetworkClient.createProbeHttpClient(
            connectTimeoutMs = 3_000L,
            readTimeoutMs = 3_500L,
            callTimeoutMs = 5_000L
        )
    }

    /**
     * Immediately cancels all active StreamProbe OkHttp calls (e.g. on shared 45s recovery
     * budget exhaustion, channel switch, or player disposal).
     */
    fun cancelActiveProbes() {
        runCatching { probeClient.dispatcher.cancelAll() }
    }

    fun extractOrigin(url: String): String? {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd == -1) return null
        val pathStart = url.indexOf('/', schemeEnd + 3)
        return if (pathStart == -1) url else url.substring(0, pathStart)
    }

    private fun unescapeWebString(raw: String): String {
        return raw
            .replace("""\/""", "/")
            .replace("""\u0026""", "&", ignoreCase = true)
            .replace("""\u003d""", "=", ignoreCase = true)
            .replace("&amp;", "&", ignoreCase = true)
    }

    /**
     * Extracts embedded HLS (.m3u8), DASH (.mpd), or progressive (.mp4/.mkv) stream URLs
     * from HTML player wrappers (JWPlayer, PlayerJS, Clappr, HTML5 video) or JSON responses.
     */
    fun extractEmbeddedStreamFromText(
        rawText: String,
        baseUrl: String
    ): Pair<String, StreamFormatKind>? {
        if (rawText.isBlank()) return null
        val unescaped = unescapeWebString(rawText)

        DIRECT_M3U8_REGEX.find(unescaped)?.value?.let { found ->
            return M3uParser.sanitizeUrlPart(found.trimEnd(',', ';', ')')) to StreamFormatKind.HLS
        }

        DIRECT_MPD_REGEX.find(unescaped)?.value?.let { found ->
            return M3uParser.sanitizeUrlPart(found.trimEnd(',', ';', ')')) to StreamFormatKind.DASH
        }

        DIRECT_VOD_REGEX.find(unescaped)?.value?.let { found ->
            val cleaned = M3uParser.sanitizeUrlPart(found.trimEnd(',', ';', ')'))
            val lower = cleaned.lowercase()
            if (!lower.endsWith(".jpg") && !lower.endsWith(".png") && !lower.endsWith(".js")) {
                return cleaned to StreamFormatKind.AUTO
            }
        }

        for (match in PLAYER_SOURCE_PROP_REGEX.findAll(unescaped)) {
            val candidate = M3uParser.sanitizeUrlPart(match.groupValues[1])
            val lower = candidate.lowercase()
            if (lower.endsWith(".jpg") || lower.endsWith(".png") || lower.endsWith(".css") ||
                lower.endsWith(".js") || lower.endsWith(".svg") || lower.endsWith(".ico")
            ) {
                continue
            }
            val resolved = resolveRelativeUrl(baseUrl, candidate) ?: continue
            val kind = when {
                lower.contains(".m3u8") -> StreamFormatKind.HLS
                lower.contains(".mpd") -> StreamFormatKind.DASH
                else -> StreamFormatKind.AUTO
            }
            return resolved to kind
        }

        return null
    }

    fun extractIframeSrcFromHtml(rawHtml: String, baseUrl: String): String? {
        val unescaped = unescapeWebString(rawHtml)
        val match = IFRAME_SRC_REGEX.find(unescaped) ?: return null
        val src = match.groupValues[1].trim()
        if (src.isEmpty() || src.startsWith("javascript:", ignoreCase = true) || src.startsWith("about:", ignoreCase = true)) {
            return null
        }
        return resolveRelativeUrl(baseUrl, src)
    }

    fun resolveRelativeUrl(baseUrl: String, ref: String): String? {
        val trimmedRef = M3uParser.sanitizeUrlPart(ref)
        if (trimmedRef.startsWith("http://", ignoreCase = true) ||
            trimmedRef.startsWith("https://", ignoreCase = true)
        ) {
            return trimmedRef
        }
        return try {
            val okBase = baseUrl.toHttpUrlOrNull()
            if (okBase != null) {
                okBase.resolve(trimmedRef)?.toString()
            } else {
                URI(baseUrl).resolve(trimmedRef).toString()
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Strips leading whitespace/BOM before `#EXTM3U` and rewrites relative segment/variant URIs
     * to absolute URLs against `baseManifestUrl`.
     */
    fun rewriteHlsManifestToAbsolute(manifestContent: String, baseManifestUrl: String): String {
        val idx = manifestContent.indexOf("#EXTM3U", ignoreCase = true)
        val cleanStart = if (idx >= 0) manifestContent.substring(idx) else manifestContent
        val lines = cleanStart.lines()
        return lines.joinToString("\n") { line ->
            val t = line.trim()
            when {
                t.isEmpty() -> ""
                t.startsWith("#") -> {
                    HLS_URI_ATTR_REGEX.replace(t) { m ->
                        val resolved = resolveRelativeUrl(baseManifestUrl, m.groupValues[1]) ?: m.groupValues[1]
                        """URI="$resolved""""
                    }
                }
                else -> resolveRelativeUrl(baseManifestUrl, t) ?: t
            }
        }
    }

    fun detectBinaryFormat(bytes: ByteArray, length: Int): StreamFormatKind? {
        if (length < 4) return null

        // MPEG-TS sync byte 0x47 ('G') every 188 bytes
        if (bytes[0] == 0x47.toByte() && (length < 189 || bytes[188] == 0x47.toByte())) {
            return StreamFormatKind.MPEG_TS
        }
        for (offset in 0 until minOf(length - 188, 376)) {
            if (bytes[offset] == 0x47.toByte() && bytes[offset + 188] == 0x47.toByte()) {
                return StreamFormatKind.MPEG_TS
            }
        }

        // ISO-BMFF / MP4 ('ftyp', 'moov', 'styp', 'mdat' at offset 4..7)
        if (length >= 8) {
            val box = String(bytes, 4, 4, Charsets.ISO_8859_1)
            if (box == "ftyp" || box == "moov" || box == "styp" || box == "mdat" || box == "free") {
                return StreamFormatKind.AUTO
            }
        }

        // Matroska / WebM EBML header: 1A 45 DF A3
        if (bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() &&
            bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte()
        ) {
            return StreamFormatKind.AUTO
        }

        // FLV ('FLV') or RIFF/AVI ('RIFF') or Ogg ('OggS') or ID3 ('ID3')
        val magic3 = String(bytes, 0, 3, Charsets.ISO_8859_1)
        val magic4 = String(bytes, 0, 4, Charsets.ISO_8859_1)
        if (magic3 == "FLV" || magic3 == "ID3" || magic4 == "RIFF" || magic4 == "OggS") {
            return StreamFormatKind.AUTO
        }

        return null
    }

    internal suspend fun resolveFallbackStream(
        context: Context,
        rawStreamUrl: String,
        maxBudgetMs: Long = PROBE_TOTAL_BUDGET_MS
    ): ProbeResolutionResult = withContext(Dispatchers.IO) {
        val reqInfo = M3uParser.extractStreamRequestInfo(rawStreamUrl)
        val endpoints = M3uParser.buildPlaybackEndpoints(rawStreamUrl)
        if (endpoints.isEmpty()) return@withContext ProbeResolutionResult()

        val effectiveBudgetMs = maxBudgetMs.coerceIn(500L, PROBE_TOTAL_BUDGET_MS)
        val probeStartMs = System.currentTimeMillis()
        var bestPrimaryStatus: Int? = null

        val result = try {
            withTimeoutOrNull(effectiveBudgetMs) {
                // Probe distinct candidate URLs, prioritizing non-synthetic URLs first (strictly bounded)
                val orderedProbeUrls = (
                    endpoints.filter { !it.isSyntheticFallback }.map { it.url to false } +
                        endpoints.filter { it.isSyntheticFallback }.map { it.url to true }
                    ).distinctBy { it.first }.take(5)

                val userAgentProfiles = buildList {
                    reqInfo.customUserAgent?.takeIf { it.isNotBlank() }?.let { add(it to false) }
                    add(UA_SMARTERS to false)
                    add(UA_CHROME_ANDROID to true) // Includes Referer + Origin
                    add(UA_VLC to false)
                }.distinctBy { it.first }.take(3)

                val deadOrigins = HashSet<String>()
                val liveOrigins = HashSet<String>()

                for ((probeUrl, isSynthetic) in orderedProbeUrls) {
                    coroutineContext.ensureActive()
                    if (System.currentTimeMillis() - probeStartMs >= effectiveBudgetMs) break
                    val origin = extractOrigin(probeUrl)
                    if (origin != null && origin in deadOrigins) continue
                    var sawOriginFailure = false

                    for ((ua, addBrowserReferer) in userAgentProfiles) {
                        coroutineContext.ensureActive()
                        if (sawOriginFailure || System.currentTimeMillis() - probeStartMs >= effectiveBudgetMs) break

                val headers = LinkedHashMap<String, String>()
                headers["Accept"] = "*/*"
                if (addBrowserReferer && origin != null) {
                    headers["Referer"] = "$origin/"
                    headers["Origin"] = origin
                }
                headers.putAll(reqInfo.customHeaders)

                val requestBuilder = Request.Builder()
                    .url(probeUrl)
                    .header("User-Agent", ua)
                for ((k, v) in headers) {
                    requestBuilder.header(k, v)
                }

                try {
                    probeClient.newCall(requestBuilder.build()).execute().use { resp ->
                        val code = resp.code
                        if (origin != null) {
                            liveOrigins.add(origin)
                        }
                        if (!isSynthetic) {
                            if (bestPrimaryStatus == null || (bestPrimaryStatus == 404 && code != 404)) {
                                bestPrimaryStatus = code
                            }
                        }

                        if (!resp.isSuccessful) {
                            StreamDiagnostics.logHttpFailure(
                                stage = "probe_http_status",
                                rawUrl = probeUrl,
                                responseCode = code,
                                userAgent = ua
                            )
                            if (code == 429) {
                                val retryAfterMs = com.example.data.network.smartconnect.SmartDnsResolver.recoveryController
                                    .parseRetryAfterHeaderMs(resp.header("Retry-After"))
                                if (retryAfterMs != null && retryAfterMs > 0L) {
                                    com.example.data.network.smartconnect.SmartDnsResolver.recoveryController
                                        .recordRateLimitCooldown(MediaNetworkClient.extractHostFromUrl(probeUrl), retryAfterMs)
                                }
                                return@withTimeoutOrNull ProbeResolutionResult(
                                    resolved = null,
                                    confirmedHttpStatus = 429
                                )
                            }
                            return@use
                        }

                        val finalUrl = resp.request.url.toString()
                        val contentType = resp.header("Content-Type")
                        StreamDiagnostics.logHttpOpenSuccess(
                            requestedUrl = probeUrl,
                            finalUrl = finalUrl,
                            responseCode = code,
                            contentType = contentType,
                            userAgent = ua
                        )
                        val finalOrigin = extractOrigin(finalUrl) ?: origin
                        val resolvedHeaders = LinkedHashMap(headers)
                        if (finalOrigin != null && "Referer" !in resolvedHeaders && addBrowserReferer) {
                            resolvedHeaders["Referer"] = "$finalOrigin/"
                        }

                        val stream = resp.body?.byteStream() ?: return@use
                        val buffer = ByteArray(24 * 1024)
                        var totalRead = 0
                        while (totalRead < buffer.size) {
                            val n = stream.read(buffer, totalRead, buffer.size - totalRead)
                            if (n <= 0) break
                            totalRead += n
                            // 4 KB is sufficient if binary sync bytes are already clear
                            if (totalRead >= 4096 && detectBinaryFormat(buffer, totalRead) != null) {
                                break
                            }
                        }

                        if (totalRead <= 0) return@use

                        // 1. Check binary container signatures first
                        val binaryFormat = detectBinaryFormat(buffer, totalRead)
                        if (binaryFormat != null) {
                            return@withTimeoutOrNull ProbeResolutionResult(
                                resolved = ResolvedStreamCandidate(
                                    url = finalUrl,
                                    formatKind = binaryFormat,
                                    userAgent = ua,
                                    customHeaders = resolvedHeaders
                                ),
                                confirmedHttpStatus = 200
                            )
                        }

                        val textSample = String(buffer, 0, totalRead, Charsets.UTF_8)
                        val trimmedSample = textSample.trimStart('\uFEFF', ' ', '\t', '\r', '\n')

                        // 2. Check HLS (#EXTM3U) manifest (even with Content-Type: text/html or leading whitespace)
                        if (trimmedSample.startsWith("#EXTM3U", ignoreCase = true)) {
                            val hasLeadingNoise = !textSample.startsWith("#EXTM3U", ignoreCase = true) &&
                                !textSample.startsWith("\uFEFF#EXTM3U", ignoreCase = true)
                            val isMasterOrVod = trimmedSample.contains("#EXT-X-STREAM-INF", ignoreCase = true) ||
                                trimmedSample.contains("#EXT-X-ENDLIST", ignoreCase = true)

                            if (hasLeadingNoise && isMasterOrVod && totalRead < buffer.size) {
                                val rewritten = rewriteHlsManifestToAbsolute(textSample, finalUrl)
                                val cacheFile = File(context.cacheDir, "soyken_resolved_stream.m3u8")
                                cacheFile.writeText(rewritten, Charsets.UTF_8)
                                return@withTimeoutOrNull ProbeResolutionResult(
                                    resolved = ResolvedStreamCandidate(
                                        url = Uri.fromFile(cacheFile).toString(),
                                        formatKind = StreamFormatKind.HLS,
                                        userAgent = ua,
                                        customHeaders = resolvedHeaders
                                    ),
                                    confirmedHttpStatus = 200
                                )
                            }

                            return@withTimeoutOrNull ProbeResolutionResult(
                                resolved = ResolvedStreamCandidate(
                                    url = finalUrl,
                                    formatKind = StreamFormatKind.HLS,
                                    userAgent = ua,
                                    customHeaders = resolvedHeaders
                                ),
                                confirmedHttpStatus = 200
                            )
                        }

                        // 3. Check MPEG-DASH (<MPD) manifest
                        if ((trimmedSample.startsWith("<?xml", ignoreCase = true) ||
                                trimmedSample.startsWith("<MPD", ignoreCase = true)) &&
                            trimmedSample.contains("<MPD", ignoreCase = true)
                        ) {
                            return@withTimeoutOrNull ProbeResolutionResult(
                                resolved = ResolvedStreamCandidate(
                                    url = finalUrl,
                                    formatKind = StreamFormatKind.DASH,
                                    userAgent = ua,
                                    customHeaders = resolvedHeaders
                                ),
                                confirmedHttpStatus = 200
                            )
                        }

                        // 4. Check HTML / JSON wrapper for embedded .m3u8, .mpd, or .mp4 stream URL
                        extractEmbeddedStreamFromText(textSample, finalUrl)?.let { (embeddedUrl, embeddedKind) ->
                            val embedHeaders = LinkedHashMap(resolvedHeaders)
                            if (finalOrigin != null) {
                                embedHeaders["Referer"] = "$finalOrigin/"
                                embedHeaders["Origin"] = finalOrigin
                            }
                            return@withTimeoutOrNull ProbeResolutionResult(
                                resolved = ResolvedStreamCandidate(
                                    url = embeddedUrl,
                                    formatKind = embeddedKind,
                                    userAgent = UA_CHROME_ANDROID,
                                    customHeaders = embedHeaders
                                ),
                                confirmedHttpStatus = 200
                            )
                        }

                        // 5. Follow 1-hop <iframe src="..."> player embed if present
                        val iframeUrl = extractIframeSrcFromHtml(textSample, finalUrl)
                        if (iframeUrl != null) {
                            val iframeReq = Request.Builder()
                                .url(iframeUrl)
                                .header("User-Agent", UA_CHROME_ANDROID)
                                .header("Accept", "*/*")
                                .apply {
                                    if (finalOrigin != null) header("Referer", finalUrl)
                                }
                                .build()
                            runCatching {
                                probeClient.newCall(iframeReq).execute().use { iframeResp ->
                                    if (iframeResp.isSuccessful) {
                                        val iframeBody = iframeResp.body?.string().orEmpty()
                                        val iframeFinalUrl = iframeResp.request.url.toString()
                                        extractEmbeddedStreamFromText(iframeBody, iframeFinalUrl)?.let { (embUrl, embKind) ->
                                            val iframeOrigin = extractOrigin(iframeFinalUrl) ?: finalOrigin
                                            val embHeaders = LinkedHashMap<String, String>()
                                            embHeaders["Accept"] = "*/*"
                                            if (iframeOrigin != null) {
                                                embHeaders["Referer"] = "$iframeOrigin/"
                                                embHeaders["Origin"] = iframeOrigin
                                            }
                                            return@withTimeoutOrNull ProbeResolutionResult(
                                                resolved = ResolvedStreamCandidate(
                                                    url = embUrl,
                                                    formatKind = embKind,
                                                    userAgent = UA_CHROME_ANDROID,
                                                    customHeaders = embHeaders
                                                ),
                                                confirmedHttpStatus = 200
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        // 6. Fall back to HTTP Content-Type header if server served an unambiguous media MIME
                        val headerFormat = StreamDiagnostics.detectFormatFromUrlAndContentType(finalUrl, contentType)
                        if (!contentType.isNullOrBlank() && headerFormat != StreamFormatKind.AUTO) {
                            return@withTimeoutOrNull ProbeResolutionResult(
                                resolved = ResolvedStreamCandidate(
                                    url = finalUrl,
                                    formatKind = headerFormat,
                                    userAgent = ua,
                                    customHeaders = resolvedHeaders
                                ),
                                confirmedHttpStatus = 200
                            )
                        }
                    }
                } catch (e: Exception) {
                    StreamDiagnostics.logHttpFailure(
                        stage = "probe_io",
                        rawUrl = probeUrl,
                        throwable = e,
                        userAgent = ua
                    )
                    val diagnosis = StreamDiagnostics.classifyThrowable(e)
                    if (diagnosis.isSslError) {
                        return@withTimeoutOrNull ProbeResolutionResult(
                            resolved = null,
                            confirmedHttpStatus = bestPrimaryStatus,
                            sslDiagnosis = diagnosis
                        )
                    }
                    val isOriginUnreachable = diagnosis.isConnectRefused ||
                        diagnosis.isDnsError ||
                        (e is SocketTimeoutException && (origin == null || origin !in liveOrigins))
                    if (isOriginUnreachable) {
                        sawOriginFailure = true
                        if (origin != null) {
                            deadOrigins.add(origin)
                        }
                    }
                }
            }
        }

            ProbeResolutionResult(
                resolved = null,
                confirmedHttpStatus = bestPrimaryStatus
            )
        }
        } finally {
            cancelActiveProbes()
        }

        result ?: ProbeResolutionResult(
            resolved = null,
            confirmedHttpStatus = bestPrimaryStatus
        )
    }
}
