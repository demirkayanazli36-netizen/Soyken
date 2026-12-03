package com.example.data.network.smartconnect

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlin.random.Random

/**
 * Explicit Soyken Smart Connect 2.0 media-driven DNS rotation state machine.
 */
enum class SmartConnectState {
    IDLE,
    SELECT_PROVIDER,
    RESOLVE_HOST,
    CONNECT_STREAM,
    VERIFY_PLAYBACK,
    ROTATE_PROVIDER,
    SUCCESS,
    EXHAUSTED
}

enum class SmartConnectErrorClass {
    NETWORK_LOST,
    SSL_HANDSHAKE,
    UNKNOWN_HOST,
    NO_ROUTE_TO_HOST,
    CONNECT_EXCEPTION,
    SOCKET_TIMEOUT,
    PLAYBACK_START_TIMEOUT,
    MEDIA_READ_FAILURE,
    HTTP_401,
    HTTP_403,
    HTTP_404,
    HTTP_410,
    HTTP_429,
    HTTP_451,
    HTTP_5XX,
    MANIFEST_OR_DECODER,
    OTHER
}

data class SmartConnectRecoveryDecision(
    val shouldRetry: Boolean,
    val delayMs: Long = 0L,
    val allowDnsAlternative: Boolean = false,
    val preferIpv4Fallback: Boolean = false,
    val retryAfterMs: Long? = null,
    val userWaitMessage: String? = null,
    val attemptNumber: Int = 0,
    val totalCandidates: Int = 0,
    val nextProviderId: SmartDnsProviderId? = null,
    val reason: String = ""
)

data class SmartConnectUiState(
    val isOptimizing: Boolean = false,
    val message: String = "",
    val state: SmartConnectState = SmartConnectState.IDLE
)

/**
 * Bounded, media-driven automatic connection recovery state machine for Soyken Smart Connect 2.0.
 *
 * Enforces:
 * - State machine: SELECT_PROVIDER -> RESOLVE_HOST -> CONNECT_STREAM -> VERIFY_PLAYBACK -> SUCCESS | ROTATE_PROVIDER
 * - Shared 45-second maximum recovery budget across DNS rotation, Media3 retries, watchdog & failover.
 * - Full dynamic provider rotation (all 6 external providers + System DNS when eligible) within 45s
 *   budget when `availableDnsCandidates` is supplied, while preserving backward-compatible 3-attempt
 *   default for legacy callers without an explicit candidate plan.
 * - Strict respect for HTTP 429 `Retry-After` (never shortened, never bypassed by DNS switch).
 * - Immediate stop on SSL/TLS, HTTP 401/403/404/410/451, authoritative NXDOMAIN, security filter,
 *   and codec/manifest errors.
 * - Live UI status messaging only during active recovery; zero UI noise on normal startup.
 */
class SmartConnectRecoveryController(
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val jitterProvider: () -> Double = { Random.nextDouble(-0.20, 0.20) }
) {
    companion object {
        const val MAX_TOTAL_BUDGET_MS = 45_000L
        const val MAX_DNS_RECOVERY_ATTEMPTS = 3
        const val MAX_PROVIDER_ROTATION_ATTEMPTS = 7
        const val DEFAULT_429_WAIT_MS = 5_000L
        const val MAX_PARSED_RETRY_AFTER_MS = 3_600_000L
        const val OPTIMIZING_BANNER_TEXT = "Bağlantınız optimize ediliyor..."
        const val RECONNECTING_BANNER_TEXT = "Yayın bağlantısı yeniden kuruluyor..."
        const val ALTERNATIVE_CONNECTION_BANNER_TEXT = "Alternatif bağlantı deneniyor..."

        fun rotatingDnsBannerText(attempt: Int, total: Int): String {
            return ALTERNATIVE_CONNECTION_BANNER_TEXT
        }
    }

    private val sessionCounter = AtomicLong(0L)
    private val sessionLock = Any()

    private var activeSessionId: Long = 0L
    private var sessionStartMs: Long = 0L
    private var sessionAttempts: Int = 0
    private var sessionVerifiedPlaying: Boolean = false
    private var sessionState: SmartConnectState = SmartConnectState.IDLE
    private var sessionActiveProviderId: SmartDnsProviderId? = null
    private var sessionTotalCandidates: Int = 0
    private val sessionTriedProviders = LinkedHashSet<SmartDnsProviderId>()

    // Per-host HTTP 429 rate-limit expiry timestamp (milliseconds since epoch)
    private val hostRateLimitUntilMs = ConcurrentHashMap<String, Long>()

    private val _uiState = MutableStateFlow(SmartConnectUiState())
    val uiState: StateFlow<SmartConnectUiState> = _uiState.asStateFlow()

    val currentState: SmartConnectState
        get() = synchronized(sessionLock) { sessionState }

    fun startSession(): Long {
        val id = sessionCounter.incrementAndGet()
        synchronized(sessionLock) {
            activeSessionId = id
            sessionStartMs = clockMs()
            sessionAttempts = 0
            sessionVerifiedPlaying = false
            sessionState = SmartConnectState.SELECT_PROVIDER
            sessionActiveProviderId = null
            sessionTotalCandidates = 0
            sessionTriedProviders.clear()
        }
        // Normal startup MUST keep the UI banner completely invisible!
        _uiState.value = SmartConnectUiState(
            isOptimizing = false,
            message = "",
            state = SmartConnectState.SELECT_PROVIDER
        )
        return id
    }

    fun cancelSession(sessionId: Long) {
        synchronized(sessionLock) {
            if (activeSessionId == sessionId) {
                activeSessionId = 0L
                sessionAttempts = 0
                sessionVerifiedPlaying = false
                sessionState = SmartConnectState.IDLE
                sessionActiveProviderId = null
                sessionTotalCandidates = 0
                sessionTriedProviders.clear()
            }
        }
        _uiState.value = SmartConnectUiState(isOptimizing = false, message = "", state = SmartConnectState.IDLE)
    }

    fun isSessionActive(sessionId: Long): Boolean {
        synchronized(sessionLock) {
            return activeSessionId == sessionId && sessionId > 0L
        }
    }

    fun activeSessionIdOrNull(): Long? {
        synchronized(sessionLock) {
            return activeSessionId.takeIf { it > 0L }
        }
    }

    fun remainingBudgetMs(): Long {
        synchronized(sessionLock) {
            if (activeSessionId == 0L) return MAX_TOTAL_BUDGET_MS
            if (sessionVerifiedPlaying) return MAX_TOTAL_BUDGET_MS
            val elapsed = (clockMs() - sessionStartMs).coerceAtLeast(0L)
            return (MAX_TOTAL_BUDGET_MS - elapsed).coerceAtLeast(0L)
        }
    }

    fun currentAttemptCount(): Int {
        synchronized(sessionLock) {
            return sessionAttempts
        }
    }

    fun triedProvidersInActiveSession(): Set<SmartDnsProviderId> {
        synchronized(sessionLock) {
            return sessionTriedProviders.toSet()
        }
    }

    fun onProviderSelected(
        sessionId: Long,
        providerId: SmartDnsProviderId,
        attempt: Int,
        totalCandidates: Int,
        host: String?,
        reason: String
    ) {
        synchronized(sessionLock) {
            if (activeSessionId != sessionId || sessionId <= 0L) return
            sessionActiveProviderId = providerId
            sessionTotalCandidates = maxOf(sessionTotalCandidates, totalCandidates)
            sessionState = SmartConnectState.RESOLVE_HOST
        }
        SmartConnectDiagnostics.onProviderSelected(
            epoch = SmartNetworkMonitor.currentEpoch,
            sessionId = sessionId,
            providerId = providerId,
            attempt = attempt,
            totalCandidates = totalCandidates,
            host = host,
            reason = reason
        )
    }

    fun onMediaConnectStarted(
        sessionId: Long,
        providerId: SmartDnsProviderId?,
        attempt: Int,
        totalCandidates: Int,
        host: String?
    ) {
        val shouldShowBanner = synchronized(sessionLock) {
            if (activeSessionId != sessionId || sessionId <= 0L) return
            sessionState = SmartConnectState.CONNECT_STREAM
            if (providerId != null) sessionActiveProviderId = providerId
            if (totalCandidates > 0) sessionTotalCandidates = maxOf(sessionTotalCandidates, totalCandidates)
            sessionAttempts > 0 || _uiState.value.isOptimizing
        }
        SmartConnectDiagnostics.onMediaConnectStarted(
            epoch = SmartNetworkMonitor.currentEpoch,
            sessionId = sessionId,
            providerId = providerId,
            attempt = attempt.takeIf { it > 0 },
            totalCandidates = totalCandidates.takeIf { it > 0 },
            host = host
        )
        if (shouldShowBanner) {
            _uiState.value = SmartConnectUiState(
                isOptimizing = true,
                message = RECONNECTING_BANNER_TEXT,
                state = SmartConnectState.CONNECT_STREAM
            )
        }
    }

    fun onMediaConnectFailed(
        sessionId: Long,
        providerId: SmartDnsProviderId?,
        attempt: Int,
        totalCandidates: Int,
        host: String?,
        errorClass: SmartConnectErrorClass,
        durationMs: Long? = null
    ) {
        synchronized(sessionLock) {
            if (activeSessionId != sessionId || sessionId <= 0L) return
            if (providerId != null) {
                sessionTriedProviders.add(providerId)
            }
        }
        SmartConnectDiagnostics.onMediaConnectFailed(
            epoch = SmartNetworkMonitor.currentEpoch,
            sessionId = sessionId,
            providerId = providerId,
            attempt = attempt.takeIf { it > 0 },
            totalCandidates = totalCandidates.takeIf { it > 0 },
            host = host,
            errorCategory = errorClass.name,
            durationMs = durationMs
        )
    }

    fun onProviderRotated(
        sessionId: Long,
        fromProvider: SmartDnsProviderId?,
        toProvider: SmartDnsProviderId,
        attempt: Int,
        totalCandidates: Int,
        host: String?,
        reason: String
    ) {
        synchronized(sessionLock) {
            if (activeSessionId != sessionId || sessionId <= 0L) return
            if (fromProvider != null) sessionTriedProviders.add(fromProvider)
            sessionActiveProviderId = toProvider
            sessionTotalCandidates = maxOf(sessionTotalCandidates, totalCandidates)
            sessionState = SmartConnectState.ROTATE_PROVIDER
        }
        SmartConnectDiagnostics.onProviderRotated(
            epoch = SmartNetworkMonitor.currentEpoch,
            sessionId = sessionId,
            fromProvider = fromProvider,
            toProvider = toProvider,
            attempt = attempt,
            totalCandidates = totalCandidates,
            host = host,
            reason = reason
        )
        _uiState.value = SmartConnectUiState(
            isOptimizing = true,
            message = rotatingDnsBannerText(attempt, totalCandidates),
            state = SmartConnectState.ROTATE_PROVIDER
        )
    }

    fun onVerifyingPlayback(sessionId: Long, providerId: SmartDnsProviderId?) {
        synchronized(sessionLock) {
            if (activeSessionId != sessionId || sessionId <= 0L) return
            sessionState = SmartConnectState.VERIFY_PLAYBACK
            if (providerId != null) sessionActiveProviderId = providerId
        }
    }

    /**
     * Strict ExoPlayer playback verification gate (Section 4 & Real-Device Checklist #5):
     * Separates HTTP media payload arrival from real playback verification.
     *
     * When [playWhenReady] is true:
     * - HTTP 200 + bytes alone NEVER declares playback verified.
     * - ExoPlayer `STATE_READY` alone NEVER declares playback verified.
     * - Video streams require either [renderedFirstFrame] OR [playbackPositionAdvancedMs] > 0.
     * - Audio-only streams require [playbackPositionAdvancedMs] > 0.
     * Only when [playWhenReady] is false (explicitly paused before ready) is `STATE_READY` +
     * real media payload sufficient.
     */
    fun tryVerifyPlayback(
        sessionId: Long,
        providerId: SmartDnsProviderId?,
        host: String?,
        isStateReadyForCurrentGeneration: Boolean,
        hasRealMediaPayload: Boolean,
        playWhenReady: Boolean,
        hasVideoTrack: Boolean,
        renderedFirstFrame: Boolean,
        playbackPositionAdvancedMs: Long
    ): Boolean {
        if (!isSessionActive(sessionId)) return false
        if (!isStateReadyForCurrentGeneration || !hasRealMediaPayload) return false
        onVerifyingPlayback(sessionId, providerId)

        val verified = when {
            !playWhenReady -> true
            hasVideoTrack -> renderedFirstFrame || playbackPositionAdvancedMs > 0L
            else -> playbackPositionAdvancedMs > 0L
        }
        if (!verified) return false

        onConnectionVerifiedSuccess(
            sessionId = sessionId,
            providerId = providerId,
            host = host
        )
        return true
    }

    fun onConnectionVerifiedSuccess(
        sessionId: Long,
        providerId: SmartDnsProviderId? = null,
        host: String? = null
    ) {
        val elapsedMs = synchronized(sessionLock) {
            if (activeSessionId != sessionId || sessionId <= 0L) return
            val elapsed = (clockMs() - sessionStartMs).coerceAtLeast(0L)
            sessionAttempts = 0
            sessionVerifiedPlaying = true
            sessionState = SmartConnectState.SUCCESS
            if (providerId != null) sessionActiveProviderId = providerId
            elapsed
        }
        SmartConnectDiagnostics.onMediaPlaybackVerified(
            epoch = SmartNetworkMonitor.currentEpoch,
            sessionId = sessionId,
            providerId = providerId ?: synchronized(sessionLock) { sessionActiveProviderId },
            host = host,
            durationMs = elapsedMs
        )
        _uiState.value = SmartConnectUiState(
            isOptimizing = false,
            message = "",
            state = SmartConnectState.SUCCESS
        )
    }

    fun recordHostRateLimit(host: String?, waitMs: Long) {
        val norm = host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return
        val clamped = waitMs.coerceIn(1_000L, MAX_PARSED_RETRY_AFTER_MS)
        val until = clockMs() + clamped
        hostRateLimitUntilMs.compute(norm) { _, prev ->
            if (prev == null || until > prev) until else prev
        }
    }

    fun recordRateLimitCooldown(host: String?, waitMs: Long) {
        recordHostRateLimit(host, waitMs)
    }

    fun remainingRateLimitWaitMs(host: String?): Long {
        val norm = host?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return 0L
        val until = hostRateLimitUntilMs[norm] ?: return 0L
        val remaining = until - clockMs()
        if (remaining <= 0L) {
            hostRateLimitUntilMs.remove(norm, until)
            return 0L
        }
        return remaining
    }

    fun clearRateLimitsForTesting() {
        hostRateLimitUntilMs.clear()
    }

    fun isHttp429(throwable: Throwable?): Boolean {
        return findHttpStatusCode(throwable) == 429
    }

    fun classifyError(
        throwable: Throwable?,
        errorCode: Int = 0,
        networkConnected: Boolean = true,
        fallbackHttpStatus: Int? = null
    ): SmartConnectErrorClass {
        if (!networkConnected) return SmartConnectErrorClass.NETWORK_LOST

        val status = findHttpStatusCode(throwable) ?: fallbackHttpStatus
        when (status) {
            401 -> return SmartConnectErrorClass.HTTP_401
            403 -> return SmartConnectErrorClass.HTTP_403
            404 -> return SmartConnectErrorClass.HTTP_404
            410 -> return SmartConnectErrorClass.HTTP_410
            429 -> return SmartConnectErrorClass.HTTP_429
            451 -> return SmartConnectErrorClass.HTTP_451
            in 500..599 -> return SmartConnectErrorClass.HTTP_5XX
        }

        val chain = collectCauseChain(throwable)
        if (chain.any { it is SSLHandshakeException || it is SSLPeerUnverifiedException || it is SSLException }) {
            return SmartConnectErrorClass.SSL_HANDSHAKE
        }
        if (chain.any { it is UnknownHostException }) {
            return SmartConnectErrorClass.UNKNOWN_HOST
        }
        if (chain.any { it is NoRouteToHostException }) {
            return SmartConnectErrorClass.NO_ROUTE_TO_HOST
        }
        if (chain.any { it is ConnectException }) {
            return SmartConnectErrorClass.CONNECT_EXCEPTION
        }
        if (chain.any { it is SocketTimeoutException }) {
            return SmartConnectErrorClass.SOCKET_TIMEOUT
        }
        if (chain.any { it is SocketException }) {
            return SmartConnectErrorClass.MEDIA_READ_FAILURE
        }
        if (errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT) {
            return SmartConnectErrorClass.SOCKET_TIMEOUT
        }
        if (errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED) {
            return SmartConnectErrorClass.CONNECT_EXCEPTION
        }
        if (errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
            errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
            errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ||
            errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
        ) {
            return SmartConnectErrorClass.MANIFEST_OR_DECODER
        }
        return SmartConnectErrorClass.OTHER
    }

    /**
     * Extracts RFC 9110 `Retry-After` delay (delta-seconds or HTTP-date) from a Media3
     * [HttpDataSource.InvalidResponseCodeException] if present.
     */
    fun extractRetryAfterMs(throwable: Throwable?): Long? {
        val httpEx = collectCauseChain(throwable)
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull() ?: return null
        val headerValue = httpEx.headerFields.entries
            .firstOrNull { it.key.equals("Retry-After", ignoreCase = true) }
            ?.value
            ?.firstOrNull()
            ?.trim()
            ?: return null
        return parseRetryAfterHeaderMs(headerValue, clockMs())
    }

    internal fun parseRetryAfterHeaderMs(headerValue: String?, nowMs: Long = clockMs()): Long? {
        val trimmed = headerValue?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val seconds = trimmed.toLongOrNull()
        if (seconds != null) {
            return (seconds.coerceAtLeast(1L) * 1_000L).coerceAtMost(MAX_PARSED_RETRY_AFTER_MS)
        }
        val formats = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy"
        )
        for (pattern in formats) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("GMT")
                }.parse(trimmed)?.time
            }.getOrNull()
            if (parsed != null) {
                val delta = (parsed - nowMs).coerceAtLeast(1_000L)
                return delta.coerceAtMost(MAX_PARSED_RETRY_AFTER_MS)
            }
        }
        return null
    }

    /**
     * Evaluates whether automatic Smart Connect recovery should occur for [errorClass].
     *
     * When [availableDnsCandidates] is supplied by Smart Connect 2.0 (representing the real
     * remaining+tried dynamic DNS candidate list for the host, up to 7 providers), all eligible
     * candidates may be evaluated within the shared 45-second budget.
     * When [availableDnsCandidates] is null (legacy generic callers), bounds attempts to
     * [MAX_DNS_RECOVERY_ATTEMPTS] (3).
     */
    fun evaluateRecovery(
        sessionId: Long,
        errorClass: SmartConnectErrorClass,
        networkSnapshot: SmartNetworkSnapshot,
        retryAfterHeaderMs: Long? = null,
        wasAuthoritativeNxDomain: Boolean = false,
        failedOnIpv6: Boolean = false,
        host: String? = null,
        availableDnsCandidates: Int? = null,
        nextProviderId: SmartDnsProviderId? = null,
        currentAttemptNumber: Int? = null
    ): SmartConnectRecoveryDecision {
        synchronized(sessionLock) {
            if (activeSessionId != sessionId || sessionId <= 0L) {
                return SmartConnectRecoveryDecision(shouldRetry = false, reason = "session_cancelled")
            }

            if (sessionVerifiedPlaying) {
                sessionVerifiedPlaying = false
                sessionStartMs = clockMs()
                sessionAttempts = 0
                sessionTriedProviders.clear()
            }

            val elapsed = (clockMs() - sessionStartMs).coerceAtLeast(0L)
            val remaining = (MAX_TOTAL_BUDGET_MS - elapsed).coerceAtLeast(0L)

            // Non-recoverable policy / auth / TLS / manifest / not-found / legal-block errors:
            // NEVER switch DNS and NEVER blindly retry.
            when (errorClass) {
                SmartConnectErrorClass.SSL_HANDSHAKE,
                SmartConnectErrorClass.HTTP_401,
                SmartConnectErrorClass.HTTP_403,
                SmartConnectErrorClass.HTTP_404,
                SmartConnectErrorClass.HTTP_410,
                SmartConnectErrorClass.HTTP_451,
                SmartConnectErrorClass.MANIFEST_OR_DECODER,
                SmartConnectErrorClass.NETWORK_LOST -> {
                    sessionState = SmartConnectState.EXHAUSTED
                    _uiState.value = SmartConnectUiState(
                        isOptimizing = false,
                        message = "",
                        state = SmartConnectState.EXHAUSTED
                    )
                    return SmartConnectRecoveryDecision(
                        shouldRetry = false,
                        allowDnsAlternative = false,
                        reason = "non_dns_or_forbidden_$errorClass"
                    )
                }
                else -> Unit
            }

            // Authoritative NXDOMAIN / DNS security filter MUST NOT loop across DNS providers
            if (errorClass == SmartConnectErrorClass.UNKNOWN_HOST && wasAuthoritativeNxDomain) {
                sessionState = SmartConnectState.EXHAUSTED
                _uiState.value = SmartConnectUiState(
                    isOptimizing = false,
                    message = "",
                    state = SmartConnectState.EXHAUSTED
                )
                return SmartConnectRecoveryDecision(
                    shouldRetry = false,
                    allowDnsAlternative = false,
                    reason = "authoritative_nxdomain_or_security_filter"
                )
            }

            // HTTP 429: strictly respect FULL server-specified Retry-After and NEVER switch DNS
            if (errorClass == SmartConnectErrorClass.HTTP_429) {
                val requiredWaitMs = (retryAfterHeaderMs ?: DEFAULT_429_WAIT_MS)
                    .coerceIn(1_000L, MAX_PARSED_RETRY_AFTER_MS)
                recordHostRateLimit(host, requiredWaitMs)

                if (sessionAttempts >= 1 || requiredWaitMs >= remaining) {
                    val waitSec = ((requiredWaitMs + 999L) / 1_000L).coerceAtLeast(1L)
                    sessionState = SmartConnectState.EXHAUSTED
                    _uiState.value = SmartConnectUiState(
                        isOptimizing = false,
                        message = "",
                        state = SmartConnectState.EXHAUSTED
                    )
                    return SmartConnectRecoveryDecision(
                        shouldRetry = false,
                        allowDnsAlternative = false,
                        retryAfterMs = requiredWaitMs,
                        userWaitMessage = "Sunucu geçici hız sınırı uyguladı (HTTP 429). Lütfen en az $waitSec saniye bekleyip yeniden deneyin.",
                        reason = "http_429_retry_after_exceeds_budget"
                    )
                }
                sessionAttempts++
                _uiState.value = SmartConnectUiState(
                    isOptimizing = true,
                    message = OPTIMIZING_BANNER_TEXT,
                    state = SmartConnectState.CONNECT_STREAM
                )
                SmartConnectDiagnostics.onRecoveryDecision(
                    errorClass = errorClass,
                    attempt = sessionAttempts,
                    delayMs = requiredWaitMs,
                    allowDnsSwitch = false,
                    reason = "http_429_respect_retry_after",
                    sessionId = sessionId,
                    host = host
                )
                return SmartConnectRecoveryDecision(
                    shouldRetry = true,
                    delayMs = requiredWaitMs,
                    allowDnsAlternative = false,
                    retryAfterMs = requiredWaitMs,
                    attemptNumber = sessionAttempts,
                    reason = "http_429_respect_retry_after"
                )
            }

            val maxAllowedAttempts = if (availableDnsCandidates != null && availableDnsCandidates > 0) {
                availableDnsCandidates.coerceIn(1, MAX_PROVIDER_ROTATION_ATTEMPTS)
            } else {
                MAX_DNS_RECOVERY_ATTEMPTS
            }

            if (remaining <= 1_000L) {
                sessionState = SmartConnectState.EXHAUSTED
                _uiState.value = SmartConnectUiState(
                    isOptimizing = false,
                    message = "",
                    state = SmartConnectState.EXHAUSTED
                )
                SmartConnectDiagnostics.onRecoveryBudgetExhausted(
                    epoch = networkSnapshot.epoch,
                    sessionId = sessionId,
                    attempt = sessionAttempts,
                    totalCandidates = availableDnsCandidates ?: sessionTotalCandidates.takeIf { it > 0 },
                    host = host,
                    reason = "budget_exhausted_45s"
                )
                return SmartConnectRecoveryDecision(
                    shouldRetry = false,
                    reason = "budget_exhausted"
                )
            }

            if (sessionAttempts >= maxAllowedAttempts) {
                sessionState = SmartConnectState.EXHAUSTED
                _uiState.value = SmartConnectUiState(
                    isOptimizing = false,
                    message = "",
                    state = SmartConnectState.EXHAUSTED
                )
                SmartConnectDiagnostics.onRecoveryBudgetExhausted(
                    epoch = networkSnapshot.epoch,
                    sessionId = sessionId,
                    attempt = sessionAttempts,
                    totalCandidates = maxAllowedAttempts,
                    host = host,
                    reason = "all_candidates_exhausted"
                )
                return SmartConnectRecoveryDecision(
                    shouldRetry = false,
                    reason = "max_attempts_reached"
                )
            }

            val allowDnsSwitch = !networkSnapshot.shouldPreferSystemDns &&
                errorClass in setOf(
                    SmartConnectErrorClass.UNKNOWN_HOST,
                    SmartConnectErrorClass.NO_ROUTE_TO_HOST,
                    SmartConnectErrorClass.CONNECT_EXCEPTION,
                    SmartConnectErrorClass.SOCKET_TIMEOUT,
                    SmartConnectErrorClass.PLAYBACK_START_TIMEOUT,
                    SmartConnectErrorClass.MEDIA_READ_FAILURE
                )

            val preferIpv4 = failedOnIpv6 &&
                errorClass == SmartConnectErrorClass.NO_ROUTE_TO_HOST &&
                networkSnapshot.hasIpv4 &&
                !networkSnapshot.isIpv6OnlyOrNat64

            if (!allowDnsSwitch && !preferIpv4 && errorClass !in setOf(
                    SmartConnectErrorClass.SOCKET_TIMEOUT,
                    SmartConnectErrorClass.CONNECT_EXCEPTION,
                    SmartConnectErrorClass.NO_ROUTE_TO_HOST,
                    SmartConnectErrorClass.PLAYBACK_START_TIMEOUT,
                    SmartConnectErrorClass.MEDIA_READ_FAILURE
                )
            ) {
                _uiState.value = SmartConnectUiState(isOptimizing = false, message = "", state = SmartConnectState.IDLE)
                return SmartConnectRecoveryDecision(
                    shouldRetry = false,
                    reason = "not_eligible_for_recovery"
                )
            }

            sessionAttempts++
            val displayAttempt = (currentAttemptNumber ?: sessionAttempts).coerceAtLeast(1)
            val displayTotal = (availableDnsCandidates ?: sessionTotalCandidates).coerceAtLeast(displayAttempt)
            if (availableDnsCandidates != null && availableDnsCandidates > 0) {
                sessionTotalCandidates = maxOf(sessionTotalCandidates, availableDnsCandidates)
            }

            // Fast, bounded backoff with +-20% jitter so all 6+ providers fit easily inside 45s
            val baseDelay = when {
                availableDnsCandidates != null && allowDnsSwitch -> when (sessionAttempts) {
                    1 -> 250L
                    2 -> 400L
                    3 -> 600L
                    4 -> 800L
                    else -> 1_000L
                }
                sessionAttempts == 1 -> 500L
                sessionAttempts == 2 -> 1_200L
                else -> 2_200L
            }
            val jitterFactor = 1.0 + jitterProvider().coerceIn(-0.20, 0.20)
            val delayMs = (baseDelay * jitterFactor).toLong().coerceAtMost((remaining - 500L).coerceAtLeast(100L))

            val bannerMessage = when {
                allowDnsSwitch && availableDnsCandidates != null && availableDnsCandidates > 1 ->
                    rotatingDnsBannerText(displayAttempt, displayTotal)
                else -> OPTIMIZING_BANNER_TEXT
            }
            sessionState = if (allowDnsSwitch) SmartConnectState.ROTATE_PROVIDER else SmartConnectState.CONNECT_STREAM
            if (nextProviderId != null) {
                sessionActiveProviderId = nextProviderId
            }

            _uiState.value = SmartConnectUiState(
                isOptimizing = true,
                message = bannerMessage,
                state = sessionState
            )
            SmartConnectDiagnostics.onRecoveryDecision(
                errorClass = errorClass,
                attempt = displayAttempt,
                delayMs = delayMs,
                allowDnsSwitch = allowDnsSwitch,
                reason = "bounded_smart_recovery",
                sessionId = sessionId,
                totalCandidates = availableDnsCandidates,
                host = host
            )
            return SmartConnectRecoveryDecision(
                shouldRetry = true,
                delayMs = delayMs,
                allowDnsAlternative = allowDnsSwitch,
                preferIpv4Fallback = preferIpv4,
                attemptNumber = displayAttempt,
                totalCandidates = displayTotal,
                nextProviderId = nextProviderId,
                reason = "bounded_smart_recovery"
            )
        }
    }

    private fun findHttpStatusCode(throwable: Throwable?): Int? {
        return collectCauseChain(throwable)
            .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull()
            ?.responseCode
    }

    private fun collectCauseChain(throwable: Throwable?): List<Throwable> {
        val list = ArrayList<Throwable>(6)
        var current = throwable
        var depth = 0
        while (current != null && depth < 12) {
            list.add(current)
            current = current.cause
            depth++
        }
        return list
    }
}
