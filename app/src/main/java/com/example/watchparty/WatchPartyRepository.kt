package com.example.watchparty

import android.content.Context
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOf

data class WatchPartyAuthUser(
    val uid: String,
    val displayName: String,
    val email: String?
)

/**
 * Contract for Watch Party data & realtime operations, implemented by [WatchPartyRepository].
 * Enables deterministic JVM testing of listener teardown order and multi-device sync flows.
 */
interface WatchPartyGateway {
    fun currentSignedInUser(): WatchPartyAuthUser?
    fun observeSignedInUser(): Flow<WatchPartyAuthUser?>
    fun isRealtimeDatabaseConfigured(): Boolean
    suspend fun createRoom(
        content: WatchPartyContentDescriptor,
        initialPositionMs: Long,
        isPlaying: Boolean,
        liveOffsetMs: Long,
        playbackSpeed: Float = 1.0f
    ): Result<CreateRoomResponse>
    suspend fun joinRoom(rawCodeOrLink: String): Result<JoinRoomResponse>
    suspend fun leaveRoom(roomId: String): Result<Unit>
    suspend fun closeRoom(roomId: String): Result<Unit>
    suspend fun sendPlaybackCommand(
        roomId: String,
        action: WatchPartyPlaybackAction,
        playbackPositionMs: Long,
        isPlaying: Boolean,
        playbackSpeed: Float,
        liveOffsetMs: Long,
        content: WatchPartyContentDescriptor? = null
    ): Result<PlaybackCommandResponse>
    suspend fun sendPlaybackCommandTracked(
        roomId: String,
        action: WatchPartyPlaybackAction,
        playbackPositionMs: Long,
        isPlaying: Boolean,
        playbackSpeed: Float,
        liveOffsetMs: Long,
        content: WatchPartyContentDescriptor? = null,
        awaitHttpPermit: suspend () -> Boolean
    ): Result<PlaybackCommandResponse> {
        if (!awaitHttpPermit()) {
            throw CancellationException("Watch Party command aborted before HTTP dispatch")
        }
        return sendPlaybackCommand(
            roomId = roomId,
            action = action,
            playbackPositionMs = playbackPositionMs,
            isPlaying = isPlaying,
            playbackSpeed = playbackSpeed,
            liveOffsetMs = liveOffsetMs,
            content = content
        )
    }
    suspend fun sendMessage(roomId: String, rawText: String): Result<SendMessageResponse>
    fun observeRoom(uid: String, roomId: String): Flow<WatchPartyRoom?>
    fun observeParticipants(uid: String, roomId: String): Flow<List<WatchPartyParticipant>>
    fun observeMessages(uid: String, roomId: String): Flow<List<WatchPartyChatMessage>>
    fun observePlaybackState(roomId: String): Flow<WatchPartyPlaybackState?>
    fun observeLatestSyncEvent(roomId: String): Flow<WatchPartySyncEvent?>
    fun observePresence(roomId: String): Flow<Map<String, WatchPartyPresenceEntry>>
    fun observeServerTimeOffsetMs(): Flow<Long>
    fun attachSelfPresence(roomId: String, uid: String): Flow<WatchPartyConnectionState>
    suspend fun detachSelfPresence(roomId: String, uid: String)
}

/**
 * Coordinating repository for Soyken Play Watch Party ("Birlikte İzle").
 *
 * Responsibilities:
 * - Enforces Google Sign-In authentication (rejects unauthenticated or anonymous users).
 * - Coordinates Cloud Functions mutations ([WatchPartyApiClient]), named-DB Firestore read streams
 *   ([WatchPartyFirestoreService]), and RTDB low-latency sync/presence ([WatchPartyRealtimeService]).
 * - Enforces client-side join brute-force cooldown and chat rate-limiting alongside server limits.
 */
class WatchPartyRepository(
    context: Context,
    private val apiClient: WatchPartyApiClient = WatchPartyApiClient(context),
    private val firestoreService: WatchPartyFirestoreService = WatchPartyFirestoreService(context),
    private val realtimeService: WatchPartyRealtimeService = WatchPartyRealtimeService(context),
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : WatchPartyGateway {
    private val appContext = context.applicationContext

    @Volatile
    private var lastMessageSentAtMs: Long = 0L

    @Volatile
    private var consecutiveJoinFailures: Int = 0

    @Volatile
    private var joinCooldownUntilMs: Long = 0L

    private fun resolveAuth(): FirebaseAuth? {
        return runCatching {
            if (FirebaseApp.getApps(appContext).isEmpty()) {
                FirebaseApp.initializeApp(appContext)
            }
            Firebase.auth
        }.getOrNull()
    }

    override fun currentSignedInUser(): WatchPartyAuthUser? {
        val user = resolveAuth()?.currentUser ?: return null
        if (user.isAnonymous || user.uid.isBlank()) return null
        val fallbackName = user.email?.substringBefore('@')?.takeIf { it.isNotBlank() } ?: "İzleyici"
        val cleanName = user.displayName?.trim()?.takeIf { it.isNotBlank() } ?: fallbackName
        return WatchPartyAuthUser(
            uid = user.uid,
            displayName = cleanName.take(WatchPartyConfig.MAX_DISPLAY_NAME_LENGTH),
            email = user.email
        )
    }

    override fun observeSignedInUser(): Flow<WatchPartyAuthUser?> {
        val auth = resolveAuth() ?: return flowOf(null)
        return callbackFlow {
            val listener = FirebaseAuth.AuthStateListener {
                trySend(currentSignedInUser())
            }
            auth.addAuthStateListener(listener)
            awaitClose { auth.removeAuthStateListener(listener) }
        }
    }

    override fun isRealtimeDatabaseConfigured(): Boolean = realtimeService.isRealtimeDatabaseConfigured()

    fun isFirestoreAvailable(): Boolean = firestoreService.isAvailable()

    override suspend fun createRoom(
        content: WatchPartyContentDescriptor,
        initialPositionMs: Long,
        isPlaying: Boolean,
        liveOffsetMs: Long,
        playbackSpeed: Float
    ): Result<CreateRoomResponse> {
        val user = currentSignedInUser() ?: return Result.failure(WatchPartyError.NotSignedIn)
        if (!isRealtimeDatabaseConfigured()) {
            return Result.failure(WatchPartyError.RealtimeDatabaseNotConfigured)
        }
        return apiClient.createRoom(
            content = content,
            initialPositionMs = initialPositionMs,
            isPlaying = isPlaying,
            liveOffsetMs = liveOffsetMs,
            playbackSpeed = playbackSpeed,
            displayName = user.displayName
        )
    }

    override suspend fun joinRoom(rawCodeOrLink: String): Result<JoinRoomResponse> {
        val user = currentSignedInUser() ?: return Result.failure(WatchPartyError.NotSignedIn)
        if (!isRealtimeDatabaseConfigured()) {
            return Result.failure(WatchPartyError.RealtimeDatabaseNotConfigured)
        }

        val now = clockMs()
        if (now < joinCooldownUntilMs) {
            return Result.failure(
                WatchPartyError.TooManyFailedAttempts(retryAfterMs = joinCooldownUntilMs - now)
            )
        }

        val normalizedCode = WatchPartyCodeValidator.normalize(rawCodeOrLink)
        if (!WatchPartyCodeValidator.isValid(normalizedCode)) {
            recordJoinFailure(now)
            return Result.failure(WatchPartyError.InvalidRoomCode)
        }

        val result = apiClient.joinRoom(
            roomCode = normalizedCode,
            displayName = user.displayName
        )
        result.onSuccess {
            resetJoinFailures()
        }.onFailure { err ->
            when (err) {
                is WatchPartyError.RoomNotFound,
                is WatchPartyError.InvalidRoomCode -> recordJoinFailure(clockMs())
                is WatchPartyError.TooManyFailedAttempts -> {
                    joinCooldownUntilMs = clockMs() + err.retryAfterMs.coerceAtLeast(5_000L)
                }
            }
        }
        return result
    }

    override suspend fun leaveRoom(roomId: String): Result<Unit> {
        val user = currentSignedInUser()
        if (user != null && roomId.isNotBlank()) {
            realtimeService.detachSelfPresence(roomId = roomId, uid = user.uid)
        }
        return apiClient.leaveRoom(roomId)
    }

    override suspend fun closeRoom(roomId: String): Result<Unit> {
        val user = currentSignedInUser() ?: return Result.failure(WatchPartyError.NotSignedIn)
        if (roomId.isNotBlank()) {
            realtimeService.detachSelfPresence(roomId = roomId, uid = user.uid)
        }
        return apiClient.closeRoom(roomId)
    }

    override suspend fun sendPlaybackCommand(
        roomId: String,
        action: WatchPartyPlaybackAction,
        playbackPositionMs: Long,
        isPlaying: Boolean,
        playbackSpeed: Float,
        liveOffsetMs: Long,
        content: WatchPartyContentDescriptor?
    ): Result<PlaybackCommandResponse> {
        return sendPlaybackCommandTracked(
            roomId = roomId,
            action = action,
            playbackPositionMs = playbackPositionMs,
            isPlaying = isPlaying,
            playbackSpeed = playbackSpeed,
            liveOffsetMs = liveOffsetMs,
            content = content,
            awaitHttpPermit = { true }
        )
    }

    override suspend fun sendPlaybackCommandTracked(
        roomId: String,
        action: WatchPartyPlaybackAction,
        playbackPositionMs: Long,
        isPlaying: Boolean,
        playbackSpeed: Float,
        liveOffsetMs: Long,
        content: WatchPartyContentDescriptor?,
        awaitHttpPermit: suspend () -> Boolean
    ): Result<PlaybackCommandResponse> {
        currentSignedInUser() ?: return Result.failure(WatchPartyError.NotSignedIn)
        if (!isRealtimeDatabaseConfigured()) {
            return Result.failure(WatchPartyError.RealtimeDatabaseNotConfigured)
        }
        return apiClient.sendPlaybackCommand(
            roomId = roomId,
            action = action,
            playbackPositionMs = playbackPositionMs,
            isPlaying = isPlaying,
            playbackSpeed = playbackSpeed,
            liveOffsetMs = liveOffsetMs,
            content = content,
            awaitHttpPermit = awaitHttpPermit
        )
    }

    override suspend fun sendMessage(roomId: String, rawText: String): Result<SendMessageResponse> {
        currentSignedInUser() ?: return Result.failure(WatchPartyError.NotSignedIn)
        val validation = WatchPartyMessageValidator.validateAndSanitize(rawText)
        if (validation is WatchPartyMessageValidator.ValidationResult.Invalid) {
            return Result.failure(WatchPartyError.MessageInvalid(validation.reason))
        }
        val sanitized = (validation as WatchPartyMessageValidator.ValidationResult.Valid).sanitizedText

        val now = clockMs()
        val elapsedSinceLast = now - lastMessageSentAtMs
        if (lastMessageSentAtMs > 0L && elapsedSinceLast in 0 until WatchPartyConfig.MIN_MESSAGE_INTERVAL_MS) {
            val remaining = WatchPartyConfig.MIN_MESSAGE_INTERVAL_MS - elapsedSinceLast
            return Result.failure(WatchPartyError.RateLimited(retryAfterMs = remaining))
        }

        val result = apiClient.sendMessage(roomId = roomId, sanitizedText = sanitized)
        if (result.isSuccess) {
            lastMessageSentAtMs = clockMs()
        }
        return result
    }

    override fun observeRoom(uid: String, roomId: String): Flow<WatchPartyRoom?> =
        firestoreService.observeRoom(uid, roomId)

    override fun observeParticipants(uid: String, roomId: String): Flow<List<WatchPartyParticipant>> =
        firestoreService.observeParticipants(uid, roomId)

    override fun observeMessages(uid: String, roomId: String): Flow<List<WatchPartyChatMessage>> =
        firestoreService.observeMessages(uid, roomId)

    override fun observePlaybackState(roomId: String): Flow<WatchPartyPlaybackState?> =
        realtimeService.observePlaybackState(roomId)

    override fun observeLatestSyncEvent(roomId: String): Flow<WatchPartySyncEvent?> =
        realtimeService.observeLatestSyncEvent(roomId)

    override fun observePresence(roomId: String): Flow<Map<String, WatchPartyPresenceEntry>> =
        realtimeService.observePresence(roomId)

    override fun observeServerTimeOffsetMs(): Flow<Long> =
        realtimeService.observeServerTimeOffsetMs()

    override fun attachSelfPresence(roomId: String, uid: String): Flow<WatchPartyConnectionState> =
        realtimeService.attachSelfPresence(roomId, uid)

    override suspend fun detachSelfPresence(roomId: String, uid: String) {
        realtimeService.detachSelfPresence(roomId, uid)
    }

    private fun recordJoinFailure(nowMs: Long) {
        consecutiveJoinFailures += 1
        if (consecutiveJoinFailures >= WatchPartyConfig.MAX_JOIN_FAILURES_BEFORE_COOLDOWN) {
            joinCooldownUntilMs = nowMs + WatchPartyConfig.JOIN_COOLDOWN_MS
            consecutiveJoinFailures = 0
        }
    }

    private fun resetJoinFailures() {
        consecutiveJoinFailures = 0
        joinCooldownUntilMs = 0L
    }
}
