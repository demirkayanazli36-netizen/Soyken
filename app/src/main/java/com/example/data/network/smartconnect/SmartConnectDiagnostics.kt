package com.example.data.network.smartconnect

import android.util.Log
import com.example.BuildConfig
import com.example.data.network.MediaNetworkClient
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

enum class SmartConnectEventType {
    NETWORK_EPOCH,
    DNS_SPEED_RESULT,
    PROVIDER_SELECTED,
    DNS_QUERY_STARTED,
    DNS_QUERY_SUCCESS,
    MEDIA_CONNECT_STARTED,
    MEDIA_CONNECT_FAILED,
    PROVIDER_ROTATED,
    MEDIA_PLAYBACK_VERIFIED,
    RECOVERY_BUDGET_EXHAUSTED
}

data class SmartConnectDiagnosticEvent(
    val timestampMs: Long,
    val type: SmartConnectEventType,
    val epoch: Long,
    val sessionId: String,
    val providerId: SmartDnsProviderId? = null,
    val protocol: SmartDnsProtocol? = null,
    val attempt: Int? = null,
    val totalCandidates: Int? = null,
    val durationMs: Long? = null,
    val errorCategory: String? = null,
    val detail: String? = null
) {
    fun formatLine(): String {
        val parts = ArrayList<String>(10)
        parts.add("event=${type.name}")
        parts.add("epoch=$epoch")
        if (sessionId.isNotBlank()) parts.add("session=$sessionId")
        if (providerId != null) parts.add("provider=${providerId.name}")
        if (protocol != null) parts.add("protocol=${protocol.name}")
        if (attempt != null) {
            val suffix = if (totalCandidates != null && totalCandidates > 0) "/$totalCandidates" else ""
            parts.add("attempt=$attempt$suffix")
        }
        if (durationMs != null) parts.add("durationMs=$durationMs")
        if (!errorCategory.isNullOrBlank()) parts.add("error=$errorCategory")
        if (!detail.isNullOrBlank()) parts.add("detail=$detail")
        return "${SmartConnectDiagnostics.TAG} | ${parts.joinToString(" ")}"
    }
}

/**
 * Privacy-safe, local-only structured diagnostic logger for Soyken Smart Connect 2.0.
 *
 * Strictly NEVER logs:
 * - Full stream URLs, paths, or query strings
 * - Usernames, passwords, access tokens, Cookie, or Authorization headers
 * - Any external telemetry or analytics payloads (local debug logs + bounded in-memory ring buffer ONLY).
 */
object SmartConnectDiagnostics {

    const val TAG = "SOYKEN_SMART_CONNECT"
    private const val MAX_RETAINED_EVENTS = 250

    // Detailed technical diagnostics are strictly developer Debug-only (BuildConfig.DEBUG == true).
    // In Release builds, BuildConfig.DEBUG is compile-time false so no technical logs or event records are emitted.
    private val isDebugLoggingEnabled = AtomicBoolean(BuildConfig.DEBUG)
    private val recentEventsLock = Any()
    private val recentEvents = ArrayDeque<SmartConnectDiagnosticEvent>(MAX_RETAINED_EVENTS)
    private val observers = CopyOnWriteArrayList<(SmartConnectDiagnosticEvent) -> Unit>()

    private val SENSITIVE_QUERY_REGEX =
        Regex("(?i)(token|pass|password|user|username|auth|key|sig|signature|cookie|authorization|bearer|session)=[^&\\s]+")
    private val URL_WITH_PATH_REGEX =
        Regex("https?://[^\\s]+", RegexOption.IGNORE_CASE)
    private val CREDENTIALS_IN_AUTHORITY_REGEX =
        Regex("://[^/\\s@]+@")
    private val BEARER_OR_HEADER_SECRET_REGEX =
        Regex("(?i)(authorization|cookie|set-cookie)\\s*[:=]\\s*[^\\r\\n;,]+")

    fun isDetailedLoggingEnabled(): Boolean = BuildConfig.DEBUG && isDebugLoggingEnabled.get()

    fun setDebugEnabled(enabled: Boolean) {
        isDebugLoggingEnabled.set(BuildConfig.DEBUG && enabled)
    }

    fun addObserver(observer: (SmartConnectDiagnosticEvent) -> Unit) {
        observers.addIfAbsent(observer)
    }

    fun removeObserver(observer: (SmartConnectDiagnosticEvent) -> Unit) {
        observers.remove(observer)
    }

    fun getRecentEvents(): List<SmartConnectDiagnosticEvent> {
        synchronized(recentEventsLock) {
            return recentEvents.toList()
        }
    }

    fun clearRecentEventsForTesting() {
        synchronized(recentEventsLock) {
            recentEvents.clear()
        }
    }

    fun formatAnonymousSessionId(sessionId: Long?): String {
        if (sessionId == null || sessionId <= 0L) return "sc-0"
        return "sc-$sessionId"
    }

    /**
     * Extracts ONLY a safe, credential-free hostname for diagnostic output.
     * Any URL path, query string, username, password, or token is completely discarded.
     */
    fun sanitizeHostForLog(rawHostOrUrl: String?): String {
        if (rawHostOrUrl.isNullOrBlank()) return "unknown-host"
        val trimmed = rawHostOrUrl.trim()
        val hostOnly = if (trimmed.contains("://")) {
            MediaNetworkClient.extractHostFromUrl(trimmed) ?: "redacted-host"
        } else {
            trimmed
                .substringAfterLast('@')
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
                .substringBefore(':')
        }
        val clean = hostOnly.trim().lowercase()
        if (clean.isEmpty() || clean.length > 253) return "redacted-host"
        return clean
    }

    /**
     * Redacts any accidental URL paths, credentials, headers, or query tokens before logging.
     */
    fun sanitizeMessageForLog(rawMessage: String?): String {
        if (rawMessage.isNullOrBlank()) return ""
        var out = rawMessage
        out = CREDENTIALS_IN_AUTHORITY_REGEX.replace(out, "://<redacted>@")
        out = URL_WITH_PATH_REGEX.replace(out) { m ->
            val safeHost = sanitizeHostForLog(m.value)
            "<url:$safeHost>"
        }
        out = BEARER_OR_HEADER_SECRET_REGEX.replace(out) { m ->
            "${m.groupValues[1]}=<redacted>"
        }
        out = SENSITIVE_QUERY_REGEX.replace(out) { m ->
            "${m.groupValues[1]}=<redacted>"
        }
        return out.take(220)
    }

    fun emit(
        type: SmartConnectEventType,
        epoch: Long = SmartNetworkMonitor.currentEpoch,
        sessionId: Long? = null,
        providerId: SmartDnsProviderId? = null,
        protocol: SmartDnsProtocol? = null,
        attempt: Int? = null,
        totalCandidates: Int? = null,
        durationMs: Long? = null,
        errorCategory: String? = null,
        host: String? = null,
        detail: String? = null
    ): SmartConnectDiagnosticEvent? {
        if (!isDetailedLoggingEnabled()) return null
        val safeParts = ArrayList<String>(2)
        if (!host.isNullOrBlank()) {
            safeParts.add("host=${sanitizeHostForLog(host)}")
        }
        if (!detail.isNullOrBlank()) {
            safeParts.add(sanitizeMessageForLog(detail))
        }
        val event = SmartConnectDiagnosticEvent(
            timestampMs = System.currentTimeMillis(),
            type = type,
            epoch = epoch,
            sessionId = formatAnonymousSessionId(sessionId),
            providerId = providerId,
            protocol = protocol,
            attempt = attempt,
            totalCandidates = totalCandidates,
            durationMs = durationMs,
            errorCategory = errorCategory?.take(64),
            detail = safeParts.joinToString(";").takeIf { it.isNotBlank() }
        )

        synchronized(recentEventsLock) {
            if (recentEvents.size >= MAX_RETAINED_EVENTS) {
                recentEvents.removeFirst()
            }
            recentEvents.addLast(event)
        }
        for (obs in observers) {
            runCatching { obs(event) }
        }
        logDebug(event.formatLine())
        return event
    }

    fun onNetworkChanged(snapshot: SmartNetworkSnapshot) {
        emit(
            type = SmartConnectEventType.NETWORK_EPOCH,
            epoch = snapshot.epoch,
            detail = "type=${snapshot.networkType.name} connected=${snapshot.isConnected} " +
                "vpn=${snapshot.isVpnActive} privateDns=${snapshot.isPrivateDnsActive} " +
                "v4=${snapshot.hasIpv4} v6=${snapshot.hasIpv6}"
        )
    }

    fun onDnsSpeedResult(
        epoch: Long,
        providerId: SmartDnsProviderId,
        protocol: SmartDnsProtocol,
        reachable: Boolean,
        latencyMs: Long,
        timedOut: Boolean = false
    ) {
        emit(
            type = SmartConnectEventType.DNS_SPEED_RESULT,
            epoch = epoch,
            providerId = providerId,
            protocol = protocol,
            durationMs = latencyMs,
            errorCategory = when {
                reachable -> null
                timedOut -> "TIMEOUT"
                else -> "UNREACHABLE"
            },
            detail = "reachable=$reachable"
        )
    }

    fun onProviderSelected(
        epoch: Long,
        sessionId: Long?,
        providerId: SmartDnsProviderId,
        attempt: Int?,
        totalCandidates: Int?,
        host: String?,
        reason: String
    ) {
        emit(
            type = SmartConnectEventType.PROVIDER_SELECTED,
            epoch = epoch,
            sessionId = sessionId,
            providerId = providerId,
            attempt = attempt,
            totalCandidates = totalCandidates,
            host = host,
            detail = "reason=$reason"
        )
    }

    fun onDnsQueryStarted(
        epoch: Long,
        sessionId: Long?,
        providerId: SmartDnsProviderId,
        protocol: SmartDnsProtocol,
        attempt: Int?,
        totalCandidates: Int?,
        host: String
    ) {
        emit(
            type = SmartConnectEventType.DNS_QUERY_STARTED,
            epoch = epoch,
            sessionId = sessionId,
            providerId = providerId,
            protocol = protocol,
            attempt = attempt,
            totalCandidates = totalCandidates,
            host = host
        )
    }

    fun onDnsSuccess(
        host: String,
        providerId: SmartDnsProviderId,
        protocol: SmartDnsProtocol,
        latencyMs: Long,
        ttlSeconds: Long,
        addressCount: Int,
        fromCache: Boolean,
        epoch: Long = SmartNetworkMonitor.currentEpoch,
        sessionId: Long? = null,
        attempt: Int? = null,
        totalCandidates: Int? = null
    ) {
        emit(
            type = SmartConnectEventType.DNS_QUERY_SUCCESS,
            epoch = epoch,
            sessionId = sessionId,
            providerId = providerId,
            protocol = protocol,
            attempt = attempt,
            totalCandidates = totalCandidates,
            durationMs = latencyMs,
            host = host,
            detail = "ttl=${ttlSeconds}s addrs=$addressCount cached=$fromCache"
        )
    }

    fun onMediaConnectStarted(
        epoch: Long,
        sessionId: Long?,
        providerId: SmartDnsProviderId?,
        attempt: Int?,
        totalCandidates: Int?,
        host: String?
    ) {
        emit(
            type = SmartConnectEventType.MEDIA_CONNECT_STARTED,
            epoch = epoch,
            sessionId = sessionId,
            providerId = providerId,
            attempt = attempt,
            totalCandidates = totalCandidates,
            host = host
        )
    }

    fun onMediaConnectFailed(
        epoch: Long,
        sessionId: Long?,
        providerId: SmartDnsProviderId?,
        attempt: Int?,
        totalCandidates: Int?,
        host: String?,
        errorCategory: String,
        durationMs: Long? = null
    ) {
        emit(
            type = SmartConnectEventType.MEDIA_CONNECT_FAILED,
            epoch = epoch,
            sessionId = sessionId,
            providerId = providerId,
            attempt = attempt,
            totalCandidates = totalCandidates,
            durationMs = durationMs,
            errorCategory = errorCategory,
            host = host
        )
    }

    fun onProviderRotated(
        epoch: Long,
        sessionId: Long?,
        fromProvider: SmartDnsProviderId?,
        toProvider: SmartDnsProviderId,
        attempt: Int,
        totalCandidates: Int,
        host: String?,
        reason: String
    ) {
        emit(
            type = SmartConnectEventType.PROVIDER_ROTATED,
            epoch = epoch,
            sessionId = sessionId,
            providerId = toProvider,
            attempt = attempt,
            totalCandidates = totalCandidates,
            errorCategory = reason,
            host = host,
            detail = "from=${fromProvider?.name ?: "NONE"} to=${toProvider.name}"
        )
    }

    fun onMediaPlaybackVerified(
        epoch: Long,
        sessionId: Long?,
        providerId: SmartDnsProviderId?,
        host: String?,
        durationMs: Long? = null
    ) {
        emit(
            type = SmartConnectEventType.MEDIA_PLAYBACK_VERIFIED,
            epoch = epoch,
            sessionId = sessionId,
            providerId = providerId,
            durationMs = durationMs,
            host = host
        )
    }

    fun onRecoveryBudgetExhausted(
        epoch: Long,
        sessionId: Long?,
        attempt: Int?,
        totalCandidates: Int?,
        host: String?,
        reason: String
    ) {
        emit(
            type = SmartConnectEventType.RECOVERY_BUDGET_EXHAUSTED,
            epoch = epoch,
            sessionId = sessionId,
            attempt = attempt,
            totalCandidates = totalCandidates,
            errorCategory = reason,
            host = host
        )
    }

    fun onRecoveryDecision(
        errorClass: SmartConnectErrorClass,
        attempt: Int,
        delayMs: Long,
        allowDnsSwitch: Boolean,
        reason: String,
        sessionId: Long? = null,
        totalCandidates: Int? = null,
        host: String? = null
    ) {
        if (!isDetailedLoggingEnabled()) return
        logDebug(
            "$TAG | recovery error=$errorClass attempt=$attempt" +
                (if (totalCandidates != null) "/$totalCandidates" else "") +
                " delayMs=$delayMs dnsSwitch=$allowDnsSwitch session=${formatAnonymousSessionId(sessionId)} " +
                "host=${sanitizeHostForLog(host)} reason=${sanitizeMessageForLog(reason)}"
        )
    }

    private fun logDebug(message: String) {
        if (!isDetailedLoggingEnabled()) return
        runCatching { Log.d(TAG, message) }
    }
}
