package com.example.watchparty

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.model.Channel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class WatchPartyUiState(
    val currentUser: WatchPartyAuthUser? = null,
    val activeRoomId: String? = null,
    val room: WatchPartyRoom? = null,
    val participants: List<WatchPartyParticipant> = emptyList(),
    val messages: List<WatchPartyChatMessage> = emptyList(),
    val playbackState: WatchPartyPlaybackState? = null,
    val latestSyncEvent: WatchPartySyncEvent? = null,
    val presenceByUid: Map<String, WatchPartyPresenceEntry> = emptyMap(),
    val connectionState: WatchPartyConnectionState = WatchPartyConnectionState.DISCONNECTED,
    val serverTimeOffsetMs: Long = 0L,
    val isRealtimeConfigured: Boolean = false,
    val isBusy: Boolean = false,
    val error: WatchPartyError? = null,
    val notice: String? = null,
    val lastAppliedCommandSequence: Long = 0L,
    val pendingSyncDecision: WatchPartySyncDecision? = null,
    val hostOnline: Boolean = true,
    val hostPremiumExpired: Boolean = false
) {
    val isInRoom: Boolean
        get() = !activeRoomId.isNullOrBlank()

    val isHost: Boolean
        get() {
            val uid = currentUser?.uid ?: return false
            val hostUid = room?.hostId?.takeIf { it.isNotBlank() }
                ?: playbackState?.hostId?.takeIf { it.isNotBlank() }
                ?: return false
            return uid == hostUid
        }

    val roomCode: String
        get() = room?.roomCode.orEmpty()

    val inviteLink: String
        get() = roomCode.takeIf { it.isNotBlank() }?.let { WatchPartyCodeValidator.buildInviteLink(it) }.orEmpty()

    val participantCount: Int
        get() = participants.size.takeIf { it > 0 } ?: (room?.participantCount ?: 0)
}

/**
 * Pure coroutine session controller driving [WatchPartyViewModel].
 *
 * Guarantees controlled RTDB listener teardown ordering:
 * - On [leaveRoom] and [closeRoom], RTDB read/presence observers are cancelled BEFORE calling
 *   the backend mutation that removes `members/{uid}`, preventing `PERMISSION_DENIED` races.
 * - On remote room closure (host closes room), an RTDB [WatchPartyRealtimePermissionRevokedException]
 *   cancels RTDB observers quietly and allows the Firestore `status = CLOSED` snapshot to deliver
 *   the clean closure notice without flashing a permission error.
 */
class WatchPartySessionController(
    private val gateway: WatchPartyGateway,
    private val scope: CoroutineScope,
    private val permissionRevokedGraceMs: Long = 600L,
    private val logWarn: (String) -> Unit = { msg -> runCatching { Log.w(TAG, msg) } },
    private val logError: (String, Throwable?) -> Unit = { msg, err -> runCatching { Log.e(TAG, msg, err) } }
) {
    private val _uiState = MutableStateFlow(
        WatchPartyUiState(
            currentUser = gateway.currentSignedInUser(),
            isRealtimeConfigured = gateway.isRealtimeDatabaseConfigured()
        )
    )
    val uiState: StateFlow<WatchPartyUiState> = _uiState.asStateFlow()

    private val rtdbRoomJobs = mutableListOf<Job>()
    private val firestoreRoomJobs = mutableListOf<Job>()
    private var permissionRevokedFallbackJob: Job? = null
    private var forceResyncPending: Boolean = false

    @Volatile
    private var isExitingRoom: Boolean = false

    init {
        scope.launch {
            gateway.observeSignedInUser().collect { authUser ->
                val previousUid = _uiState.value.currentUser?.uid
                _uiState.update { it.copy(currentUser = authUser) }
                if (authUser == null && previousUid != null && _uiState.value.isInRoom) {
                    clearActiveRoomState(notice = "Oturum kapatıldığı için Birlikte İzle odasından çıkıldı.")
                }
            }
        }
    }

    fun activeRtdbListenerCount(): Int = rtdbRoomJobs.count { it.isActive }

    fun activeFirestoreListenerCount(): Int = firestoreRoomJobs.count { it.isActive }

    fun createRoom(
        content: WatchPartyContentDescriptor,
        initialPositionMs: Long = 0L,
        isPlaying: Boolean = true,
        liveOffsetMs: Long = 0L
    ) {
        if (_uiState.value.isBusy) return
        scope.launch {
            _uiState.update { it.copy(isBusy = true, error = null, notice = null) }
            try {
                val result = gateway.createRoom(
                    content = content,
                    initialPositionMs = initialPositionMs,
                    isPlaying = isPlaying,
                    liveOffsetMs = liveOffsetMs
                )
                result.onSuccess { response ->
                    val uid = gateway.currentSignedInUser()?.uid
                    if (uid == null) {
                        _uiState.update { it.copy(isBusy = false, error = WatchPartyError.NotSignedIn) }
                        return@onSuccess
                    }
                    isExitingRoom = false
                    val initialRoom = WatchPartyRoom(
                        id = response.roomId,
                        roomCode = response.roomCode,
                        hostId = response.hostId.ifBlank { uid },
                        hostDisplayName = gateway.currentSignedInUser()?.displayName.orEmpty(),
                        status = WatchPartyRoomStatus.ACTIVE.wireValue,
                        contentId = content.contentId,
                        contentType = content.contentType.wireValue,
                        contentTitle = content.title,
                        normalizedTitle = content.normalizedTitle,
                        tvgId = content.tvgId,
                        categoryHint = content.categoryHint,
                        maxParticipants = WatchPartyConfig.MAX_PARTICIPANTS,
                        participantCount = 1
                    )
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            activeRoomId = response.roomId,
                            room = initialRoom,
                            lastAppliedCommandSequence = response.commandSequence,
                            notice = "Oda oluşturuldu: ${response.roomCode}"
                        )
                    }
                    startObservingRoom(uid = uid, roomId = response.roomId)
                }.onFailure { err ->
                    _uiState.update {
                        it.copy(isBusy = false, error = mapThrowableToError(err))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun joinRoom(rawCodeOrLink: String) {
        if (_uiState.value.isBusy) return
        scope.launch {
            _uiState.update { it.copy(isBusy = true, error = null, notice = null) }
            try {
                val result = gateway.joinRoom(rawCodeOrLink)
                result.onSuccess { response ->
                    val uid = gateway.currentSignedInUser()?.uid
                    if (uid == null) {
                        _uiState.update { it.copy(isBusy = false, error = WatchPartyError.NotSignedIn) }
                        return@onSuccess
                    }
                    isExitingRoom = false
                    forceResyncPending = true
                    val joinedRoom = WatchPartyRoom(
                        id = response.roomId,
                        roomCode = response.roomCode,
                        hostId = response.hostId,
                        status = WatchPartyRoomStatus.ACTIVE.wireValue,
                        contentId = response.content.contentId,
                        contentType = response.content.contentType.wireValue,
                        contentTitle = response.content.title,
                        normalizedTitle = response.content.normalizedTitle,
                        tvgId = response.content.tvgId,
                        categoryHint = response.content.categoryHint,
                        maxParticipants = WatchPartyConfig.MAX_PARTICIPANTS,
                        participantCount = response.participantCount
                    )
                    _uiState.update {
                        it.copy(
                            isBusy = false,
                            activeRoomId = response.roomId,
                            room = joinedRoom,
                            lastAppliedCommandSequence = 0L,
                            notice = "Odaya katıldınız: ${response.roomCode}"
                        )
                    }
                    startObservingRoom(uid = uid, roomId = response.roomId)
                }.onFailure { err ->
                    _uiState.update {
                        it.copy(isBusy = false, error = mapThrowableToError(err))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun leaveRoom() {
        val roomId = _uiState.value.activeRoomId ?: return
        if (isExitingRoom) return
        isExitingRoom = true
        // Cancel all RTDB observers BEFORE backend removes RTDB members/{uid}
        // so active listeners never race into PERMISSION_DENIED.
        // Note: gateway.leaveRoom still executes detachSelfPresence while members/{uid} is true.
        cancelRtdbRoomJobs()
        scope.launch {
            _uiState.update { it.copy(isBusy = true, error = null) }
            try {
                val result = gateway.leaveRoom(roomId)
                clearActiveRoomState(
                    notice = if (result.isSuccess) "Birlikte İzle odasından ayrıldınız." else null,
                    error = result.exceptionOrNull()?.let { mapThrowableToError(it) }
                )
            } catch (e: CancellationException) {
                isExitingRoom = false
                throw e
            }
        }
    }

    fun closeRoom() {
        val state = _uiState.value
        val roomId = state.activeRoomId ?: return
        if (!state.isHost) {
            _uiState.update { it.copy(error = WatchPartyError.UnauthorizedHostAction) }
            return
        }
        if (isExitingRoom) return
        isExitingRoom = true
        val uid = state.currentUser?.uid
        // Cancel all RTDB observers BEFORE backend wipes watch_party_rtdb/rooms/{roomId}.
        cancelRtdbRoomJobs()
        scope.launch {
            _uiState.update { it.copy(isBusy = true, error = null) }
            try {
                val result = gateway.closeRoom(roomId)
                result.onSuccess {
                    clearActiveRoomState(notice = "Birlikte İzle odası kapatıldı.")
                }.onFailure { err ->
                    isExitingRoom = false
                    if (!uid.isNullOrBlank() && _uiState.value.activeRoomId == roomId) {
                        startRtdbObservers(uid = uid, roomId = roomId)
                    }
                    _uiState.update { it.copy(isBusy = false, error = mapThrowableToError(err)) }
                }
            } catch (e: CancellationException) {
                isExitingRoom = false
                throw e
            }
        }
    }

    fun sendHostPlaybackCommand(
        action: WatchPartyPlaybackAction,
        playbackPositionMs: Long,
        isPlaying: Boolean,
        playbackSpeed: Float = 1.0f,
        liveOffsetMs: Long = 0L,
        content: WatchPartyContentDescriptor? = null
    ) {
        val state = _uiState.value
        val roomId = state.activeRoomId ?: return
        if (!state.isHost) {
            _uiState.update { it.copy(error = WatchPartyError.UnauthorizedHostAction) }
            return
        }
        scope.launch {
            try {
                val result = gateway.sendPlaybackCommand(
                    roomId = roomId,
                    action = action,
                    playbackPositionMs = playbackPositionMs,
                    isPlaying = isPlaying,
                    playbackSpeed = playbackSpeed,
                    liveOffsetMs = liveOffsetMs,
                    content = content
                )
                result.onSuccess { response ->
                    _uiState.update { current ->
                        current.copy(
                            lastAppliedCommandSequence = maxOf(
                                current.lastAppliedCommandSequence,
                                response.commandSequence
                            ),
                            hostPremiumExpired = false,
                            error = null
                        )
                    }
                }.onFailure { err ->
                    val mapped = mapThrowableToError(err)
                    _uiState.update { current ->
                        current.copy(
                            hostPremiumExpired = current.hostPremiumExpired ||
                                mapped is WatchPartyError.PremiumRequired,
                            error = mapped
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    fun sendChatMessage(rawText: String) {
        val roomId = _uiState.value.activeRoomId ?: return
        scope.launch {
            try {
                val result = gateway.sendMessage(roomId = roomId, rawText = rawText)
                result.onFailure { err ->
                    _uiState.update { it.copy(error = mapThrowableToError(err)) }
                }
            } catch (e: CancellationException) {
                throw e
            }
        }
    }

    /**
     * Evaluates the latest authoritative [WatchPartyPlaybackState] against local player telemetry.
     * Called by the Stage 4 ExoPlayer adapter whenever playback state arrives or on periodic drift checks.
     */
    fun evaluatePlayerTelemetry(
        telemetry: WatchPartyPlayerTelemetry,
        nowClientMs: Long = System.currentTimeMillis()
    ): WatchPartySyncDecision? {
        val state = _uiState.value
        val incoming = state.playbackState ?: return null
        if (!state.isInRoom) return null

        // Host is the source of truth unless an explicit manual/reconnect resync was requested.
        if (state.isHost && !forceResyncPending) return null

        val decision = WatchPartySyncEngine.evaluate(
            incoming = incoming,
            telemetry = telemetry,
            lastAppliedSequence = state.lastAppliedCommandSequence,
            serverTimeOffsetMs = state.serverTimeOffsetMs,
            forceResync = forceResyncPending,
            nowClientMs = nowClientMs
        )

        if (decision !is WatchPartySyncDecision.IgnoreStale) {
            forceResyncPending = false
            _uiState.update { current ->
                current.copy(
                    lastAppliedCommandSequence = maxOf(
                        current.lastAppliedCommandSequence,
                        decision.sequence
                    ),
                    pendingSyncDecision = if (decision is WatchPartySyncDecision.NoOp) null else decision
                )
            }
        }
        return decision
    }

    fun consumeSyncDecision(sequence: Long) {
        _uiState.update { current ->
            if (current.pendingSyncDecision?.sequence == sequence) {
                current.copy(pendingSyncDecision = null)
            } else {
                current
            }
        }
    }

    fun requestManualResync() {
        if (!_uiState.value.isInRoom) return
        forceResyncPending = true
        _uiState.update { it.copy(notice = "Yayın oda ile yeniden senkronize ediliyor…") }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    fun clearNotice() {
        _uiState.update { it.copy(notice = null) }
    }

    fun dispose() {
        cancelAllRoomJobs()
    }

    private fun startObservingRoom(uid: String, roomId: String) {
        cancelAllRoomJobs()
        startFirestoreObservers(uid = uid, roomId = roomId)
        startRtdbObservers(uid = uid, roomId = roomId)
    }

    private fun startFirestoreObservers(uid: String, roomId: String) {
        cancelFirestoreRoomJobs()

        firestoreRoomJobs += scope.launch {
            gateway.observeRoom(uid = uid, roomId = roomId)
                .catch { err ->
                    if (isExitingRoom) return@catch
                    if (err is WatchPartyFirestorePermissionRevokedException) {
                        clearActiveRoomState(notice = "Oda sahibi Birlikte İzle odasını kapattı.")
                    } else {
                        logError("observeRoom failed", err)
                        _uiState.update { it.copy(error = mapThrowableToError(err)) }
                    }
                }
                .collect { room ->
                    if (room == null) return@collect
                    if (!room.isActiveRoom) {
                        clearActiveRoomState(notice = "Oda sahibi Birlikte İzle odasını kapattı.")
                        return@collect
                    }
                    _uiState.update { it.copy(room = room) }
                }
        }

        firestoreRoomJobs += scope.launch {
            gateway.observeParticipants(uid = uid, roomId = roomId)
                .catch { err ->
                    if (!isExitingRoom) {
                        logWarn("observeParticipants failed: ${err.message}")
                    }
                }
                .collect { participants ->
                    _uiState.update { it.copy(participants = participants) }
                }
        }

        firestoreRoomJobs += scope.launch {
            gateway.observeMessages(uid = uid, roomId = roomId)
                .catch { err ->
                    if (!isExitingRoom) {
                        logWarn("observeMessages failed: ${err.message}")
                    }
                }
                .collect { messages ->
                    _uiState.update { it.copy(messages = messages) }
                }
        }
    }

    private fun startRtdbObservers(uid: String, roomId: String) {
        cancelRtdbRoomJobs()

        rtdbRoomJobs += scope.launch {
            gateway.observeServerTimeOffsetMs()
                .catch { err ->
                    if (!isExitingRoom) {
                        logWarn("serverTimeOffset stream error: ${err.message}")
                    }
                }
                .collect { offsetMs ->
                    _uiState.update { it.copy(serverTimeOffsetMs = offsetMs) }
                }
        }

        rtdbRoomJobs += scope.launch {
            gateway.attachSelfPresence(roomId = roomId, uid = uid)
                .catch { err ->
                    if (!isExitingRoom) {
                        logWarn("selfPresence stream error: ${err.message}")
                    }
                }
                .collect { newConnState ->
                    val prevConnState = _uiState.value.connectionState
                    val reconnected = newConnState == WatchPartyConnectionState.CONNECTED &&
                        (prevConnState == WatchPartyConnectionState.RECONNECTING ||
                            prevConnState == WatchPartyConnectionState.DISCONNECTED)
                    if (reconnected) {
                        forceResyncPending = true
                    }
                    _uiState.update { current ->
                        current.copy(
                            connectionState = newConnState,
                            notice = if (reconnected) {
                                "Bağlantı yeniden kuruldu, yayın senkronize ediliyor…"
                            } else {
                                current.notice
                            }
                        )
                    }
                }
        }

        rtdbRoomJobs += scope.launch {
            gateway.observePlaybackState(roomId = roomId)
                .catch { err ->
                    if (isExitingRoom) return@catch
                    if (err is WatchPartyRealtimePermissionRevokedException) {
                        handleRealtimePermissionRevoked(roomId)
                    } else {
                        logError("observePlaybackState failed", err)
                        _uiState.update { it.copy(error = mapThrowableToError(err)) }
                    }
                }
                .collect { playbackState ->
                    if (playbackState == null) return@collect
                    _uiState.update { current ->
                        val prevSeq = current.playbackState?.commandSequence ?: 0L
                        if (!forceResyncPending &&
                            playbackState.commandSequence > 0L &&
                            playbackState.commandSequence < prevSeq
                        ) {
                            current
                        } else {
                            current.copy(playbackState = playbackState)
                        }
                    }
                }
        }

        rtdbRoomJobs += scope.launch {
            gateway.observeLatestSyncEvent(roomId = roomId)
                .catch { err ->
                    if (!isExitingRoom) {
                        logWarn("observeLatestSyncEvent failed: ${err.message}")
                    }
                }
                .collect { event ->
                    _uiState.update { it.copy(latestSyncEvent = event) }
                }
        }

        rtdbRoomJobs += scope.launch {
            gateway.observePresence(roomId = roomId)
                .catch { err ->
                    if (!isExitingRoom) {
                        logWarn("observePresence failed: ${err.message}")
                    }
                }
                .collect { presenceMap ->
                    _uiState.update { current ->
                        val hostUid = current.room?.hostId.orEmpty()
                        val hostEntry = if (hostUid.isNotBlank()) presenceMap[hostUid] else null
                        val isHostOnline = hostEntry?.online ?: true
                        current.copy(
                            presenceByUid = presenceMap,
                            hostOnline = isHostOnline
                        )
                    }
                }
        }
    }

    /**
     * Prevents a transient RTDB `PERMISSION_DENIED` race when the host closes the room and
     * wipes RTDB `rooms/{roomId}` milliseconds before Firestore delivers `status = CLOSED`.
     */
    private fun handleRealtimePermissionRevoked(roomId: String) {
        logWarn("RTDB read permission revoked for room=$roomId; stopping RTDB observers cleanly.")
        cancelRtdbRoomJobs()
        permissionRevokedFallbackJob?.cancel()
        permissionRevokedFallbackJob = scope.launch {
            if (permissionRevokedGraceMs > 0L) {
                delay(permissionRevokedGraceMs)
            }
            if (!isExitingRoom && _uiState.value.activeRoomId == roomId) {
                clearActiveRoomState(
                    notice = "Birlikte İzle odası kapatıldı veya oda üyeliğiniz sonlandırıldı."
                )
            }
        }
    }

    private fun clearActiveRoomState(
        notice: String? = null,
        error: WatchPartyError? = null
    ) {
        cancelAllRoomJobs()
        isExitingRoom = false
        forceResyncPending = false
        _uiState.update { current ->
            WatchPartyUiState(
                currentUser = current.currentUser,
                isRealtimeConfigured = gateway.isRealtimeDatabaseConfigured(),
                notice = notice,
                error = error
            )
        }
    }

    private fun cancelRtdbRoomJobs() {
        rtdbRoomJobs.forEach { it.cancel() }
        rtdbRoomJobs.clear()
    }

    private fun cancelFirestoreRoomJobs() {
        firestoreRoomJobs.forEach { it.cancel() }
        firestoreRoomJobs.clear()
    }

    private fun cancelAllRoomJobs() {
        permissionRevokedFallbackJob?.cancel()
        permissionRevokedFallbackJob = null
        cancelRtdbRoomJobs()
        cancelFirestoreRoomJobs()
    }

    private fun mapThrowableToError(err: Throwable): WatchPartyError {
        return err as? WatchPartyError
            ?: WatchPartyError.Unknown(err.localizedMessage ?: "Beklenmeyen bir hata oluştu.")
    }

    companion object {
        private const val TAG = "WatchPartyViewModel"
    }
}

/**
 * Isolated ViewModel for Soyken Play Watch Party ("Birlikte İzle").
 *
 * Delegates session & listener lifecycle orchestration to [WatchPartySessionController]
 * while keeping `MainViewModel` and `PlayerView` completely untouched.
 */
class WatchPartyViewModel(
    application: Application,
    gateway: WatchPartyGateway
) : AndroidViewModel(application) {

    constructor(application: Application) : this(
        application = application,
        gateway = WatchPartyRepository(application)
    )

    private val controller = WatchPartySessionController(
        gateway = gateway,
        scope = viewModelScope
    )

    val uiState: StateFlow<WatchPartyUiState> = controller.uiState

    fun createRoom(
        channel: Channel,
        contentType: WatchPartyContentType = WatchPartyContentDescriptor.inferContentType(channel),
        initialPositionMs: Long = 0L,
        isPlaying: Boolean = true,
        liveOffsetMs: Long = 0L
    ) {
        val descriptor = WatchPartyContentDescriptor.fromChannel(channel, contentType)
        controller.createRoom(
            content = descriptor,
            initialPositionMs = initialPositionMs,
            isPlaying = isPlaying,
            liveOffsetMs = liveOffsetMs
        )
    }

    fun createRoom(
        content: WatchPartyContentDescriptor,
        initialPositionMs: Long = 0L,
        isPlaying: Boolean = true,
        liveOffsetMs: Long = 0L
    ) = controller.createRoom(content, initialPositionMs, isPlaying, liveOffsetMs)

    fun joinRoom(rawCodeOrLink: String) = controller.joinRoom(rawCodeOrLink)

    fun leaveRoom() = controller.leaveRoom()

    fun closeRoom() = controller.closeRoom()

    fun sendHostPlaybackCommand(
        action: WatchPartyPlaybackAction,
        playbackPositionMs: Long,
        isPlaying: Boolean,
        playbackSpeed: Float = 1.0f,
        liveOffsetMs: Long = 0L,
        content: WatchPartyContentDescriptor? = null
    ) = controller.sendHostPlaybackCommand(
        action = action,
        playbackPositionMs = playbackPositionMs,
        isPlaying = isPlaying,
        playbackSpeed = playbackSpeed,
        liveOffsetMs = liveOffsetMs,
        content = content
    )

    fun sendChatMessage(rawText: String) = controller.sendChatMessage(rawText)

    fun evaluatePlayerTelemetry(
        telemetry: WatchPartyPlayerTelemetry,
        nowClientMs: Long = System.currentTimeMillis()
    ): WatchPartySyncDecision? = controller.evaluatePlayerTelemetry(telemetry, nowClientMs)

    fun consumeSyncDecision(sequence: Long) = controller.consumeSyncDecision(sequence)

    fun requestManualResync() = controller.requestManualResync()

    fun clearError() = controller.clearError()

    fun clearNotice() = controller.clearNotice()

    override fun onCleared() {
        controller.dispose()
        super.onCleared()
    }
}
