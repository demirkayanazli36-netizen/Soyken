package com.example.watchparty

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import com.example.service.FirebaseAppCheckConfig
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

data class CreateRoomResponse(
    val roomId: String,
    val roomCode: String,
    val hostId: String,
    val commandSequence: Long,
    val serverTimestamp: Long
)

data class JoinRoomResponse(
    val roomId: String,
    val roomCode: String,
    val hostId: String,
    val role: WatchPartyRole,
    val participantCount: Int,
    val content: WatchPartyContentDescriptor
)

data class PlaybackCommandResponse(
    val roomId: String,
    val commandSequence: Long,
    val serverTimestamp: Long,
    val httpAttempts: Int = 1
)

data class SendMessageResponse(
    val messageId: String,
    val serverTimestamp: Long
)

internal data class WatchPartyHttpResponse(
    val code: Int,
    val body: String,
    val retryAfterHeader: String? = null
) {
    val isSuccessful: Boolean
        get() = code in 200..299
}

/**
 * Authenticated HTTPS client for Watch Party Cloud Functions.
 *
 * Security invariants:
 * - Every request requires a valid non-anonymous Firebase Auth ID token (`Authorization: Bearer`).
 * - Every request attaches a Firebase App Check token (`X-Firebase-AppCheck`).
 * - Allows AT MOST 1 automatic retry per logical request, strictly when the server explicitly
 *   rejects authentication (`401 INVALID_APP_CHECK_TOKEN`, `MISSING_APP_CHECK_TOKEN`, or
 *   `INVALID_AUTH_TOKEN`), forcing a refresh of the rejected credential.
 * - NEVER automatically retries on network errors, timeouts, or HTTP 5xx (no duplicate side effects).
 * - Never sends or accepts `streamUrl`, M3U credentials, or playlist tokens.
 * - Never touches existing `verifyPlaySubscription` or `playRtdnWebhook` billing endpoints.
 */
class WatchPartyApiClient(
    context: Context,
    private val baseUrl: String = BuildConfig.WATCH_PARTY_FUNCTIONS_BASE_URL
) {
    private val appContext = context.applicationContext

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12L, TimeUnit.SECONDS)
            .readTimeout(20L, TimeUnit.SECONDS)
            .writeTimeout(12L, TimeUnit.SECONDS)
            // Never silently retry POST mutations on ambiguous connection drops.
            .retryOnConnectionFailure(false)
            .build()
    }

    private fun resolveFirebaseAuth(): FirebaseAuth? {
        return runCatching {
            if (FirebaseApp.getApps(appContext).isEmpty()) {
                FirebaseApp.initializeApp(appContext)
            }
            Firebase.auth
        }.getOrNull()
    }

    suspend fun createRoom(
        content: WatchPartyContentDescriptor,
        initialPositionMs: Long,
        isPlaying: Boolean,
        liveOffsetMs: Long,
        displayName: String?,
        playbackSpeed: Float = 1.0f
    ): Result<CreateRoomResponse> {
        val payload = JSONObject().apply {
            put("contentId", content.contentId)
            put("contentType", content.contentType.wireValue)
            put("contentTitle", content.title)
            put("normalizedTitle", content.normalizedTitle)
            put("tvgId", content.tvgId)
            put("categoryHint", content.categoryHint)
            put("playbackPosition", initialPositionMs.coerceAtLeast(0L))
            put("isPlaying", isPlaying)
            put("playbackSpeed", WatchPartySyncEngine.clampPlaybackSpeed(playbackSpeed).toDouble())
            put("liveOffset", liveOffsetMs.coerceAtLeast(0L))
            if (!displayName.isNullOrBlank()) {
                put("displayName", displayName.trim().take(WatchPartyConfig.MAX_DISPLAY_NAME_LENGTH))
            }
        }
        return postJson(WatchPartyConfig.ENDPOINT_CREATE_ROOM, payload) { json ->
            CreateRoomResponse(
                roomId = json.getString("roomId"),
                roomCode = json.getString("roomCode"),
                hostId = json.optString("hostId", ""),
                commandSequence = json.optLong("commandSequence", 1L),
                serverTimestamp = json.optLong("serverTimestamp", System.currentTimeMillis())
            )
        }
    }

    suspend fun joinRoom(
        roomCode: String,
        displayName: String?
    ): Result<JoinRoomResponse> {
        val normalizedCode = WatchPartyCodeValidator.normalize(roomCode)
        if (!WatchPartyCodeValidator.isValid(normalizedCode)) {
            return Result.failure(WatchPartyError.InvalidRoomCode)
        }
        val payload = JSONObject().apply {
            put("roomCode", normalizedCode)
            if (!displayName.isNullOrBlank()) {
                put("displayName", displayName.trim().take(WatchPartyConfig.MAX_DISPLAY_NAME_LENGTH))
            }
        }
        return postJson(WatchPartyConfig.ENDPOINT_JOIN_ROOM, payload) { json ->
            JoinRoomResponse(
                roomId = json.getString("roomId"),
                roomCode = json.optString("roomCode", normalizedCode),
                hostId = json.optString("hostId", ""),
                role = WatchPartyRole.fromWire(json.optString("role", "MEMBER")),
                participantCount = json.optInt("participantCount", 1),
                content = WatchPartyContentDescriptor(
                    contentId = json.optString("contentId", ""),
                    contentType = WatchPartyContentType.fromWire(json.optString("contentType", "LIVE_TV")),
                    title = json.optString("contentTitle", ""),
                    normalizedTitle = json.optString("normalizedTitle", ""),
                    tvgId = json.optString("tvgId", ""),
                    categoryHint = json.optString("categoryHint", "")
                )
            )
        }
    }

    suspend fun leaveRoom(roomId: String): Result<Unit> {
        val trimmedRoomId = roomId.trim()
        if (trimmedRoomId.isEmpty()) return Result.success(Unit)
        val payload = JSONObject().apply {
            put("roomId", trimmedRoomId)
        }
        return postJson(WatchPartyConfig.ENDPOINT_LEAVE_ROOM, payload) { Unit }
    }

    suspend fun closeRoom(roomId: String): Result<Unit> {
        val trimmedRoomId = roomId.trim()
        if (trimmedRoomId.isEmpty()) return Result.success(Unit)
        val payload = JSONObject().apply {
            put("roomId", trimmedRoomId)
        }
        return postJson(WatchPartyConfig.ENDPOINT_CLOSE_ROOM, payload) { Unit }
    }

    suspend fun sendPlaybackCommand(
        roomId: String,
        action: WatchPartyPlaybackAction,
        playbackPositionMs: Long,
        isPlaying: Boolean,
        playbackSpeed: Float,
        liveOffsetMs: Long,
        content: WatchPartyContentDescriptor? = null,
        onHttpAttempt: (() -> Unit)? = null
    ): Result<PlaybackCommandResponse> {
        val payload = JSONObject().apply {
            put("roomId", roomId.trim())
            put("action", action.wireValue)
            put("playbackPosition", playbackPositionMs.coerceAtLeast(0L))
            put("isPlaying", isPlaying)
            put("playbackSpeed", WatchPartySyncEngine.clampPlaybackSpeed(playbackSpeed).toDouble())
            put("liveOffset", liveOffsetMs.coerceAtLeast(0L))
            if (content != null) {
                put("contentId", content.contentId)
                put("contentType", content.contentType.wireValue)
                put("contentTitle", content.title)
                put("normalizedTitle", content.normalizedTitle)
                put("tvgId", content.tvgId)
                put("categoryHint", content.categoryHint)
            }
        }
        var attempts = 0
        return postJson(
            endpoint = WatchPartyConfig.ENDPOINT_PLAYBACK_COMMAND,
            bodyJson = payload,
            onHttpAttempt = {
                attempts += 1
                onHttpAttempt?.invoke()
            }
        ) { json ->
            PlaybackCommandResponse(
                roomId = json.optString("roomId", roomId),
                commandSequence = json.optLong("commandSequence", 0L),
                serverTimestamp = json.optLong("serverTimestamp", System.currentTimeMillis()),
                httpAttempts = attempts.coerceAtLeast(1)
            )
        }
    }

    suspend fun sendMessage(
        roomId: String,
        sanitizedText: String
    ): Result<SendMessageResponse> {
        val payload = JSONObject().apply {
            put("roomId", roomId.trim())
            put("text", sanitizedText)
        }
        return postJson(WatchPartyConfig.ENDPOINT_SEND_MESSAGE, payload) { json ->
            SendMessageResponse(
                messageId = json.optString("messageId", ""),
                serverTimestamp = json.optLong("serverTimestamp", System.currentTimeMillis())
            )
        }
    }

    private suspend fun <T> postJson(
        endpoint: String,
        bodyJson: JSONObject,
        onHttpAttempt: (() -> Unit)? = null,
        parser: (JSONObject) -> T
    ): Result<T> = withContext(Dispatchers.IO) {
        val user = resolveFirebaseAuth()?.currentUser
        if (user == null || user.isAnonymous) {
            return@withContext Result.failure(WatchPartyError.NotSignedIn)
        }

        val cleanBase = baseUrl.trimEnd('/')
        val fullUrl = "$cleanBase/$endpoint"
        val bodyStringPayload = bodyJson.toString()

        FirebaseAppCheckConfig.initialize(appContext)

        executeAuthenticatedPost(
            endpoint = endpoint,
            getAuthToken = { forceRefresh ->
                try {
                    user.getIdToken(forceRefresh).await()?.token
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to obtain Firebase ID token for $endpoint (forceRefresh=$forceRefresh)")
                    null
                }
            },
            getAppCheckToken = { forceRefresh ->
                FirebaseAppCheckConfig.getAppCheckToken(forceRefresh = forceRefresh)
            },
            executeHttp = { idToken, appCheckToken ->
                val requestBuilder = Request.Builder()
                    .url(fullUrl)
                    .header("Authorization", "Bearer $idToken")
                    .header("Content-Type", "application/json")
                    .post(bodyStringPayload.toRequestBody(JSON_MEDIA_TYPE))

                if (!appCheckToken.isNullOrBlank()) {
                    requestBuilder.header("X-Firebase-AppCheck", appCheckToken)
                }

                httpClient.newCall(requestBuilder.build()).execute().use { response ->
                    WatchPartyHttpResponse(
                        code = response.code,
                        body = response.body?.string().orEmpty(),
                        retryAfterHeader = response.header("Retry-After")
                    )
                }
            },
            parseSuccess = { responseBody ->
                val json = if (responseBody.isBlank()) JSONObject() else JSONObject(responseBody)
                parser(json)
            },
            onHttpAttempt = onHttpAttempt,
            logWarn = { msg -> Log.w(TAG, msg) },
            logError = { msg, err -> Log.e(TAG, msg, err) }
        )
    }

    companion object {
        private const val TAG = "WatchPartyApiClient"
        private const val MAX_AUTOMATIC_AUTH_RETRIES = 1
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * Pure, unit-testable HTTP & credential-refresh executor for Watch Party POST endpoints.
         *
         * Rules enforced strictly:
         * - At most [MAX_AUTOMATIC_AUTH_RETRIES] (1) automatic retry per logical request.
         * - Automatic retry is permitted ONLY when the server explicitly responds HTTP 401 with:
         *   - `INVALID_APP_CHECK_TOKEN` or `MISSING_APP_CHECK_TOKEN` -> forces App Check refresh
         *   - `INVALID_AUTH_TOKEN` -> forces Firebase ID token refresh (`getIdToken(true)`)
         * - Network errors, timeouts, SSL failures, HTTP 5xx, and non-auth errors NEVER retry.
         */
        internal suspend fun <T> executeAuthenticatedPost(
            endpoint: String,
            getAuthToken: suspend (forceRefresh: Boolean) -> String?,
            getAppCheckToken: suspend (forceRefresh: Boolean) -> String?,
            executeHttp: suspend (idToken: String, appCheckToken: String?) -> WatchPartyHttpResponse,
            parseSuccess: (String) -> T,
            onHttpAttempt: (() -> Unit)? = null,
            logWarn: (String) -> Unit = {},
            logError: (String, Throwable?) -> Unit = { _, _ -> }
        ): Result<T> {
            var forceRefreshAuth = false
            var forceRefreshAppCheck = false
            var cachedIdToken: String? = null
            var cachedAppCheckToken: String? = null

            for (attempt in 0..MAX_AUTOMATIC_AUTH_RETRIES) {
                val idToken = if (cachedIdToken == null || forceRefreshAuth) {
                    val fresh = getAuthToken(forceRefreshAuth)
                    forceRefreshAuth = false
                    cachedIdToken = fresh
                    fresh
                } else {
                    cachedIdToken
                }

                if (idToken.isNullOrBlank()) {
                    return Result.failure(WatchPartyError.NotSignedIn)
                }

                val appCheckToken = if (attempt == 0 || forceRefreshAppCheck) {
                    val fresh = getAppCheckToken(forceRefreshAppCheck)
                    forceRefreshAppCheck = false
                    cachedAppCheckToken = fresh
                    fresh
                } else {
                    cachedAppCheckToken
                }

                try {
                    onHttpAttempt?.invoke()
                    val response = executeHttp(idToken, appCheckToken)
                    if (response.isSuccessful) {
                        return Result.success(parseSuccess(response.body))
                    }

                    val errorCode = extractJsonStringField(response.body, "error")
                    val canRetry = attempt < MAX_AUTOMATIC_AUTH_RETRIES && response.code == 401
                    if (canRetry) {
                        when (errorCode) {
                            "INVALID_APP_CHECK_TOKEN",
                            "MISSING_APP_CHECK_TOKEN" -> {
                                logWarn("App Check rejected ($errorCode) on $endpoint; refreshing once.")
                                forceRefreshAppCheck = true
                                continue
                            }
                            "INVALID_AUTH_TOKEN" -> {
                                logWarn("Auth token rejected ($errorCode) on $endpoint; refreshing once.")
                                forceRefreshAuth = true
                                continue
                            }
                        }
                    }

                    return Result.failure(
                        parseServerError(
                            httpCode = response.code,
                            responseBody = response.body,
                            retryAfterHeader = response.retryAfterHeader
                        )
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SocketTimeoutException) {
                    logWarn("WatchParty API timeout on $endpoint")
                    return Result.failure(WatchPartyError.NetworkUnavailable)
                } catch (e: UnknownHostException) {
                    logWarn("WatchParty API DNS failure on $endpoint")
                    return Result.failure(WatchPartyError.NetworkUnavailable)
                } catch (e: ConnectException) {
                    logWarn("WatchParty API connect failure on $endpoint")
                    return Result.failure(WatchPartyError.NetworkUnavailable)
                } catch (e: SSLException) {
                    logWarn("WatchParty API SSL failure on $endpoint")
                    return Result.failure(
                        WatchPartyError.ServerError(
                            httpCode = 0,
                            serverCode = "SSL_ERROR",
                            detail = "Güvenli bağlantı kurulamadı. Cihaz tarih/saat ayarlarını kontrol edin."
                        )
                    )
                } catch (e: IOException) {
                    logWarn("WatchParty API IO error on $endpoint")
                    return Result.failure(WatchPartyError.NetworkUnavailable)
                } catch (e: Exception) {
                    logError("WatchParty API unexpected error on $endpoint", e)
                    return Result.failure(
                        WatchPartyError.Unknown("Sunucu yanıtı işlenemedi.")
                    )
                }
            }

            return Result.failure(WatchPartyError.NetworkUnavailable)
        }

        /**
         * Pure-Kotlin JSON string/long/boolean field parsers so [parseServerError] works cleanly in
         * both Android runtime and pure JVM unit tests without depending on Android stubbed JSONObject.
         */
        internal fun extractJsonStringField(body: String, key: String): String {
            if (body.isBlank()) return ""
            val regex = Regex(""""$key"\s*:\s*"((?:[^"\\]|\\.)*)"""")
            val raw = regex.find(body)?.groupValues?.getOrNull(1) ?: return ""
            return raw.replace("\\\"", "\"").replace("\\n", "\n")
        }

        internal fun extractJsonLongField(body: String, key: String, defaultValue: Long = 0L): Long {
            if (body.isBlank()) return defaultValue
            val regex = Regex(""""$key"\s*:\s*(\d+)""")
            return regex.find(body)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: defaultValue
        }

        internal fun extractJsonBooleanField(
            body: String,
            key: String,
            defaultValue: Boolean = false
        ): Boolean {
            if (body.isBlank()) return defaultValue
            val regex = Regex(""""$key"\s*:\s*(true|false)""")
            return when (regex.find(body)?.groupValues?.getOrNull(1)) {
                "true" -> true
                "false" -> false
                else -> defaultValue
            }
        }

        internal fun parseRetryAfterHeaderMs(
            rawHeader: String?,
            nowWallMs: Long = System.currentTimeMillis()
        ): Long? {
            val trimmed = rawHeader?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            trimmed.toLongOrNull()?.let { seconds ->
                return (seconds * 1_000L).coerceIn(1_000L, 60_000L)
            }
            return runCatching {
                val fmt = java.text.SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", java.util.Locale.US)
                val targetMs = fmt.parse(trimmed)?.time ?: return null
                (targetMs - nowWallMs).coerceIn(1_000L, 60_000L)
            }.getOrNull()
        }

        fun parseServerError(
            httpCode: Int,
            responseBody: String,
            retryAfterHeader: String? = null
        ): WatchPartyError {
            val serverCode = extractJsonStringField(responseBody, "error")
            val serverMessage = extractJsonStringField(responseBody, "message")
            val jsonRetryAfterMs = extractJsonLongField(responseBody, "retryAfterMs", -1L)
            val headerRetryAfterMs = parseRetryAfterHeaderMs(retryAfterHeader)
            val retryAfterMs = when {
                jsonRetryAfterMs > 0L && headerRetryAfterMs != null -> maxOf(jsonRetryAfterMs, headerRetryAfterMs)
                jsonRetryAfterMs > 0L -> jsonRetryAfterMs
                headerRetryAfterMs != null -> headerRetryAfterMs
                else -> 5_000L
            }.coerceIn(1_000L, 60_000L)
            val cleanupPending = extractJsonBooleanField(responseBody, "cleanupPending", false)

            return when (serverCode) {
                "INVALID_APP_CHECK_TOKEN" -> WatchPartyError.AppCheckFailed(
                    serverCode = serverCode,
                    detail = serverMessage.ifBlank {
                        "Uygulama güvenlik doğrulaması (App Check) başarısız oldu. Lütfen tekrar deneyin."
                    }
                )
                "MISSING_APP_CHECK_TOKEN" -> WatchPartyError.AppCheckFailed(
                    serverCode = serverCode,
                    detail = serverMessage.ifBlank {
                        "Uygulama güvenlik doğrulaması eksik. Lütfen uygulamayı güncelleyip tekrar deneyin."
                    }
                )
                "UNAUTHENTICATED", "INVALID_AUTH_TOKEN" -> WatchPartyError.NotSignedIn
                "INVALID_ROOM_CODE" -> WatchPartyError.InvalidRoomCode
                "ROOM_NOT_FOUND" -> WatchPartyError.RoomNotFound
                "ROOM_FULL" -> WatchPartyError.RoomFull
                "ROOM_CLOSED" -> WatchPartyError.RoomClosed
                "FORBIDDEN_HOST_ONLY" -> WatchPartyError.UnauthorizedHostAction
                "PREMIUM_REQUIRED" -> WatchPartyError.PremiumRequired
                "ENTITLEMENT_CHECK_FAILED" -> WatchPartyError.EntitlementCheckFailed
                "NOT_ROOM_MEMBER" -> WatchPartyError.NotRoomMember
                "RATE_LIMITED" -> WatchPartyError.RateLimited(retryAfterMs)
                "TOO_MANY_FAILED_ATTEMPTS" -> WatchPartyError.TooManyFailedAttempts(retryAfterMs)
                "RTDB_NOT_CONFIGURED" -> WatchPartyError.RealtimeDatabaseNotConfigured
                "FORBIDDEN_STREAM_URL" -> WatchPartyError.ServerError(
                    httpCode = httpCode,
                    serverCode = serverCode,
                    detail = serverMessage.ifBlank { "Yayın bağlantısı oda verilerine kaydedilemez." }
                )
                "INVALID_MESSAGE" -> WatchPartyError.MessageInvalid(
                    serverMessage.ifBlank { "Mesaj formatı geçersiz." }
                )
                else -> when (httpCode) {
                    401 -> WatchPartyError.NotSignedIn
                    403 -> WatchPartyError.UnauthorizedHostAction
                    404 -> WatchPartyError.ServerError(
                        httpCode = 404,
                        serverCode = serverCode.ifBlank { "ENDPOINT_NOT_FOUND" },
                        detail = serverMessage.ifBlank {
                            "Birlikte İzle sunucu servisi henüz yayınlanmamış (404)."
                        }
                    )
                    429 -> WatchPartyError.RateLimited(retryAfterMs)
                    else -> WatchPartyError.ServerError(
                        httpCode = httpCode,
                        serverCode = serverCode,
                        detail = serverMessage.ifBlank {
                            "Birlikte İzle sunucusu isteği işleyemedi ($httpCode)."
                        },
                        cleanupPending = cleanupPending
                    )
                }
            }
        }
    }
}
