package com.example.watchparty

import androidx.annotation.Keep
import com.example.data.model.Channel
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.PropertyName
import com.google.firebase.firestore.ServerTimestamp
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

object WatchPartyConfig {
    const val MAX_PARTICIPANTS = 10
    const val ROOM_CODE_LENGTH = 6
    const val ROOM_CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    const val MAX_MESSAGE_LENGTH = 300
    const val MIN_MESSAGE_INTERVAL_MS = 1_500L
    const val MAX_DISPLAY_NAME_LENGTH = 40
    const val MAX_JOIN_FAILURES_BEFORE_COOLDOWN = 5
    const val JOIN_COOLDOWN_MS = 15_000L
    const val MAX_OBSERVED_MESSAGES = 100L
    const val MIN_HTTP_PLAYBACK_COMMAND_INTERVAL_MS = 550L
    const val PLAYBACK_COMMAND_RATE_WINDOW_MS = 15_000L
    const val MAX_HTTP_PLAYBACK_COMMANDS_PER_15SEC = 28

    const val INVITE_URI_SCHEME = "soykenplay"
    const val INVITE_URI_HOST = "watchparty"

    // Firestore paths (provisioned named database ONLY)
    const val COLLECTION_ROOMS = "watch_party_rooms"
    const val SUBCOLLECTION_PARTICIPANTS = "participants"
    const val SUBCOLLECTION_MESSAGES = "messages"

    // Realtime Database paths
    const val RTDB_ROOT = "watch_party_rtdb"
    const val RTDB_ROOMS = "rooms"
    const val RTDB_NODE_MEMBERS = "members"
    const val RTDB_NODE_PLAYBACK_STATE = "playbackState"
    const val RTDB_NODE_SYNC_EVENTS = "synchronizationEvents"
    const val RTDB_NODE_PRESENCE = "presence"
    const val RTDB_NODE_CONNECTION_STATUS = "connectionStatus"

    // Cloud Functions endpoints
    const val ENDPOINT_CREATE_ROOM = "createWatchPartyRoom"
    const val ENDPOINT_JOIN_ROOM = "joinWatchPartyRoom"
    const val ENDPOINT_LEAVE_ROOM = "leaveWatchPartyRoom"
    const val ENDPOINT_PLAYBACK_COMMAND = "sendPlaybackCommand"
    const val ENDPOINT_CLOSE_ROOM = "closeWatchPartyRoom"
    const val ENDPOINT_SEND_MESSAGE = "sendWatchPartyMessage"
}

enum class WatchPartyContentType(val wireValue: String) {
    LIVE_TV("LIVE_TV"),
    VOD("VOD");

    companion object {
        fun fromWire(value: String?): WatchPartyContentType {
            return when (value?.trim()?.uppercase(Locale.ROOT)) {
                "VOD", "MOVIE", "SERIES" -> VOD
                else -> LIVE_TV
            }
        }
    }
}

enum class WatchPartyPlaybackAction(val wireValue: String) {
    PLAY("PLAY"),
    PAUSE("PAUSE"),
    SEEK("SEEK"),
    RESUME("RESUME"),
    CONTENT_CHANGE("CONTENT_CHANGE");

    companion object {
        fun fromWire(value: String?): WatchPartyPlaybackAction {
            return entries.firstOrNull {
                it.wireValue.equals(value?.trim(), ignoreCase = true)
            } ?: PLAY
        }
    }
}

enum class WatchPartyRoomStatus(val wireValue: String) {
    ACTIVE("ACTIVE"),
    CLOSING("CLOSING"),
    CLOSED("CLOSED");

    companion object {
        fun fromWire(value: String?): WatchPartyRoomStatus {
            return when (value?.trim()?.uppercase(Locale.ROOT)) {
                "ACTIVE" -> ACTIVE
                "CLOSING" -> CLOSING
                else -> CLOSED
            }
        }
    }
}

enum class WatchPartyRole(val wireValue: String) {
    HOST("HOST"),
    MEMBER("MEMBER");

    companion object {
        fun fromWire(value: String?): WatchPartyRole {
            return if (value.equals("HOST", ignoreCase = true)) HOST else MEMBER
        }
    }
}

enum class WatchPartyConnectionState {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING
}

/**
 * Privacy-preserving content descriptor shared across room participants.
 *
 * SECURITY INVARIANT: This descriptor MUST NEVER contain streamUrl, M3U URLs,
 * usernames, passwords, tokens, playlist IDs, or HTTP headers. Every participant
 * resolves the actual playback URL strictly from their own local M3U/M3U8 library.
 */
data class WatchPartyContentDescriptor(
    val contentId: String,
    val contentType: WatchPartyContentType,
    val title: String,
    val normalizedTitle: String,
    val tvgId: String = "",
    val categoryHint: String = ""
) {
    companion object {
        private val QUALITY_NOISE_REGEX = Regex(
            """\b(4k|uhd|fhd|hd|sd|hevc|h265|h264|raw|vip|tr|en|de|us|uk|50fps|60fps|1080p|720p|2160p)\b""",
            RegexOption.IGNORE_CASE
        )
        private val NON_ALNUM_REGEX = Regex("""[^a-z0-9\s]""")
        private val MULTISPACE_REGEX = Regex("""\s+""")
        private val VOD_EXTENSION_REGEX = Regex(
            """\.(mp4|mkv|avi|mov|m4v|webm)$""",
            RegexOption.IGNORE_CASE
        )
        private val VOD_PATH_REGEX = Regex(
            """/(movie|movies|vod|series|film|films|dizi|diziler|sinema|cinema|episode|episodes|ondemand|on-demand)(/|$)""",
            RegexOption.IGNORE_CASE
        )
        private val EXPLICIT_LIVE_URL_REGEX = Regex(
            """(/live/|\.ts$|/mpegts$|live\.php$)""",
            RegexOption.IGNORE_CASE
        )
        private val COMBINING_MARKS_REGEX = Regex("""\p{InCombiningDiacriticalMarks}+""")

        /**
         * Locale-independent Turkish & Unicode normalizer that safely handles
         * `İ` (U+0130), `I`, `ı` (U+0131), decomposed combining dot above (`I\u0307`),
         * and Turkish diacritics (`Ğ/Ü/Ş/Ö/Ç`) without depending on device locale.
         */
        fun normalizeTurkishForMatch(raw: String): String {
            if (raw.isEmpty()) return ""
            val nfc = Normalizer.normalize(raw, Normalizer.Form.NFC)
            val folded = buildString(nfc.length) {
                for (ch in nfc) {
                    when (ch) {
                        'İ', 'I', 'ı' -> append('i')
                        'Ğ', 'ğ' -> append('g')
                        'Ü', 'ü' -> append('u')
                        'Ş', 'ş' -> append('s')
                        'Ö', 'o', 'ö' -> append('o')
                        'Ç', 'ç' -> append('c')
                        else -> append(ch)
                    }
                }
            }.lowercase(Locale.ROOT)
            return Normalizer.normalize(folded, Normalizer.Form.NFD)
                .replace(COMBINING_MARKS_REGEX, "")
        }

        /**
         * Strips Kodi/IPTV pipe header suffixes (`|User-Agent=...`), fragments (`#...`),
         * and query parameters (`?...`) before inspecting URL paths or file extensions.
         */
        fun stripUrlDecorations(rawUrl: String): String {
            return rawUrl.trim()
                .substringBefore('|')
                .substringBefore('#')
                .substringBefore('?')
                .trim()
        }

        fun normalizeTitle(rawTitle: String): String {
            val decomposed = normalizeTurkishForMatch(rawTitle)
            val stripped = decomposed
                .replace(NON_ALNUM_REGEX, " ")
                .replace(QUALITY_NOISE_REGEX, " ")
                .replace(MULTISPACE_REGEX, " ")
                .trim()
            return stripped.ifBlank {
                decomposed.replace(NON_ALNUM_REGEX, " ").replace(MULTISPACE_REGEX, " ").trim()
            }
        }

        fun inferContentType(channel: Channel): WatchPartyContentType {
            val cleanUrl = stripUrlDecorations(channel.streamUrl)
            val looksLikeVodStream = VOD_EXTENSION_REGEX.containsMatchIn(cleanUrl) ||
                VOD_PATH_REGEX.containsMatchIn(cleanUrl)
            if (looksLikeVodStream) {
                return WatchPartyContentType.VOD
            }

            val looksLikeExplicitLiveUrl = EXPLICIT_LIVE_URL_REGEX.containsMatchIn(cleanUrl)
            val categoryNormalized = normalizeTurkishForMatch(channel.category)
            val looksLikeVodCategory = categoryNormalized.contains("film") ||
                categoryNormalized.contains("movie") ||
                categoryNormalized.contains("vod") ||
                categoryNormalized.contains("dizi") ||
                categoryNormalized.contains("series") ||
                categoryNormalized.contains("sinema") ||
                categoryNormalized.contains("cinema")

            return if (looksLikeVodCategory && !looksLikeExplicitLiveUrl) {
                WatchPartyContentType.VOD
            } else {
                WatchPartyContentType.LIVE_TV
            }
        }

        /**
         * Resolves the authoritative content type for [channel], preferring verified ready
         * ExoPlayer timeline telemetry over static category/URL heuristics.
         *
         * Rules:
         * - Ready timeline with `isLive == true` -> `LIVE_TV` (preserves DVR Live TV even when
         *   `durationMs > 0` or `positionMs > 0`).
         * - Ready timeline with `!isLive && durationMs > 0L` -> `VOD` (no minimum duration threshold,
         *   supports short VOD clips as well as HLS/DASH/MP4/MKV/extensionless VOD).
         * - Unready player (`!isReady || !isTimelineReady`) -> falls back to [inferContentType]
         *   without forcing `LIVE_TV`.
         */
        fun resolveEffectiveContentType(
            channel: Channel,
            telemetry: WatchPartyPlayerTelemetry?
        ): WatchPartyContentType {
            if (telemetry != null && telemetry.isReady && telemetry.isTimelineReady) {
                return when {
                    telemetry.isLive -> WatchPartyContentType.LIVE_TV
                    telemetry.durationMs > 0L -> WatchPartyContentType.VOD
                    else -> inferContentType(channel)
                }
            }
            return inferContentType(channel)
        }

        /**
         * Computes the deterministic `contentId` for the opposite [WatchPartyContentType]
         * of the same local [Channel] (used strictly for backward-compatible matching when
         * a room transitions between `wp_live_tv_*` and `wp_vod_*` for the exact same content).
         */
        fun alternateContentIdFor(
            channel: Channel,
            primaryType: WatchPartyContentType
        ): String {
            val alternateType = if (primaryType == WatchPartyContentType.VOD) {
                WatchPartyContentType.LIVE_TV
            } else {
                WatchPartyContentType.VOD
            }
            val safeTitle = channel.name.trim().take(120)
            val safeTvgId = channel.tvgId?.trim()?.take(96).orEmpty()
            val normalized = normalizeTitle(safeTitle)
            return buildDeterministicContentId(
                contentType = alternateType,
                tvgId = safeTvgId,
                normalizedTitle = normalized
            )
        }

        /**
         * Validates whether two descriptors/identities sharing a cross-type contentId hash
         * genuinely represent the same item without equating unrelated items that happen to
         * share a title.
         */
        fun areCrossTypeMetadataCompatible(
            incomingTvgId: String,
            incomingCategoryHint: String,
            localTvgId: String,
            localCategoryHint: String
        ): Boolean {
            val cleanIncomingTvg = incomingTvgId.trim()
            val cleanLocalTvg = localTvgId.trim()
            if (cleanIncomingTvg.isNotEmpty() || cleanLocalTvg.isNotEmpty()) {
                if (!cleanIncomingTvg.equals(cleanLocalTvg, ignoreCase = true)) {
                    return false
                }
            }
            val cleanIncomingCat = normalizeTurkishForMatch(incomingCategoryHint.trim())
            val cleanLocalCat = normalizeTurkishForMatch(localCategoryHint.trim())
            if (cleanIncomingCat.isNotEmpty() && cleanLocalCat.isNotEmpty()) {
                if (cleanIncomingCat != cleanLocalCat) {
                    return false
                }
            }
            return true
        }

        /**
         * Builds a safe [WatchPartyContentDescriptor] from a local [Channel] without ever
         * copying or hashing [Channel.streamUrl] or any credential-bearing fields.
         */
        fun fromChannel(
            channel: Channel,
            contentType: WatchPartyContentType = inferContentType(channel)
        ): WatchPartyContentDescriptor {
            val safeTitle = channel.name.trim().take(120)
            val safeTvgId = channel.tvgId?.trim()?.take(96).orEmpty()
            val safeCategory = channel.category.trim().take(80)
            val normalized = normalizeTitle(safeTitle)
            val contentId = buildDeterministicContentId(
                contentType = contentType,
                tvgId = safeTvgId,
                normalizedTitle = normalized
            )
            return WatchPartyContentDescriptor(
                contentId = contentId,
                contentType = contentType,
                title = safeTitle,
                normalizedTitle = normalized,
                tvgId = safeTvgId,
                categoryHint = safeCategory
            )
        }

        fun buildDeterministicContentId(
            contentType: WatchPartyContentType,
            tvgId: String,
            normalizedTitle: String
        ): String {
            val keySource = if (tvgId.isNotBlank()) {
                "${contentType.wireValue}:tvg:${tvgId.trim().lowercase(Locale.ROOT)}"
            } else {
                "${contentType.wireValue}:title:${normalizedTitle.trim().lowercase(Locale.ROOT)}"
            }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(keySource.toByteArray(Charsets.UTF_8))
            val hex = digest.take(10).joinToString("") { "%02x".format(it) }
            return "wp_${contentType.wireValue.lowercase(Locale.ROOT)}_$hex"
        }
    }
}

object WatchPartyCodeValidator {
    private val VALID_CODE_REGEX = Regex("""^[A-Z0-9]{6}$""")
    private val INVITE_CODE_PARAM_REGEX = Regex(
        """(?:[?&]code=|/watchparty/(?:join/)?)([A-Za-z0-9\-]{6,10})""",
        RegexOption.IGNORE_CASE
    )

    /**
     * Normalizes either a direct 6-character room code (e.g. "ab2-3cd") or an invite link
     * (e.g. "soykenplay://watchparty/join?code=AB23CD") into a clean 6-char uppercase code.
     */
    fun normalize(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val extracted = INVITE_CODE_PARAM_REGEX.find(trimmed)?.groupValues?.getOrNull(1) ?: trimmed
        return extracted
            .replace("-", "")
            .replace(" ", "")
            .uppercase(Locale.ROOT)
    }

    fun isValid(raw: String): Boolean {
        val normalized = normalize(raw)
        return VALID_CODE_REGEX.matches(normalized)
    }

    fun buildInviteLink(roomCode: String): String {
        val normalized = normalize(roomCode)
        return "${WatchPartyConfig.INVITE_URI_SCHEME}://${WatchPartyConfig.INVITE_URI_HOST}/join?code=$normalized"
    }

    /**
     * Strictly validates a Watch Party invite URI (`soykenplay://watchparty/join?code=XXXXXX`)
     * and returns the normalized 6-character uppercase room code, or `null` if invalid.
     * Never auto-joins or auto-creates a room.
     */
    fun extractDeepLinkRoomCode(rawUri: String?): String? {
        val trimmed = rawUri?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase(Locale.ROOT)
        val expectedPrefix =
            "${WatchPartyConfig.INVITE_URI_SCHEME}://${WatchPartyConfig.INVITE_URI_HOST}"
        if (!lower.startsWith(expectedPrefix)) return null

        val afterHost = trimmed.substring(expectedPrefix.length)
        if (afterHost.isNotEmpty() &&
            !afterHost.startsWith("/") &&
            !afterHost.startsWith("?")
        ) {
            return null
        }

        val queryPart = afterHost.substringAfter('?', "")
        val codeFromQuery = queryPart
            .split('&')
            .mapNotNull { pair ->
                val idx = pair.indexOf('=')
                if (idx <= 0) return@mapNotNull null
                val key = pair.substring(0, idx).trim().lowercase(Locale.ROOT)
                val value = pair.substring(idx + 1).trim()
                if (key == "code") value else null
            }
            .firstOrNull()

        val rawCandidate = codeFromQuery ?: run {
            val pathPart = afterHost.substringBefore('?').trim('/')
            val segments = pathPart.split('/').filter { it.isNotBlank() }
            if (segments.size == 2 && segments[0].equals("join", ignoreCase = true)) {
                segments[1]
            } else {
                null
            }
        } ?: return null

        val cleaned = rawCandidate
            .replace("-", "")
            .replace(" ", "")
            .uppercase(Locale.ROOT)
        return cleaned.takeIf { VALID_CODE_REGEX.matches(it) }
    }
}

object WatchPartyMessageValidator {
    private val CONTROL_CHARS_REGEX = Regex("""[\p{Cntrl}&&[^\n]]""")
    private val MULTIPLE_NEWLINES_REGEX = Regex("""\n{3,}""")

    sealed class ValidationResult {
        data class Valid(val sanitizedText: String) : ValidationResult()
        data class Invalid(val reason: String) : ValidationResult()
    }

    fun validateAndSanitize(raw: String): ValidationResult {
        val cleaned = raw
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace(CONTROL_CHARS_REGEX, "")
            .replace(MULTIPLE_NEWLINES_REGEX, "\n\n")
            .trim()

        if (cleaned.isEmpty()) {
            return ValidationResult.Invalid("Boş mesaj gönderilemez.")
        }
        if (cleaned.length > WatchPartyConfig.MAX_MESSAGE_LENGTH) {
            return ValidationResult.Invalid(
                "Mesaj en fazla ${WatchPartyConfig.MAX_MESSAGE_LENGTH} karakter olabilir."
            )
        }
        return ValidationResult.Valid(cleaned)
    }
}

@Keep
@IgnoreExtraProperties
data class WatchPartyRoom(
    @DocumentId val id: String = "",
    val roomCode: String = "",
    val hostId: String = "",
    val hostDisplayName: String = "",
    val status: String = WatchPartyRoomStatus.ACTIVE.wireValue,
    val contentId: String = "",
    val contentType: String = WatchPartyContentType.LIVE_TV.wireValue,
    val contentTitle: String = "",
    val normalizedTitle: String = "",
    val tvgId: String = "",
    val categoryHint: String = "",
    val maxParticipants: Int = WatchPartyConfig.MAX_PARTICIPANTS,
    val participantCount: Int = 0,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
    val closedAt: Timestamp? = null
) {
    val parsedStatus: WatchPartyRoomStatus
        get() = WatchPartyRoomStatus.fromWire(status)

    val parsedContentType: WatchPartyContentType
        get() = WatchPartyContentType.fromWire(contentType)

    val isActiveRoom: Boolean
        get() = parsedStatus == WatchPartyRoomStatus.ACTIVE

    fun toContentDescriptor(): WatchPartyContentDescriptor = WatchPartyContentDescriptor(
        contentId = contentId,
        contentType = parsedContentType,
        title = contentTitle,
        normalizedTitle = normalizedTitle,
        tvgId = tvgId,
        categoryHint = categoryHint
    )
}

@Keep
@IgnoreExtraProperties
data class WatchPartyParticipant(
    @DocumentId val uid: String = "",
    val displayName: String = "",
    val role: String = WatchPartyRole.MEMBER.wireValue,
    @get:PropertyName("isConnected")
    @PropertyName("isConnected")
    val connected: Boolean = true,
    @ServerTimestamp val joinedAt: Timestamp? = null,
    @ServerTimestamp val lastActiveAt: Timestamp? = null
) {
    val parsedRole: WatchPartyRole
        get() = WatchPartyRole.fromWire(role)

    val isHostRole: Boolean
        get() = parsedRole == WatchPartyRole.HOST
}

@Keep
@IgnoreExtraProperties
data class WatchPartyChatMessage(
    @DocumentId val id: String = "",
    val roomId: String = "",
    val senderUid: String = "",
    val senderName: String = "",
    val senderRole: String = WatchPartyRole.MEMBER.wireValue,
    val text: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null
) {
    val createdAtMillis: Long
        get() = createdAt?.toDate()?.time ?: 0L
}

/**
 * Authoritative playback state published exclusively by Cloud Functions to RTDB at:
 * `watch_party_rtdb/rooms/{roomId}/playbackState`
 */
data class WatchPartyPlaybackState(
    val roomId: String = "",
    val contentId: String = "",
    val contentType: WatchPartyContentType = WatchPartyContentType.LIVE_TV,
    val playbackPosition: Long = 0L,
    val isPlaying: Boolean = false,
    val playbackSpeed: Float = 1.0f,
    val serverTimestamp: Long = 0L,
    val liveOffset: Long = 0L,
    val commandSequence: Long = 0L,
    val hostId: String = "",
    val action: WatchPartyPlaybackAction = WatchPartyPlaybackAction.PLAY,
    val contentTitle: String = "",
    val normalizedTitle: String = "",
    val tvgId: String = "",
    val categoryHint: String = ""
) {
    fun toContentDescriptor(): WatchPartyContentDescriptor = WatchPartyContentDescriptor(
        contentId = contentId,
        contentType = contentType,
        title = contentTitle,
        normalizedTitle = normalizedTitle,
        tvgId = tvgId,
        categoryHint = categoryHint
    )
}

data class WatchPartySyncEvent(
    val eventId: String = "",
    val roomId: String = "",
    val action: WatchPartyPlaybackAction = WatchPartyPlaybackAction.PLAY,
    val commandSequence: Long = 0L,
    val actorUid: String = "",
    val targetPositionMs: Long = 0L,
    val liveOffsetMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val contentId: String = "",
    val contentTitle: String = "",
    val serverTimestamp: Long = 0L
)

data class WatchPartyPresenceEntry(
    val uid: String = "",
    val online: Boolean = false,
    val connectedAt: Long = 0L,
    val lastSeenAt: Long = 0L,
    val connectionState: String = "OFFLINE"
)

/**
 * Player telemetry contract passed into [WatchPartySyncEngine] by the ExoPlayer bridge
 * (integrated in Stage 4 without coupling Stage 2 to Media3/PlayerView).
 */
data class WatchPartyPlayerTelemetry(
    val positionMs: Long,
    val durationMs: Long = 0L,
    val isPlaying: Boolean,
    val isLive: Boolean,
    val isDvrSupported: Boolean = false,
    val liveOffsetMs: Long = 0L,
    val playbackSpeed: Float = 1.0f,
    val activeContentId: String = "",
    val isReady: Boolean = true,
    val isTimelineReady: Boolean = true,
    val isBuffering: Boolean = false,
    val isSeekable: Boolean = !isLive,
    val mediaGeneration: Long = 0L,
    val activeChannelKey: String = "",
    val alternateContentId: String = "",
    val activeTvgId: String = "",
    val activeCategoryHint: String = ""
)

sealed class WatchPartyError(
    val code: String,
    val userMessage: String
) : Exception(userMessage) {

    data object NotSignedIn : WatchPartyError(
        code = "UNAUTHENTICATED",
        userMessage = "Birlikte İzle özelliğini kullanmak için Google hesabınızla giriş yapın."
    )

    data object RealtimeDatabaseNotConfigured : WatchPartyError(
        code = "RTDB_NOT_CONFIGURED",
        userMessage = "Gerçek zamanlı senkronizasyon servisi henüz yapılandırılmamış. Firebase Console üzerinden Realtime Database etkinleştirilip URL tanımlanmalıdır."
    )

    data object InvalidRoomCode : WatchPartyError(
        code = "INVALID_ROOM_CODE",
        userMessage = "Oda kodu 6 karakterli harf ve rakamlardan oluşmalıdır."
    )

    data object RoomNotFound : WatchPartyError(
        code = "ROOM_NOT_FOUND",
        userMessage = "Bu oda koduna ait aktif bir Birlikte İzle odası bulunamadı."
    )

    data object RoomFull : WatchPartyError(
        code = "ROOM_FULL",
        userMessage = "Bu oda dolu. En fazla ${WatchPartyConfig.MAX_PARTICIPANTS} kişi aynı anda katılabilir."
    )

    data object RoomClosed : WatchPartyError(
        code = "ROOM_CLOSED",
        userMessage = "Bu Birlikte İzle odası kapatılmış."
    )

    data object UnauthorizedHostAction : WatchPartyError(
        code = "FORBIDDEN_HOST_ONLY",
        userMessage = "Oynatma kontrolü yalnızca oda sahibine aittir."
    )

    data object PremiumRequired : WatchPartyError(
        code = "PREMIUM_REQUIRED",
        userMessage = "Birlikte İzle odası oluşturmak ve oynatmayı yönetmek için aktif Soyken Premium aboneliği gereklidir."
    )

    data object EntitlementCheckFailed : WatchPartyError(
        code = "ENTITLEMENT_CHECK_FAILED",
        userMessage = "Abonelik durumunuz şu anda doğrulanamadı. Lütfen birkaç saniye sonra tekrar deneyin."
    )

    data object NotRoomMember : WatchPartyError(
        code = "NOT_ROOM_MEMBER",
        userMessage = "Bu oda için aktif üyeliğiniz bulunmuyor."
    )

    data class RateLimited(val retryAfterMs: Long = 5_000L) : WatchPartyError(
        code = "RATE_LIMITED",
        userMessage = "Çok hızlı işlem yaptınız. Lütfen ${(retryAfterMs / 1000L).coerceAtLeast(1L)} saniye bekleyip tekrar deneyin."
    )

    data class TooManyFailedAttempts(val retryAfterMs: Long = 15_000L) : WatchPartyError(
        code = "TOO_MANY_FAILED_ATTEMPTS",
        userMessage = "Çok fazla hatalı oda kodu denemesi yapıldı. Lütfen ${(retryAfterMs / 1000L).coerceAtLeast(1L)} saniye sonra tekrar deneyin."
    )

    data class MessageInvalid(val reason: String) : WatchPartyError(
        code = "INVALID_MESSAGE",
        userMessage = reason
    )

    data object NetworkUnavailable : WatchPartyError(
        code = "NETWORK_UNAVAILABLE",
        userMessage = "Sunucuya bağlanılamadı. İnternet bağlantınızı kontrol edip tekrar deneyin."
    )

    data class AppCheckFailed(
        val serverCode: String = "INVALID_APP_CHECK_TOKEN",
        val detail: String = "Uygulama güvenlik doğrulaması (App Check) başarısız oldu. Lütfen tekrar deneyin."
    ) : WatchPartyError(
        code = serverCode.ifBlank { "INVALID_APP_CHECK_TOKEN" },
        userMessage = detail.ifBlank {
            "Uygulama güvenlik doğrulaması (App Check) başarısız oldu. Lütfen tekrar deneyin."
        }
    )

    data class ContentUnavailable(val contentTitle: String) : WatchPartyError(
        code = "CONTENT_UNAVAILABLE",
        userMessage = "\"$contentTitle\" içeriği mevcut listenizde bulunamadı. Kendi listenizden eşleşen yayını seçebilirsiniz."
    )

    data class ContentAmbiguous(val contentTitle: String) : WatchPartyError(
        code = "CONTENT_AMBIGUOUS",
        userMessage = "\"$contentTitle\" için listenizde birden fazla eşleşme bulundu. Lütfen doğru yayını manuel olarak seçin."
    )

    data object HostDisconnected : WatchPartyError(
        code = "HOST_DISCONNECTED",
        userMessage = "Oda sahibinin bağlantısı geçici olarak kesildi. Yeniden bağlanması bekleniyor."
    )

    data class ServerError(
        val httpCode: Int,
        val serverCode: String,
        val detail: String,
        val cleanupPending: Boolean = false
    ) : WatchPartyError(
        code = serverCode.ifBlank { "HTTP_$httpCode" },
        userMessage = detail.ifBlank { "Sunucu isteği işleyemedi ($httpCode)." }
    )

    data class SyncUncertain(
        val detail: String = "Ağ zaman aşımı veya sunucu hatası nedeniyle son oynatma komutunun uygulanıp uygulanmadığı doğrulanamadı. Lütfen 'Yeniden Senkronize Et' ile oda durumunu kontrol edin."
    ) : WatchPartyError(
        code = "SYNC_UNCERTAIN",
        userMessage = detail.ifBlank {
            "Ağ zaman aşımı veya sunucu hatası nedeniyle son oynatma komutunun uygulanıp uygulanmadığı doğrulanamadı. Lütfen 'Yeniden Senkronize Et' ile oda durumunu kontrol edin."
        }
    )

    data class Unknown(val detail: String) : WatchPartyError(
        code = "UNKNOWN",
        userMessage = detail.ifBlank { "Beklenmeyen bir hata oluştu." }
    )
}
