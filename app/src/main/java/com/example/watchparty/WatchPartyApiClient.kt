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
    val serverTimestamp: Long
)

data class SendMessageResponse(
    val messageId: String,
    val serverTimestamp: Long
)

/**
 * Authenticated HTTPS client for Watch Party Cloud Functions.
 *
 * Security invariants:
 * - Every request requires a valid non-anonymous Firebase Auth ID token (`Authorization: Bearer`).
 * - Every request attaches a Firebase App Check token (`X-Firebase-AppCheck`) with 1x forced refresh
 *   on HTTP 401 `INVALID_APP_CHECK_TOKEN`.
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
            .retryOnConnectionFailure(true)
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
        displayName: String?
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
        content: WatchPartyContentDescriptor? = null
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
        return postJson(WatchPartyConfig.ENDPOINT_PLAYBACK_COMMAND, payload) { json ->
            PlaybackCommandResponse(
                roomId = json.optString("roomId", roomId),
                commandSequence = json.optLong("commandSequence", 0L),
                serverTimestamp = json.optLong("serverTimestamp", System.currentTimeMillis())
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
        parser: (JSONObject) -> T
    ): Result<T> = withContext(Dispatchers.IO) {
        val user = resolveFirebaseAuth()?.currentUser
        if (user == null || user.isAnonymous) {
            return@withContext Result.failure(WatchPartyError.NotSignedIn)
        }

        val idToken = try {
            user.getIdToken(false).await()?.token
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to obtain Firebase ID token for $endpoint: ${e.message}")
            null
        } ?: return@withContext Result.failure(WatchPartyError.NotSignedIn)

        val cleanBase = baseUrl.trimEnd('/')
        val fullUrl = "$cleanBase/$endpoint"
        val bodyStringPayload = bodyJson.toString()

        FirebaseAppCheckConfig.initialize(appContext)
        var forceRefreshAppCheck = false

        for (attempt in 1..2) {
            try {
                val appCheckToken = FirebaseAppCheckConfig.getAppCheckToken(
                    forceRefresh = forceRefreshAppCheck
                )
                forceRefreshAppCheck = false

                val requestBuilder = Request.Builder()
                    .url(fullUrl)
                    .header("Authorization", "Bearer $idToken")
                    .header("Content-Type", "application/json")
                    .post(bodyStringPayload.toRequestBody(JSON_MEDIA_TYPE))

                if (!appCheckToken.isNullOrBlank()) {
                    requestBuilder.header("X-Firebase-AppCheck", appCheckToken)
                }

                httpClient.newCall(requestBuilder.build()).execute().use { response ->
                    val responseBody = response.body?.string().orEmpty()
                    if (response.isSuccessful) {
                        val json = if (responseBody.isBlank()) JSONObject() else JSONObject(responseBody)
                        return@withContext Result.success(parser(json))
                    }

                    val errorCode = extractJsonStringField(responseBody, "error")
                    if (response.code == 401 &&
                        errorCode == "INVALID_APP_CHECK_TOKEN" &&
                        attempt == 1
                    ) {
                        Log.w(TAG, "App Check token rejected on $endpoint; refreshing once.")
                        forceRefreshAppCheck = true
                        return@use
                    }

                    return@withContext Result.failure(
                        parseServerError(response.code, responseBody)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SocketTimeoutException) {
                Log.w(TAG, "WatchParty API timeout on $endpoint: ${e.message}")
                return@withContext Result.failure(WatchPartyError.NetworkUnavailable)
            } catch (e: UnknownHostException) {
                Log.w(TAG, "WatchParty API DNS failure on $endpoint: ${e.message}")
                return@withContext Result.failure(WatchPartyError.NetworkUnavailable)
            } catch (e: ConnectException) {
                Log.w(TAG, "WatchParty API connect failure on $endpoint: ${e.message}")
                return@withContext Result.failure(WatchPartyError.NetworkUnavailable)
            } catch (e: SSLException) {
                Log.w(TAG, "WatchParty API SSL failure on $endpoint: ${e.message}")
                return@withContext Result.failure(
                    WatchPartyError.ServerError(
                        httpCode = 0,
                        serverCode = "SSL_ERROR",
                        detail = "Güvenli bağlantı kurulamadı. Cihaz tarih/saat ayarlarını kontrol edin."
                    )
                )
            } catch (e: IOException) {
                Log.w(TAG, "WatchParty API IO error on $endpoint: ${e.message}")
                return@withContext Result.failure(WatchPartyError.NetworkUnavailable)
            } catch (e: Exception) {
                Log.e(TAG, "WatchParty API unexpected error on $endpoint", e)
                return@withContext Result.failure(
                    WatchPartyError.Unknown(e.localizedMessage ?: "Sunucu yanıtı işlenemedi.")
                )
            }
        }

        Result.failure(WatchPartyError.NetworkUnavailable)
    }

    companion object {
        private const val TAG = "WatchPartyApiClient"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * Pure-Kotlin JSON string/long field parser so [parseServerError] works cleanly in both
         * Android runtime and pure JVM unit tests without depending on Android stubbed JSONObject.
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

        fun parseServerError(httpCode: Int, responseBody: String): WatchPartyError {
            val serverCode = extractJsonStringField(responseBody, "error")
            val serverMessage = extractJsonStringField(responseBody, "message")
            val retryAfterMs = extractJsonLongField(responseBody, "retryAfterMs", 5_000L)

            return when (serverCode) {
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
                        }
                    )
                }
            }
        }
    }
}
