package com.example.data.network

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import com.example.data.parser.M3uParser
import com.example.data.parser.StreamFormatKind
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

enum class StreamFailureCategory {
    SSL_ERROR,
    DNS_ERROR,
    CONNECT_REFUSED,
    TIMEOUT,
    HTTP_ERROR,
    CONTAINER_OR_MANIFEST,
    CODEC_ERROR,
    NETWORK_IO,
    UNKNOWN
}

data class StreamFailureDiagnosis(
    val category: StreamFailureCategory,
    val title: String,
    val userMessage: String,
    val rootCauseClass: String,
    val rootCauseSummary: String,
    val httpStatusCode: Int? = null,
    val isSslError: Boolean = false,
    val isDnsError: Boolean = false,
    val isConnectRefused: Boolean = false,
    val isTimeout: Boolean = false,
    val isContainerOrManifest: Boolean = false
)

/**
 * Centralized, credential-safe playback diagnostics and format classification helper.
 * Masks credentials (Xtream path username/password, Basic Auth, query tokens/passwords,
 * and pipe headers) before emitting structured Android Logcat diagnostics.
 */
object StreamDiagnostics {

    const val TAG_PLAYER = "SoykenPlayer"
    const val TAG_HTTP = "SoykenHttp"

    private val XTREAM_TYPED_PATH_REGEX =
        Regex("^/(live|movie|series|timeshift)/([^/]+)/([^/]+)(/.*)?$", RegexOption.IGNORE_CASE)
    private val XTREAM_SHORT_PATH_REGEX =
        Regex("^/([^/]+)/([^/]+)/(\\d+(?:\\.[a-zA-Z0-9]+)?)$")
    private val SENSITIVE_QUERY_PARAM_REGEX =
        Regex(
            "(?i)(^|&)(username|user|password|pass|pwd|token|auth|key|apikey|api_key|sig|signature|wmsauthsign|mac|hash|secret)=([^&]*)"
        )
    private val INLINE_URL_REGEX = Regex("https?://[^\\s\"'<>)]+", RegexOption.IGNORE_CASE)

    /**
     * Masks usernames, passwords, tokens, and pipe auth headers inside a stream URL so diagnostic
     * logs expose only scheme, host, port, stream type/ID, and extension.
     */
    fun maskStreamUrl(rawUrl: String?): String {
        if (rawUrl.isNullOrBlank()) return "<empty>"
        val clean = rawUrl.trim().substringBefore('|')
        val schemeIdx = clean.indexOf("://")
        if (schemeIdx <= 0) {
            return "<non-url>"
        }

        val scheme = clean.substring(0, schemeIdx)
        val afterScheme = clean.substring(schemeIdx + 3)
        val pathStart = afterScheme.indexOf('/')
        val queryStartInAfter = afterScheme.indexOf('?')
        val authorityEnd = listOf(pathStart, queryStartInAfter)
            .filter { it >= 0 }
            .minOrNull() ?: afterScheme.length

        val rawAuthority = afterScheme.substring(0, authorityEnd)
        val maskedAuthority = if (rawAuthority.contains('@')) {
            val hostPort = rawAuthority.substringAfterLast('@')
            "***:***@$hostPort"
        } else {
            rawAuthority
        }

        val remainder = afterScheme.substring(authorityEnd)
        val fragmentSplit = remainder.split('#', limit = 2)
        val querySplit = fragmentSplit[0].split('?', limit = 2)
        val rawPath = querySplit[0]
        val rawQuery = if (querySplit.size > 1) querySplit[1] else null

        val maskedPath = when {
            XTREAM_TYPED_PATH_REGEX.matches(rawPath) -> {
                val m = XTREAM_TYPED_PATH_REGEX.matchEntire(rawPath)!!
                val prefix = m.groupValues[1]
                val tail = m.groupValues[4]
                "/$prefix/***/***$tail"
            }
            XTREAM_SHORT_PATH_REGEX.matches(rawPath) -> {
                val m = XTREAM_SHORT_PATH_REGEX.matchEntire(rawPath)!!
                "/***/***/${m.groupValues[3]}"
            }
            else -> rawPath
        }

        val maskedQuery = rawQuery?.let { q ->
            SENSITIVE_QUERY_PARAM_REGEX.replace(q) { match ->
                "${match.groupValues[1]}${match.groupValues[2]}=***"
            }
        }

        return buildString {
            append(scheme)
            append("://")
            append(maskedAuthority)
            append(maskedPath)
            if (!maskedQuery.isNullOrEmpty()) {
                append('?')
                append(maskedQuery)
            }
        }
    }

    /**
     * Scrubs any embedded URLs with credentials from an exception message and caps length.
     */
    fun sanitizeExceptionMessage(message: String?): String {
        if (message.isNullOrBlank()) return ""
        val scrubbed = INLINE_URL_REGEX.replace(message) { match ->
            maskStreamUrl(match.value)
        }
        return scrubbed.replace('\n', ' ').replace('\r', ' ').trim().take(240)
    }

    /**
     * Determines the correct ExoPlayer [StreamFormatKind] from HTTP `Content-Type` (when known)
     * and the stream URL's original extension/path.
     */
    fun detectFormatFromUrlAndContentType(
        rawUrl: String,
        contentType: String? = null
    ): StreamFormatKind {
        val mime = contentType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
            .orEmpty()

        when {
            mime == "application/vnd.apple.mpegurl" ||
                mime == "application/x-mpegurl" ||
                mime == "audio/mpegurl" ||
                mime == "audio/x-mpegurl" -> return StreamFormatKind.HLS

            mime == "application/dash+xml" -> return StreamFormatKind.DASH

            mime == "video/mp2t" || mime == "video/mpeg" -> return StreamFormatKind.MPEG_TS

            mime == "video/mp4" -> return StreamFormatKind.PROGRESSIVE_MP4
            mime == "video/x-matroska" -> return StreamFormatKind.PROGRESSIVE_MKV
            mime == "video/webm" -> return StreamFormatKind.PROGRESSIVE_WEBM
        }

        val clean = M3uParser.extractStreamRequestInfo(rawUrl).cleanUrl
            .lowercase()
            .substringBefore('#')
            .substringBefore('?')

        return when {
            clean.endsWith(".m3u8") || clean.endsWith(".m3u") -> StreamFormatKind.HLS
            clean.endsWith(".mpd") -> StreamFormatKind.DASH
            clean.endsWith(".ts") ||
                clean.endsWith(".mts") ||
                clean.endsWith(".m2ts") ||
                clean.endsWith(".mpegts") ||
                clean.endsWith("/mpegts") -> StreamFormatKind.MPEG_TS
            clean.endsWith(".mp4") || clean.endsWith(".m4v") -> StreamFormatKind.PROGRESSIVE_MP4
            clean.endsWith(".mkv") -> StreamFormatKind.PROGRESSIVE_MKV
            clean.endsWith(".webm") -> StreamFormatKind.PROGRESSIVE_WEBM
            else -> StreamFormatKind.AUTO
        }
    }

    fun findRootCause(throwable: Throwable?): Throwable? {
        var cur = throwable
        var depth = 0
        while (cur?.cause != null && cur.cause !== cur && depth < 16) {
            cur = cur.cause
            depth++
        }
        return cur
    }

    fun hasSslCause(throwable: Throwable?): Boolean {
        var cur = throwable
        while (cur != null) {
            val cls = cur.javaClass.name
            if (cur is SSLException ||
                cls.contains("SSL", ignoreCase = true) ||
                cls.contains("CertPath", ignoreCase = true) ||
                cls.contains("Certificate", ignoreCase = true)
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    fun hasHostnameMismatchCause(throwable: Throwable?): Boolean {
        var cur = throwable
        while (cur != null) {
            if (cur is SSLPeerUnverifiedException) return true
            val msg = cur.message.orEmpty()
            if (msg.contains("Hostname", ignoreCase = true) &&
                msg.contains("not verified", ignoreCase = true)
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    fun hasDnsCause(throwable: Throwable?): Boolean {
        var cur = throwable
        while (cur != null) {
            if (cur is UnknownHostException) return true
            cur = cur.cause
        }
        return false
    }

    fun hasConnectRefusedCause(throwable: Throwable?): Boolean {
        var cur = throwable
        while (cur != null) {
            if (cur is ConnectException) return true
            cur = cur.cause
        }
        return false
    }

    fun hasNoRouteToHostCause(throwable: Throwable?): Boolean {
        var cur = throwable
        while (cur != null) {
            if (cur is NoRouteToHostException) return true
            cur = cur.cause
        }
        return false
    }

    fun hasTimeoutCause(throwable: Throwable?): Boolean {
        var cur = throwable
        while (cur != null) {
            if (cur is SocketTimeoutException) return true
            cur = cur.cause
        }
        return false
    }

    @OptIn(UnstableApi::class)
    fun findHttpStatusCode(throwable: Throwable?): Int? {
        var cur = throwable
        while (cur != null) {
            if (cur is HttpDataSource.InvalidResponseCodeException) {
                return cur.responseCode
            }
            cur = cur.cause
        }
        return null
    }

    /**
     * Classifies a raw network or Media3 exception into an exact failure category and a clear,
     * honest Turkish diagnosis message (never disguising SSL/certificate errors as generic network loss).
     */
    @OptIn(UnstableApi::class)
    fun classifyThrowable(
        throwable: Throwable?,
        errorCode: Int = 0,
        errorCodeName: String = "",
        fallbackHttpStatus: Int? = null
    ): StreamFailureDiagnosis {
        val root = findRootCause(throwable) ?: throwable
        val rootClass = root?.javaClass?.simpleName ?: "UnknownException"
        val rootSummary = sanitizeExceptionMessage(root?.message ?: throwable?.message)

        val httpStatus = findHttpStatusCode(throwable) ?: fallbackHttpStatus
        val isSsl = hasSslCause(throwable)
        val isHostnameMismatch = hasHostnameMismatchCause(throwable)
        val isDns = hasDnsCause(throwable)
        val isConnectRefused = hasConnectRefusedCause(throwable)
        val isTimeout = hasTimeoutCause(throwable) ||
            errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT

        val isContainerOrManifest =
            errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
                errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ||
                errorCodeName.contains("CONTAINER_UNSUPPORTED", ignoreCase = true) ||
                errorCodeName.contains("MANIFEST_MALFORMED", ignoreCase = true) ||
                rootSummary.contains("None of the available extractors", ignoreCase = true) ||
                rootSummary.contains("#EXTM3U", ignoreCase = true)

        val isCodec =
            errorCode == PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED ||
                errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                errorCode == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ||
                errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
                errorCode == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES

        return when {
            isSsl -> {
                val sslDetail = if (isHostnameMismatch) {
                    "Sunucunun SSL/TLS sertifikası bağlantı adresi (IP/alan adı) ile eşleşmiyor ($rootClass). Güvenli HTTPS bağlantısı kurulamadığı için yayın açılamadı."
                } else {
                    "Yayın sunucusunun SSL/TLS sertifikası doğrulanamadı ($rootClass). Sertifika kendinden imzalı, süresi dolmuş veya güvenilir değil."
                }
                StreamFailureDiagnosis(
                    category = StreamFailureCategory.SSL_ERROR,
                    title = "SSL Sertifika Hatası",
                    userMessage = sslDetail,
                    rootCauseClass = rootClass,
                    rootCauseSummary = rootSummary,
                    isSslError = true
                )
            }

            httpStatus != null -> {
                val msg = when (httpStatus) {
                    401, 403 ->
                        "Sunucu erişimi reddetti (HTTP $httpStatus). Abonelik süresi dolmuş, hesap başka cihazda aktif veya yayın erişime kapalı olabilir."
                    404, 410 ->
                        "Yayın akışı sunucuda bulunamadı (HTTP $httpStatus). Kanal geçici olarak çevrimdışı veya yayın adresi değişmiş olabilir."
                    429 ->
                        "Çok fazla bağlantı isteği (HTTP 429). Lütfen birkaç saniye bekleyip yeniden deneyin."
                    451 ->
                        "Bu içeriğe yasal/bölgesel kısıtlama nedeniyle erişilemiyor (HTTP 451)."
                    in 500..599 ->
                        "Yayın sunucusunda sunucu hatası oluştu (HTTP $httpStatus). Sunucu şu anda yanıt veremiyor."
                    else ->
                        "Sunucu geçersiz HTTP yanıtı döndürdü (HTTP $httpStatus)."
                }
                StreamFailureDiagnosis(
                    category = StreamFailureCategory.HTTP_ERROR,
                    title = "Sunucu Hatası (HTTP $httpStatus)",
                    userMessage = msg,
                    rootCauseClass = rootClass,
                    rootCauseSummary = rootSummary,
                    httpStatusCode = httpStatus
                )
            }

            isDns -> StreamFailureDiagnosis(
                category = StreamFailureCategory.DNS_ERROR,
                title = "DNS Çözümleme Hatası",
                userMessage = "Yayın sunucusunun alan adı çözülemedi ($rootClass). Sunucu adresi değişmiş veya erişime kapalı olabilir.",
                rootCauseClass = rootClass,
                rootCauseSummary = rootSummary,
                isDnsError = true
            )

            isConnectRefused -> StreamFailureDiagnosis(
                category = StreamFailureCategory.CONNECT_REFUSED,
                title = "Bağlantı Reddedildi",
                userMessage = "Yayın sunucusu bağlantıyı reddetti ($rootClass). Sunucu portu kapalı veya yayın hizmeti durdurulmuş olabilir.",
                rootCauseClass = rootClass,
                rootCauseSummary = rootSummary,
                isConnectRefused = true
            )

            isTimeout -> StreamFailureDiagnosis(
                category = StreamFailureCategory.TIMEOUT,
                title = "Bağlantı Zaman Aşımı",
                userMessage = "Yayın sunucusu zamanında yanıt vermedi ($rootClass). Sunucu aşırı yoğun, kanal çevrimdışı veya erişim engellenmiş olabilir.",
                rootCauseClass = rootClass,
                rootCauseSummary = rootSummary,
                isTimeout = true
            )

            isContainerOrManifest -> StreamFailureDiagnosis(
                category = StreamFailureCategory.CONTAINER_OR_MANIFEST,
                title = "Format Uyumsuzluğu",
                userMessage = "Yayın formatı çözümlenemedi (${errorCodeName.ifBlank { rootClass }}). Kaynak geçerli bir HLS/MPEG-TS akışı döndürmedi.",
                rootCauseClass = rootClass,
                rootCauseSummary = rootSummary,
                isContainerOrManifest = true
            )

            isCodec -> StreamFailureDiagnosis(
                category = StreamFailureCategory.CODEC_ERROR,
                title = "Çözücü (Codec) Hatası",
                userMessage = "Cihaz bu yayının video/ses biçimini çözemedi (${errorCodeName.ifBlank { rootClass }}).",
                rootCauseClass = rootClass,
                rootCauseSummary = rootSummary
            )

            errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                errorCodeName.contains("NETWORK", ignoreCase = true) -> StreamFailureDiagnosis(
                category = StreamFailureCategory.NETWORK_IO,
                title = "Ağ Bağlantısı Hatası",
                userMessage = "Yayın sunucusuyla bağlantı kurulamadı ($rootClass). Sunucu çevrimdışı veya bağlantı kesilmiş olabilir.",
                rootCauseClass = rootClass,
                rootCauseSummary = rootSummary
            )

            else -> StreamFailureDiagnosis(
                category = StreamFailureCategory.UNKNOWN,
                title = "Yayın Yüklenemedi",
                userMessage = "Yayın oynatılamadı (${errorCodeName.ifBlank { rootClass }}).",
                rootCauseClass = rootClass,
                rootCauseSummary = rootSummary
            )
        }
    }

    @OptIn(UnstableApi::class)
    fun logPlaybackFailure(
        error: PlaybackException,
        diagnosis: StreamFailureDiagnosis,
        rawUrl: String,
        formatKind: StreamFormatKind,
        userAgent: String,
        contentType: String?,
        attemptIndex: Int
    ) {
        val masked = maskStreamUrl(rawUrl)
        val payload = buildString {
            append("playbackError attempt=").append(attemptIndex)
            append(" category=").append(diagnosis.category.name)
            append(" errorCode=").append(error.errorCode)
            append(" errorCodeName=").append(error.errorCodeName)
            append(" rootCause=").append(diagnosis.rootCauseClass)
            append(" httpStatus=").append(diagnosis.httpStatusCode ?: "none")
            append(" ssl=").append(diagnosis.isSslError)
            append(" dns=").append(diagnosis.isDnsError)
            append(" connectRefused=").append(diagnosis.isConnectRefused)
            append(" timeout=").append(diagnosis.isTimeout)
            append(" format=").append(formatKind.name)
            append(" contentType=").append(contentType ?: "unknown")
            append(" ua=").append(userAgent.take(40))
            append(" url=").append(masked)
            if (diagnosis.rootCauseSummary.isNotBlank()) {
                append(" detail=").append(diagnosis.rootCauseSummary)
            }
        }
        safeLogE(TAG_PLAYER, payload)
    }

    fun logHttpOpenSuccess(
        requestedUrl: String,
        finalUrl: String,
        responseCode: Int,
        contentType: String?,
        userAgent: String?
    ) {
        val reqMasked = maskStreamUrl(requestedUrl)
        val finalMasked = maskStreamUrl(finalUrl)
        val redirected = reqMasked != finalMasked
        val msg = buildString {
            append("httpOpen ok code=").append(responseCode)
            append(" contentType=").append(contentType ?: "unknown")
            append(" redirected=").append(redirected)
            append(" ua=").append((userAgent ?: "default").take(40))
            append(" url=").append(reqMasked)
            if (redirected) {
                append(" finalUrl=").append(finalMasked)
            }
        }
        safeLogI(TAG_HTTP, msg)
    }

    fun logHttpFailure(
        stage: String,
        rawUrl: String,
        responseCode: Int? = null,
        throwable: Throwable? = null,
        userAgent: String? = null
    ) {
        val masked = maskStreamUrl(rawUrl)
        val diagnosis = if (throwable != null || responseCode != null) {
            classifyThrowable(throwable = throwable, fallbackHttpStatus = responseCode)
        } else {
            null
        }
        val msg = buildString {
            append("httpError stage=").append(stage)
            if (diagnosis != null) {
                append(" category=").append(diagnosis.category.name)
                append(" rootCause=").append(diagnosis.rootCauseClass)
                append(" ssl=").append(diagnosis.isSslError)
                append(" dns=").append(diagnosis.isDnsError)
                append(" connectRefused=").append(diagnosis.isConnectRefused)
                append(" timeout=").append(diagnosis.isTimeout)
            }
            append(" httpStatus=").append(responseCode ?: diagnosis?.httpStatusCode ?: "none")
            append(" ua=").append((userAgent ?: "default").take(40))
            append(" url=").append(masked)
            if (!diagnosis?.rootCauseSummary.isNullOrBlank()) {
                append(" detail=").append(diagnosis?.rootCauseSummary)
            }
        }
        safeLogW(TAG_HTTP, msg)
    }

    fun logWatchdogTimeout(
        rawUrl: String,
        formatKind: StreamFormatKind,
        elapsedMs: Long,
        httpOpened: Boolean,
        receivedBytes: Long,
        contentType: String?
    ) {
        val msg = buildString {
            append("watchdogTimeout elapsedMs=").append(elapsedMs)
            append(" httpOpened=").append(httpOpened)
            append(" receivedBytes=").append(receivedBytes)
            append(" format=").append(formatKind.name)
            append(" contentType=").append(contentType ?: "unknown")
            append(" url=").append(maskStreamUrl(rawUrl))
        }
        safeLogW(TAG_PLAYER, msg)
    }

    private fun safeLogI(tag: String, msg: String) {
        runCatching { Log.i(tag, msg) }
    }

    private fun safeLogW(tag: String, msg: String) {
        runCatching { Log.w(tag, msg) }
    }

    private fun safeLogE(tag: String, msg: String) {
        runCatching { Log.e(tag, msg) }
    }
}
