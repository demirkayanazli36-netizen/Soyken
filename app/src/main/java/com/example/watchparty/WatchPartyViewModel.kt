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
    val hostPremiumExpired: Boolean = false,
    val isRoomClosing: Boolean = false,
    val syncUncertain: Boolean = false,
    val isSendingMessage: Boolean = false,
    val resyncTriggerCount: Long = 0L,
    val pendingDeepLinkRoomCode: String? = null,
    val unreadMessageCount: Int = 0,
    val isChatPanelOpen: Boolean = false,
    val danmakuQueue: List<WatchPartyDanmakuItem> = emptyList(),
    val chatPreferences: WatchPartyChatPreferences = WatchPartyChatPreferences()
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
    private val logError: (String, Throwable?) -> Unit = { msg, err -> runCatching { Log.e(TAG, msg, err) } },
    monotonicClockMs: (() -> Long)? = null,
    commandRateLimiter: WatchPartyHostCommandRateLimiter = WatchPartyHostCommandRateLimiter(),
    private val chatPreferencesStore: WatchPartyChatPreferencesStore? = null
) {
    private val _uiState = MutableStateFlow(
        WatchPartyUiState(
            currentUser = gateway.currentSignedInUser(),
            isRealtimeConfigured = gateway.isRealtimeDatabaseConfigured(),
            chatPreferences = chatPreferencesStore?.current() ?: WatchPartyChatPreferences()
        )
    )
    val uiState: StateFlow<WatchPartyUiState> = _uiState.asStateFlow()

    private val chatTracker = WatchPartyChatTracker()
    private var isDialogChatVisible: Boolean = false
    private var isInPipMode: Boolean = false

    private val rtdbRoomJobs = mutableListOf<Job>()
    private val firestoreRoomJobs = mutableListOf<Job>()
    private var permissionRevokedFallbackJob: Job? = null
    private var forceResyncPending: Boolean = false
    private var lastCommandSeqBeforeExecute: Long = 0L
    private var uncertainCommand: WatchPartyPendingHostCommand? = null
    private var uncertainSeqBefore: Long = 0L

    @Volatile
    private var isExitingRoom: Boolean = false

    @Volatile
    private var firestoreRevokedDuringExit: Boolean = false

    private val hostCommandQueue = WatchPartyHostCommandQueue(
        scope = scope,
        rateLimiter = commandRateLimiter,
        canExecuteForRoom = { roomId ->
            val s = _uiState.value
            !isExitingRoom &&
                s.activeRoomId == roomId &&
                s.isHost &&
                !s.isRoomClosing &&
                !s.hostPremiumExpired
        },
        executeCommand = { cmd, awaitHttpPermit ->
            gateway.sendPlaybackCommandTracked(
                roomId = cmd.roomId,
                action = cmd.action,
                playbackPositionMs = cmd.playbackPositionMs,
                isPlaying = cmd.isPlaying,
                playbackSpeed = cmd.playbackSpeed,
                liveOffsetMs = cmd.liveOffsetMs,
                content = cmd.content,
                awaitHttpPermit = awaitHttpPermit
            )
        },
        onCommandBeforeExecute = { cmd ->
            val s = _uiState.value
            lastCommandSeqBeforeExecute = maxOf(
                s.lastAppliedCommandSequence,
                if (s.playbackState?.roomId == cmd.roomId || s.playbackState?.roomId.isNullOrBlank()) {
                    s.playbackState?.commandSequence ?: 0L
                } else {
                    0L
                }
            )
        },
        onCommandSucceeded = { cmd, response ->
            if (_uiState.value.activeRoomId != cmd.roomId) return@WatchPartyHostCommandQueue
            uncertainCommand = null
            uncertainSeqBefore = 0L
            _uiState.update { current ->
                if (current.activeRoomId != cmd.roomId) return@update current
                current.copy(
                    lastAppliedCommandSequence = maxOf(
                        current.lastAppliedCommandSequence,
                        response.commandSequence
                    ),
                    hostPremiumExpired = false,
                    syncUncertain = false,
                    error = null
                )
            }
        },
        onCommandFailed = { cmd, err, willRetryAfterCooldown ->
            handleHostCommandFailure(cmd, err, willRetryAfterCooldown)
        },
        explicitMonotonicClockMs = monotonicClockMs
    )

    init {
        scope.launch {
            gateway.observeSignedInUser().collect { authUser ->
                val previousUid = _uiState.value.currentUser?.uid
                _uiState.update { it.copy(currentUser = authUser) }
                if (previousUid != null && authUser?.uid != previousUid && _uiState.value.isInRoom) {
                    clearActiveRoomState(
                        notice = if (authUser == null) {
                            "Oturum kapatıldığı için Birlikte İzle odasından çıkıldı."
                        } else {
                            "Hesap değiştiği için Birlikte İzle odasından çıkıldı."
                        }
                    )
                }
            }
        }
    }

    fun activeRtdbListenerCount(): Int = rtdbRoomJobs.count { it.isActive }

    fun activeFirestoreListenerCount(): Int = firestoreRoomJobs.count { it.isActive }

    fun inFlightHostCommandCount(): Int = hostCommandQueue.inFlightCount()

    fun inFlightHostCommandSnapshot(): WatchPartyPendingHostCommand? = hostCommandQueue.inFlightCommandSnapshot()

    fun hasPendingHostCommand(): Boolean = hostCommandQueue.hasPending()

    fun pendingHostCommandSnapshot(): WatchPartyPendingHostCommand? = hostCommandQueue.pendingSnapshot()

    fun isHostCommandWorkerActive(): Boolean = hostCommandQueue.isWorkerActive()

    fun maxObservedConcurrentHostCommands(): Int = hostCommandQueue.maxObservedConcurrentInFlight()

    fun maxObservedConcurrentHostCommandsForRoom(roomId: String): Int =
        hostCommandQueue.maxObservedConcurrentForRoom(roomId)

    fun recentHostHttpAttemptCount(): Int = hostCommandQueue.recentHttpAttemptCount()

    fun createRoom(
        content: WatchPartyContentDescriptor,
        initialPositionMs: Long = 0L,
        isPlaying: Boolean = true,
        liveOffsetMs: Long = 0L,
        playbackSpeed: Float = 1.0f
    ) {
        if (_uiState.value.isBusy) return
        scope.launch {
            _uiState.update { it.copy(isBusy = true, error = null, notice = null) }
            try {
                val result = gateway.createRoom(
                    content = content,
                    initialPositionMs = initialPositionMs,
                    isPlaying = isPlaying,
                    liveOffsetMs = liveOffsetMs,
                    playbackSpeed = playbackSpeed
                )
                result.onSuccess { response ->
                    val uid = gateway.currentSignedInUser()?.uid
                    if (uid == null) {
                        _uiState.update { it.copy(isBusy = false, error = WatchPartyError.NotSignedIn) }
                        return@onSuccess
                    }
                    hostCommandQueue.clear()
                    hostCommandQueue.bindRoom(response.roomId)
                    chatTracker.bindRoom(roomId = response.roomId, currentUid = uid)
                    uncertainCommand = null
                    uncertainSeqBefore = 0L
                    isExitingRoom = false
                    firestoreRevokedDuringExit = false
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
                            isRoomClosing = false,
                            hostPremiumExpired = false,
                            syncUncertain = false,
                            activeRoomId = response.roomId,
                            room = initialRoom,
                            messages = emptyList(),
                            unreadMessageCount = 0,
                            isChatPanelOpen = false,
                            danmakuQueue = emptyList(),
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
                    hostCommandQueue.clear()
                    hostCommandQueue.bindRoom(response.roomId)
                    chatTracker.bindRoom(roomId = response.roomId, currentUid = uid)
                    uncertainCommand = null
                    uncertainSeqBefore = 0L
                    isExitingRoom = false
                    firestoreRevokedDuringExit = false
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
                            isRoomClosing = false,
                            syncUncertain = false,
                            activeRoomId = response.roomId,
                            room = joinedRoom,
                            messages = emptyList(),
                            unreadMessageCount = 0,
                            isChatPanelOpen = false,
                            danmakuQueue = emptyList(),
                            lastAppliedCommandSequence = 0L,
                            pendingDeepLinkRoomCode = null,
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
        hostCommandQueue.clear()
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
        hostCommandQueue.clear()
        firestoreRevokedDuringExit = false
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
                    val mapped = mapThrowableToError(err)
                    when {
                        mapped is WatchPartyError.RoomClosed || mapped is WatchPartyError.RoomNotFound -> {
                            clearActiveRoomState(notice = "Birlikte İzle odası kapatıldı.")
                        }
                        (mapped is WatchPartyError.ServerError && mapped.cleanupPending) ||
                            firestoreRevokedDuringExit ||
                            _uiState.value.room?.parsedStatus == WatchPartyRoomStatus.CLOSING -> {
                            // Server transitioned room to CLOSING (Phase 1 succeeded, Phase 2 cleanup pending).
                            // Never treat as full success: keep closing state visible, lock playback controls,
                            // and do not restart RTDB observers that would race into PERMISSION_DENIED.
                            cancelRtdbRoomJobs()
                            _uiState.update { current ->
                                current.copy(
                                    isBusy = false,
                                    isRoomClosing = true,
                                    error = mapped,
                                    notice = "Oda sunucuda kapatılıyor. Oynatma komutları devre dışı bırakıldı; tekrar deneyebilir veya odadan çıkabilirsiniz."
                                )
                            }
                        }
                        else -> {
                            // Room is still ACTIVE on server: restore BOTH Firestore and RTDB observers.
                            if (!uid.isNullOrBlank() && _uiState.value.activeRoomId == roomId) {
                                startFirestoreObservers(uid = uid, roomId = roomId)
                                startRtdbObservers(uid = uid, roomId = roomId)
                            }
                            _uiState.update {
                                it.copy(
                                    isBusy = false,
                                    isRoomClosing = false,
                                    error = mapped
                                )
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                isExitingRoom = false
                throw e
            }
        }
    }

    fun exitClosingRoomLocally() {
        if (!_uiState.value.isRoomClosing) return
        clearActiveRoomState(notice = "Kapanmakta olan odadan yerel olarak çıkıldı.")
    }

    fun sendHostPlaybackCommand(
        action: WatchPartyPlaybackAction,
        playbackPositionMs: Long,
        isPlaying: Boolean,
        playbackSpeed: Float = 1.0f,
        liveOffsetMs: Long = 0L,
        content: WatchPartyContentDescriptor? = null,
        sourceContentId: String = ""
    ) {
        val state = _uiState.value
        val roomId = state.activeRoomId ?: return
        if (!state.isHost) {
            _uiState.update { it.copy(error = WatchPartyError.UnauthorizedHostAction) }
            return
        }
        if (state.isRoomClosing || state.hostPremiumExpired || isExitingRoom) return

        val resolvedSourceContentId = sourceContentId.ifBlank {
            content?.contentId?.ifBlank { null }
                ?: state.playbackState?.contentId?.ifBlank { null }
                ?: state.room?.contentId.orEmpty()
        }

        hostCommandQueue.enqueue(
            WatchPartyPendingHostCommand(
                roomId = roomId,
                action = action,
                playbackPositionMs = playbackPositionMs.coerceAtLeast(0L),
                isPlaying = isPlaying,
                playbackSpeed = WatchPartySyncEngine.clampPlaybackSpeed(playbackSpeed),
                liveOffsetMs = liveOffsetMs.coerceAtLeast(0L),
                content = content,
                sourceContentId = resolvedSourceContentId
            )
        )
    }

    private fun handleHostCommandFailure(
        cmd: WatchPartyPendingHostCommand,
        err: Throwable,
        willRetryAfterCooldown: Boolean
    ) {
        val state = _uiState.value
        if (state.activeRoomId != cmd.roomId) return
        val mapped = mapThrowableToError(err)

        val isAmbiguousNetworkOr5xx = mapped is WatchPartyError.NetworkUnavailable ||
            (mapped is WatchPartyError.ServerError && mapped.httpCode in 500..599)

        if (isAmbiguousNetworkOr5xx) {
            val rtdbState = state.playbackState
            if (isPlaybackStateReconciledWith(cmd, rtdbState, lastCommandSeqBeforeExecute)) {
                uncertainCommand = null
                uncertainSeqBefore = 0L
                val confirmedSeq = rtdbState?.commandSequence ?: state.lastAppliedCommandSequence
                _uiState.update { current ->
                    if (current.activeRoomId != cmd.roomId) return@update current
                    current.copy(
                        lastAppliedCommandSequence = maxOf(current.lastAppliedCommandSequence, confirmedSeq),
                        syncUncertain = false,
                        error = null,
                        notice = "Sunucu yanıtı gecikti ancak oda durumu gerçek zamanlı akışla doğrulandı."
                    )
                }
                return
            }

            uncertainCommand = cmd
            uncertainSeqBefore = lastCommandSeqBeforeExecute
            _uiState.update { current ->
                if (current.activeRoomId != cmd.roomId) return@update current
                current.copy(
                    syncUncertain = true,
                    error = WatchPartyError.SyncUncertain(
                        detail = "Ağ zaman aşımı veya sunucu hatası nedeniyle son oynatma komutunun uygulanıp uygulanmadığı doğrulanamadı. Lütfen 'Yeniden Senkronize Et' ile oda durumunu kontrol edin."
                    ),
                    notice = "Senkronizasyon durumu belirsiz. Eski komut otomatik tekrarlanmadı; 'Yeniden Senkronize Et' ile kontrol edebilirsiniz."
                )
            }
            return
        }

        if (mapped is WatchPartyError.PremiumRequired) {
            hostCommandQueue.clear()
        }

        _uiState.update { current ->
            if (current.activeRoomId != cmd.roomId) return@update current
            current.copy(
                hostPremiumExpired = current.hostPremiumExpired || mapped is WatchPartyError.PremiumRequired,
                error = mapped,
                notice = if (willRetryAfterCooldown && mapped is WatchPartyError.RateLimited) {
                    val waitSec = (mapped.retryAfterMs / 1_000L).coerceAtLeast(1L)
                    "Hız sınırına ulaşıldı. Son oynatma komutu $waitSec sn sonra tek seferlik olarak gönderilecek."
                } else {
                    current.notice
                }
            )
        }
    }

    private fun isPlaybackStateReconciledWith(
        cmd: WatchPartyPendingHostCommand,
        rtdbState: WatchPartyPlaybackState?,
        seqBefore: Long
    ): Boolean {
        if (rtdbState == null) return false
        if (rtdbState.roomId.isNotBlank() && rtdbState.roomId != cmd.roomId) return false
        if (rtdbState.commandSequence <= seqBefore) return false

        val expectedPlaying = when (cmd.action) {
            WatchPartyPlaybackAction.PAUSE -> false
            WatchPartyPlaybackAction.PLAY, WatchPartyPlaybackAction.RESUME -> true
            else -> cmd.isPlaying
        }
        if (rtdbState.isPlaying != expectedPlaying) return false

        val targetContentId = cmd.content?.contentId?.ifBlank { null }
        if (targetContentId != null && rtdbState.contentId != targetContentId) return false

        if (rtdbState.contentType == WatchPartyContentType.VOD) {
            val posDiff = kotlin.math.abs(rtdbState.playbackPosition - cmd.playbackPositionMs)
            if (posDiff > AMBIGUOUS_RECONCILE_POSITION_TOLERANCE_MS) return false
        }
        return true
    }

    fun sendChatMessage(
        rawText: String,
        onResult: ((Boolean) -> Unit)? = null
    ) {
        val state = _uiState.value
        val roomId = state.activeRoomId ?: run {
            onResult?.invoke(false)
            return
        }
        if (state.isSendingMessage || state.isRoomClosing) {
            onResult?.invoke(false)
            return
        }
        scope.launch {
            _uiState.update { it.copy(isSendingMessage = true) }
            try {
                val result = gateway.sendMessage(roomId = roomId, rawText = rawText)
                result.onSuccess {
                    _uiState.update { it.copy(isSendingMessage = false, error = null) }
                    onResult?.invoke(true)
                }.onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isSendingMessage = false,
                            error = mapThrowableToError(err)
                        )
                    }
                    onResult?.invoke(false)
                }
            } catch (e: CancellationException) {
                _uiState.update { it.copy(isSendingMessage = false) }
                onResult?.invoke(false)
                throw e
            }
        }
    }

    /**
     * Reflects verified Premium entitlement renewal/refresh in UI state.
     * Does NOT bypass server-side enforcement: if the backend still responds with
     * `PREMIUM_REQUIRED`, `sendHostPlaybackCommand` re-locks `hostPremiumExpired = true`.
     */
    fun syncVerifiedPremiumStatus(isPremiumActive: Boolean) {
        if (!isPremiumActive) {
            val currentState = _uiState.value
            if (currentState.isInRoom && currentState.isHost) {
                hostCommandQueue.clear()
                _uiState.update { current ->
                    if (!current.isInRoom || !current.isHost) {
                        current
                    } else {
                        current.copy(
                            hostPremiumExpired = true,
                            error = WatchPartyError.PremiumRequired
                        )
                    }
                }
            }
            return
        }
        _uiState.update { current ->
            if (!current.hostPremiumExpired && current.error !is WatchPartyError.PremiumRequired) {
                current
            } else {
                current.copy(
                    hostPremiumExpired = false,
                    error = if (current.error is WatchPartyError.PremiumRequired) null else current.error
                )
            }
        }
    }

    fun handleDeepLinkUri(rawUri: String?): Boolean {
        val code = WatchPartyCodeValidator.extractDeepLinkRoomCode(rawUri) ?: return false
        _uiState.update { current ->
            current.copy(
                pendingDeepLinkRoomCode = code,
                notice = if (!current.isInRoom) {
                    "Davet kodu hazır: $code. Katılmak için 'Odaya Katıl' butonuna dokunun."
                } else {
                    current.notice
                }
            )
        }
        return true
    }

    fun consumePendingDeepLinkCode() {
        _uiState.update { it.copy(pendingDeepLinkRoomCode = null) }
    }

    fun reportContentUnavailable(contentTitle: String) {
        _uiState.update {
            it.copy(error = WatchPartyError.ContentUnavailable(contentTitle))
        }
    }

    fun reportAmbiguousContent(contentTitle: String) {
        _uiState.update {
            it.copy(error = WatchPartyError.ContentAmbiguous(contentTitle))
        }
    }

    fun reportGuestControlBlocked() {
        _uiState.update {
            it.copy(notice = "Oynatma kontrolü oda sahibindedir.")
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
        uncertainCommand = null
        uncertainSeqBefore = 0L
        _uiState.update { current ->
            current.copy(
                syncUncertain = false,
                error = if (current.error is WatchPartyError.SyncUncertain) null else current.error,
                resyncTriggerCount = current.resyncTriggerCount + 1L,
                notice = "Yayın oda ile yeniden senkronize ediliyor…"
            )
        }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    fun clearNotice() {
        _uiState.update { it.copy(notice = null) }
    }

    fun setChatPanelOpen(isOpen: Boolean) {
        val state = _uiState.value
        val nextOpen = isOpen && state.isInRoom && !isInPipMode
        if (nextOpen) {
            chatTracker.markAllReadAndClearDanmaku()
        }
        _uiState.update { current ->
            current.copy(
                isChatPanelOpen = nextOpen,
                unreadMessageCount = if (nextOpen) 0 else current.unreadMessageCount,
                danmakuQueue = if (nextOpen) emptyList() else current.danmakuQueue
            )
        }
    }

    fun setDialogChatVisible(isVisible: Boolean) {
        val effectiveVisible = isVisible && _uiState.value.isInRoom
        isDialogChatVisible = effectiveVisible
        if (effectiveVisible) {
            chatTracker.markAllReadAndClearDanmaku()
            _uiState.update { current ->
                current.copy(
                    unreadMessageCount = 0,
                    danmakuQueue = emptyList()
                )
            }
        }
    }

    fun setInPipMode(inPip: Boolean) {
        isInPipMode = inPip
        if (inPip) {
            chatTracker.clearDanmakuQueue()
            _uiState.update { current ->
                current.copy(
                    isChatPanelOpen = false,
                    danmakuQueue = emptyList()
                )
            }
        }
    }

    fun consumeDanmakuItems(itemIds: Set<String>) {
        if (itemIds.isEmpty()) return
        val remaining = chatTracker.consumeDanmaku(itemIds)
        _uiState.update { current ->
            current.copy(danmakuQueue = remaining)
        }
    }

    fun updateChatPreferences(transform: (WatchPartyChatPreferences) -> WatchPartyChatPreferences) {
        val updated = if (chatPreferencesStore != null) {
            chatPreferencesStore.update(transform)
        } else {
            val raw = transform(_uiState.value.chatPreferences)
            raw.copy(
                opacity = raw.opacity.coerceIn(
                    WatchPartyChatPreferences.MIN_OPACITY,
                    WatchPartyChatPreferences.MAX_OPACITY
                )
            )
        }
        if (!updated.danmakuEnabled) {
            chatTracker.clearDanmakuQueue()
        }
        _uiState.update { current ->
            current.copy(
                chatPreferences = updated,
                danmakuQueue = if (!updated.danmakuEnabled) emptyList() else current.danmakuQueue
            )
        }
    }

    fun dispose() {
        hostCommandQueue.clear()
        chatTracker.reset()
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
                    if (err is WatchPartyFirestorePermissionRevokedException) {
                        if (isExitingRoom) {
                            firestoreRevokedDuringExit = true
                            return@catch
                        }
                        clearActiveRoomState(notice = "Oda sahibi Birlikte İzle odasını kapattı.")
                    } else if (!isExitingRoom) {
                        logError("observeRoom failed", err)
                        _uiState.update { it.copy(error = mapThrowableToError(err)) }
                    }
                }
                .collect { room ->
                    if (room == null) return@collect
                    if (!room.isActiveRoom) {
                        if (isExitingRoom) {
                            firestoreRevokedDuringExit = true
                            _uiState.update { it.copy(room = room) }
                            return@collect
                        }
                        clearActiveRoomState(notice = "Oda sahibi Birlikte İzle odasını kapattı.")
                        return@collect
                    }
                    _uiState.update { it.copy(room = room) }
                }
        }

        firestoreRoomJobs += scope.launch {
            gateway.observeParticipants(uid = uid, roomId = roomId)
                .catch { err ->
                    if (err is WatchPartyFirestorePermissionRevokedException) {
                        if (isExitingRoom) firestoreRevokedDuringExit = true
                        return@catch
                    }
                    if (!isExitingRoom) {
                        logWarn("observeParticipants failed: ${err::class.java.simpleName}")
                    }
                }
                .collect { participants ->
                    _uiState.update { it.copy(participants = participants) }
                }
        }

        firestoreRoomJobs += scope.launch {
            gateway.observeMessages(uid = uid, roomId = roomId)
                .catch { err ->
                    if (err is WatchPartyFirestorePermissionRevokedException) {
                        if (isExitingRoom) firestoreRevokedDuringExit = true
                        return@catch
                    }
                    if (!isExitingRoom) {
                        logWarn("observeMessages failed: ${err::class.java.simpleName}")
                    }
                }
                .collect { messages ->
                    val currentState = _uiState.value
                    if (currentState.activeRoomId != roomId) return@collect
                    val outcome = chatTracker.onMessagesSnapshot(
                        roomId = roomId,
                        hostUid = currentState.room?.hostId?.takeIf { it.isNotBlank() }
                            ?: currentState.playbackState?.hostId,
                        rawMessages = messages,
                        currentUid = currentState.currentUser?.uid,
                        isChatUiOpen = currentState.isChatPanelOpen || isDialogChatVisible,
                        isDanmakuEnabled = currentState.chatPreferences.danmakuEnabled,
                        isInPipMode = isInPipMode
                    )
                    _uiState.update { current ->
                        if (current.activeRoomId != roomId) return@update current
                        current.copy(
                            messages = outcome.deduplicatedMessages,
                            unreadMessageCount = outcome.unreadCount,
                            danmakuQueue = outcome.danmakuQueue
                        )
                    }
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
                            resyncTriggerCount = if (reconnected) {
                                current.resyncTriggerCount + 1L
                            } else {
                                current.resyncTriggerCount
                            },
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
                    if (playbackState.roomId.isNotBlank() && playbackState.roomId != roomId) {
                        return@collect
                    }
                    _uiState.update { current ->
                        if (current.activeRoomId != roomId) return@update current
                        val prevSeq = current.playbackState?.commandSequence ?: 0L
                        if (!forceResyncPending &&
                            playbackState.commandSequence > 0L &&
                            playbackState.commandSequence < prevSeq
                        ) {
                            current
                        } else {
                            val pendingUncertain = uncertainCommand
                            val reconciled = current.syncUncertain &&
                                pendingUncertain != null &&
                                isPlaybackStateReconciledWith(pendingUncertain, playbackState, uncertainSeqBefore)
                            if (reconciled) {
                                uncertainCommand = null
                                uncertainSeqBefore = 0L
                            }
                            current.copy(
                                playbackState = playbackState,
                                lastAppliedCommandSequence = if (reconciled) {
                                    maxOf(current.lastAppliedCommandSequence, playbackState.commandSequence)
                                } else {
                                    current.lastAppliedCommandSequence
                                },
                                syncUncertain = if (reconciled) false else current.syncUncertain,
                                error = if (reconciled && current.error is WatchPartyError.SyncUncertain) null else current.error,
                                notice = if (reconciled) {
                                    "Oda durumu gerçek zamanlı akışla doğrulandı."
                                } else {
                                    current.notice
                                }
                            )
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
        hostCommandQueue.clear()
        chatTracker.reset()
        isDialogChatVisible = false
        uncertainCommand = null
        uncertainSeqBefore = 0L
        cancelAllRoomJobs()
        isExitingRoom = false
        firestoreRevokedDuringExit = false
        forceResyncPending = false
        _uiState.update { current ->
            WatchPartyUiState(
                currentUser = current.currentUser,
                isRealtimeConfigured = gateway.isRealtimeDatabaseConfigured(),
                notice = notice,
                error = error,
                pendingDeepLinkRoomCode = current.pendingDeepLinkRoomCode,
                chatPreferences = current.chatPreferences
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
        private const val AMBIGUOUS_RECONCILE_POSITION_TOLERANCE_MS = 2_500L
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
    gateway: WatchPartyGateway,
    chatPreferencesStore: WatchPartyChatPreferencesStore = WatchPartyChatPreferencesStore(application)
) : AndroidViewModel(application) {

    constructor(application: Application) : this(
        application = application,
        gateway = WatchPartyRepository(application),
        chatPreferencesStore = WatchPartyChatPreferencesStore(application)
    )

    private val controller = WatchPartySessionController(
        gateway = gateway,
        scope = viewModelScope,
        chatPreferencesStore = chatPreferencesStore
    )

    val uiState: StateFlow<WatchPartyUiState> = controller.uiState

    fun createRoom(
        channel: Channel,
        contentType: WatchPartyContentType = WatchPartyContentDescriptor.inferContentType(channel),
        initialPositionMs: Long = 0L,
        isPlaying: Boolean = true,
        liveOffsetMs: Long = 0L,
        playbackSpeed: Float = 1.0f
    ) {
        val descriptor = WatchPartyContentDescriptor.fromChannel(channel, contentType)
        controller.createRoom(
            content = descriptor,
            initialPositionMs = initialPositionMs,
            isPlaying = isPlaying,
            liveOffsetMs = liveOffsetMs,
            playbackSpeed = playbackSpeed
        )
    }

    fun createRoom(
        content: WatchPartyContentDescriptor,
        initialPositionMs: Long = 0L,
        isPlaying: Boolean = true,
        liveOffsetMs: Long = 0L,
        playbackSpeed: Float = 1.0f
    ) = controller.createRoom(content, initialPositionMs, isPlaying, liveOffsetMs, playbackSpeed)

    fun joinRoom(rawCodeOrLink: String) = controller.joinRoom(rawCodeOrLink)

    fun leaveRoom() = controller.leaveRoom()

    fun closeRoom() = controller.closeRoom()

    fun exitClosingRoomLocally() = controller.exitClosingRoomLocally()

    fun sendHostPlaybackCommand(
        action: WatchPartyPlaybackAction,
        playbackPositionMs: Long,
        isPlaying: Boolean,
        playbackSpeed: Float = 1.0f,
        liveOffsetMs: Long = 0L,
        content: WatchPartyContentDescriptor? = null,
        sourceContentId: String = ""
    ) = controller.sendHostPlaybackCommand(
        action = action,
        playbackPositionMs = playbackPositionMs,
        isPlaying = isPlaying,
        playbackSpeed = playbackSpeed,
        liveOffsetMs = liveOffsetMs,
        content = content,
        sourceContentId = sourceContentId
    )

    fun sendChatMessage(
        rawText: String,
        onResult: ((Boolean) -> Unit)? = null
    ) = controller.sendChatMessage(rawText, onResult)

    fun syncVerifiedPremiumStatus(isPremiumActive: Boolean) =
        controller.syncVerifiedPremiumStatus(isPremiumActive)

    fun handleDeepLinkUri(rawUri: String?): Boolean = controller.handleDeepLinkUri(rawUri)

    fun consumePendingDeepLinkCode() = controller.consumePendingDeepLinkCode()

    fun reportContentUnavailable(contentTitle: String) =
        controller.reportContentUnavailable(contentTitle)

    fun reportAmbiguousContent(contentTitle: String) =
        controller.reportAmbiguousContent(contentTitle)

    fun reportGuestControlBlocked() = controller.reportGuestControlBlocked()

    fun evaluatePlayerTelemetry(
        telemetry: WatchPartyPlayerTelemetry,
        nowClientMs: Long = System.currentTimeMillis()
    ): WatchPartySyncDecision? = controller.evaluatePlayerTelemetry(telemetry, nowClientMs)

    fun consumeSyncDecision(sequence: Long) = controller.consumeSyncDecision(sequence)

    fun requestManualResync() = controller.requestManualResync()

    fun clearError() = controller.clearError()

    fun clearNotice() = controller.clearNotice()

    fun setChatPanelOpen(isOpen: Boolean) = controller.setChatPanelOpen(isOpen)

    fun setDialogChatVisible(isVisible: Boolean) = controller.setDialogChatVisible(isVisible)

    fun setInPipMode(inPip: Boolean) = controller.setInPipMode(inPip)

    fun consumeDanmakuItems(itemIds: Set<String>) = controller.consumeDanmakuItems(itemIds)

    fun updateChatPreferences(transform: (WatchPartyChatPreferences) -> WatchPartyChatPreferences) =
        controller.updateChatPreferences(transform)

    override fun onCleared() {
        controller.dispose()
        super.onCleared()
    }
}
