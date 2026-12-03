package com.example

import com.example.watchparty.CreateRoomResponse
import com.example.watchparty.DanmakuPosition
import com.example.watchparty.DanmakuSpeed
import com.example.watchparty.DanmakuTextSize
import com.example.watchparty.InMemoryChatPreferencesStorage
import com.example.watchparty.JoinRoomResponse
import com.example.watchparty.PlaybackCommandResponse
import com.example.watchparty.SendMessageResponse
import com.example.watchparty.WatchPartyAuthUser
import com.example.watchparty.WatchPartyChatMessage
import com.example.watchparty.WatchPartyChatPreferences
import com.example.watchparty.WatchPartyChatPreferencesStore
import com.example.watchparty.WatchPartyChatTracker
import com.example.watchparty.WatchPartyConnectionState
import com.example.watchparty.WatchPartyContentDescriptor
import com.example.watchparty.WatchPartyContentType
import com.example.watchparty.WatchPartyDanmakuFormatter
import com.example.watchparty.WatchPartyDanmakuItem
import com.example.watchparty.WatchPartyDanmakuScheduler
import com.example.watchparty.WatchPartyGateway
import com.example.watchparty.WatchPartyParticipant
import com.example.watchparty.WatchPartyPlaybackAction
import com.example.watchparty.WatchPartyPlaybackState
import com.example.watchparty.WatchPartyPresenceEntry
import com.example.watchparty.WatchPartyRole
import com.example.watchparty.WatchPartyRoom
import com.example.watchparty.WatchPartySessionController
import com.example.watchparty.WatchPartySyncEvent
import com.google.firebase.Timestamp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Date

@OptIn(ExperimentalCoroutinesApi::class)
class WatchPartyChatAndDanmakuRegressionTest {

    @Test
    fun preferencesStore_defaultsAndPersistenceRoundTripAndOpacityClamp() {
        val storage = InMemoryChatPreferencesStorage()
        val store1 = WatchPartyChatPreferencesStore(storage)

        // Verify required defaults
        val defaults = store1.current()
        assertTrue(defaults.danmakuEnabled)
        assertEquals(DanmakuSpeed.NORMAL, defaults.speed)
        assertEquals(6_000L, defaults.speed.durationMs)
        assertEquals(DanmakuTextSize.NORMAL, defaults.textSize)
        assertEquals(DanmakuPosition.TOP, defaults.position)
        assertTrue(defaults.unreadBadgeEnabled)
        assertEquals(WatchPartyChatPreferences.DEFAULT_OPACITY, defaults.clampedOpacity, 0.001f)

        // Update all 6 preferences including out-of-range opacity
        store1.update {
            it.copy(
                danmakuEnabled = false,
                speed = DanmakuSpeed.FAST,
                textSize = DanmakuTextSize.LARGE,
                opacity = 0.05f, // should clamp to MIN_OPACITY
                position = DanmakuPosition.CENTER,
                unreadBadgeEnabled = false
            )
        }

        // Reload from same storage to confirm persistence
        val store2 = WatchPartyChatPreferencesStore(storage)
        val reloaded = store2.current()
        assertFalse(reloaded.danmakuEnabled)
        assertEquals(DanmakuSpeed.FAST, reloaded.speed)
        assertEquals(DanmakuTextSize.LARGE, reloaded.textSize)
        assertEquals(WatchPartyChatPreferences.MIN_OPACITY, reloaded.clampedOpacity, 0.001f)
        assertEquals(DanmakuPosition.CENTER, reloaded.position)
        assertFalse(reloaded.unreadBadgeEnabled)
    }

    @Test
    fun chatTracker_deduplicatesByMessageIdAndFiltersOtherRooms() {
        val tracker = WatchPartyChatTracker()
        tracker.bindRoom(roomId = "room_A", currentUid = "guest_1")

        // Initial empty snapshot establishes baseline
        tracker.onMessagesSnapshot(
            roomId = "room_A",
            hostUid = "host_1",
            rawMessages = emptyList(),
            currentUid = "guest_1",
            isChatUiOpen = false,
            isDanmakuEnabled = true,
            isInPipMode = false
        )

        val msg1 = makeMessage(id = "m1", roomId = "room_A", senderUid = "host_1", senderName = "Ali", text = "Selam!")
        val msg1Duplicate = makeMessage(id = "m1", roomId = "room_A", senderUid = "host_1", senderName = "Ali", text = "Selam!")
        val otherRoomMsg = makeMessage(id = "m_other", roomId = "room_B", senderUid = "stranger", senderName = "B", text = "Yanlış oda")

        val outcome = tracker.onMessagesSnapshot(
            roomId = "room_A",
            hostUid = "host_1",
            rawMessages = listOf(msg1, msg1Duplicate, otherRoomMsg),
            currentUid = "guest_1",
            isChatUiOpen = false,
            isDanmakuEnabled = true,
            isInPipMode = false
        )

        assertEquals(1, outcome.deduplicatedMessages.size)
        assertEquals("m1", outcome.deduplicatedMessages.first().id)
        assertEquals(1, outcome.unreadCount)
        assertEquals(1, outcome.danmakuQueue.size)
        assertTrue(outcome.danmakuQueue.first().isHost)
    }

    @Test
    fun chatTracker_initialHistoryIsNeverReplayedAsDanmakuOrUnread() {
        val tracker = WatchPartyChatTracker()
        tracker.bindRoom(roomId = "room_A", currentUid = "guest_1")

        val history = listOf(
            makeMessage(id = "h1", roomId = "room_A", senderUid = "host_1", senderName = "Ali", text = "Eski mesaj 1"),
            makeMessage(id = "h2", roomId = "room_A", senderUid = "user_2", senderName = "Ayşe", text = "Eski mesaj 2")
        )

        val initialOutcome = tracker.onMessagesSnapshot(
            roomId = "room_A",
            hostUid = "host_1",
            rawMessages = history,
            currentUid = "guest_1",
            isChatUiOpen = false,
            isDanmakuEnabled = true,
            isInPipMode = false
        )

        assertEquals(2, initialOutcome.deduplicatedMessages.size)
        assertEquals(0, initialOutcome.unreadCount)
        assertTrue(initialOutcome.danmakuQueue.isEmpty())
        assertTrue(initialOutcome.newlyEnqueuedDanmaku.isEmpty())

        // Subsequent live message SHOULD trigger unread and danmaku
        val liveMsg = makeMessage(id = "live_1", roomId = "room_A", senderUid = "user_2", senderName = "Ayşe", text = "Harika gol!")
        val nextOutcome = tracker.onMessagesSnapshot(
            roomId = "room_A",
            hostUid = "host_1",
            rawMessages = history + liveMsg,
            currentUid = "guest_1",
            isChatUiOpen = false,
            isDanmakuEnabled = true,
            isInPipMode = false
        )

        assertEquals(3, nextOutcome.deduplicatedMessages.size)
        assertEquals(1, nextOutcome.unreadCount)
        assertEquals(1, nextOutcome.danmakuQueue.size)
        assertEquals("live_1", nextOutcome.danmakuQueue.first().id)
    }

    @Test
    fun chatTracker_reconnectSnapshotReplayNeverReplaysOldMessages() {
        val tracker = WatchPartyChatTracker()
        tracker.bindRoom(roomId = "room_A", currentUid = "guest_1")

        val h1 = makeMessage(id = "h1", roomId = "room_A", senderUid = "host_1", senderName = "Ali", text = "İlk")
        val m2 = makeMessage(id = "m2", roomId = "room_A", senderUid = "user_2", senderName = "Veli", text = "İkinci")

        // Initial snapshot
        tracker.onMessagesSnapshot("room_A", "host_1", listOf(h1), "guest_1", false, true, false)
        // New message arrives and is consumed by Danmaku overlay
        val o2 = tracker.onMessagesSnapshot("room_A", "host_1", listOf(h1, m2), "guest_1", false, true, false)
        assertEquals(1, o2.danmakuQueue.size)
        tracker.consumeDanmaku(setOf("m2"))
        assertTrue(tracker.currentDanmakuQueue().isEmpty())

        // Simulate disconnect + reconnect where Firestore re-emits [h1, m2] and bindRoom is re-invoked for same room/uid
        tracker.bindRoom(roomId = "room_A", currentUid = "guest_1")
        val reconnectOutcome = tracker.onMessagesSnapshot("room_A", "host_1", listOf(h1, m2), "guest_1", false, true, false)

        assertEquals(1, reconnectOutcome.unreadCount) // unchanged, NOT incremented to 3
        assertTrue(reconnectOutcome.danmakuQueue.isEmpty())
        assertTrue(reconnectOutcome.newlyEnqueuedDanmaku.isEmpty())
    }

    @Test
    fun chatTracker_ownMessagesAndOpenPanelPreventDuplicateDanmakuAndUnread() {
        val tracker = WatchPartyChatTracker()
        tracker.bindRoom(roomId = "room_A", currentUid = "guest_1")
        tracker.onMessagesSnapshot("room_A", "host_1", emptyList(), "guest_1", false, true, false)

        // Own message while panel closed -> visible in list, but 0 unread and 0 danmaku
        val ownMsg = makeMessage(id = "own_1", roomId = "room_A", senderUid = "guest_1", senderName = "Ben", text = "Benim mesajım")
        val ownOutcome = tracker.onMessagesSnapshot("room_A", "host_1", listOf(ownMsg), "guest_1", false, true, false)
        assertEquals(1, ownOutcome.deduplicatedMessages.size)
        assertEquals(0, ownOutcome.unreadCount)
        assertTrue(ownOutcome.danmakuQueue.isEmpty())

        // Other user message while chat panel is OPEN -> 0 unread, 0 danmaku (no duplicate notification)
        val otherMsg = makeMessage(id = "other_1", roomId = "room_A", senderUid = "host_1", senderName = "Ali", text = "Panel açıkken geldi")
        val openOutcome = tracker.onMessagesSnapshot(
            roomId = "room_A",
            hostUid = "host_1",
            rawMessages = listOf(ownMsg, otherMsg),
            currentUid = "guest_1",
            isChatUiOpen = true,
            isDanmakuEnabled = true,
            isInPipMode = false
        )
        assertEquals(2, openOutcome.deduplicatedMessages.size)
        assertEquals(0, openOutcome.unreadCount)
        assertTrue(openOutcome.danmakuQueue.isEmpty())
    }

    @Test
    fun danmakuFormatter_truncatesLongMultilineMessageSafelyWhilePreservingEmojis() {
        val longText = "Çok uzun bir Watch Party mesajı\n\n" + "harika yayın 🔥 ".repeat(15)
        val truncated = WatchPartyDanmakuFormatter.truncateForOverlay(longText, maxChars = 60)

        assertTrue(truncated.length <= 60)
        assertTrue(truncated.endsWith("…"))
        assertFalse(truncated.contains("\n"))
        // Ensure no broken high surrogate before ellipsis
        val beforeEllipsis = truncated[truncated.length - 2]
        assertFalse(Character.isHighSurrogate(beforeEllipsis))
    }

    @Test
    fun chatTracker_boundsDanmakuQueueUnderBurstTrafficAndPrioritizesHost() {
        val tracker = WatchPartyChatTracker(maxQueueSize = 5)
        tracker.bindRoom(roomId = "room_A", currentUid = "guest_1")
        tracker.onMessagesSnapshot("room_A", "host_1", emptyList(), "guest_1", false, true, false)

        val burst = buildList {
            add(makeMessage(id = "host_msg", roomId = "room_A", senderUid = "host_1", senderName = "Host", senderRole = "HOST", text = "Önemli duyuru"))
            for (i in 1..12) {
                add(makeMessage(id = "m_$i", roomId = "room_A", senderUid = "u_$i", senderName = "User$i", text = "Mesaj $i"))
            }
        }

        val outcome = tracker.onMessagesSnapshot("room_A", "host_1", burst, "guest_1", false, true, false)
        assertEquals(5, outcome.danmakuQueue.size)
        assertTrue(outcome.danmakuQueue.any { it.id == "host_msg" && it.isHost })
        assertEquals(13, outcome.unreadCount)
    }

    @Test
    fun danmakuScheduler_enforcesMaxThreeNonOverlappingLanesAndAdvancesIndependentlyOfPlayback() {
        val scheduler = WatchPartyDanmakuScheduler(maxLanes = 3, maxPendingQueueSize = 10)
        val items = (1..5).map { idx ->
            WatchPartyDanmakuItem(
                id = "d_$idx",
                roomId = "room_A",
                senderUid = "u_$idx",
                senderName = "Üye $idx",
                displayText = "Kayan mesaj $idx",
                isHost = idx == 1,
                createdAtMillis = idx * 1_000L
            )
        }

        val accepted = scheduler.enqueueAll(items)
        assertEquals(5, accepted.size)

        // Step at t = 0ms -> exactly 3 lanes occupied (0, 1, 2), 2 pending in queue
        assertTrue(scheduler.step(nowMs = 0L, durationMs = 6_000L))
        val activeAtStart = scheduler.activeSnapshot()
        assertEquals(3, activeAtStart.size)
        assertEquals(setOf(0, 1, 2), activeAtStart.map { it.lane }.toSet())
        assertEquals(2, scheduler.pendingCount())

        // Mid-animation at t = 3000ms (even if video is paused!) -> progress is 0.5 and still 3 active
        assertFalse(scheduler.step(nowMs = 3_000L, durationMs = 6_000L))
        activeAtStart.forEach { slot ->
            assertEquals(0.5f, slot.progressAt(3_000L), 0.001f)
            val xStart = slot.translationXAt(0L, containerWidthPx = 1000f, estimatedPillWidthPx = 200f)
            val xMid = slot.translationXAt(3_000L, containerWidthPx = 1000f, estimatedPillWidthPx = 200f)
            val xEnd = slot.translationXAt(6_000L, containerWidthPx = 1000f, estimatedPillWidthPx = 200f)
            assertEquals(1000f, xStart, 0.1f)
            assertEquals(400f, xMid, 0.1f)
            assertEquals(-200f, xEnd, 0.1f)
        }

        // At t = 6000ms -> first 3 finish, remaining 2 dispatch into free lanes 0 and 1
        assertTrue(scheduler.step(nowMs = 6_000L, durationMs = 6_000L))
        val secondBatch = scheduler.activeSnapshot()
        assertEquals(2, secondBatch.size)
        assertEquals(setOf("d_4", "d_5"), secondBatch.map { it.item.id }.toSet())
        assertEquals(setOf(0, 1), secondBatch.map { it.lane }.toSet())
        assertEquals(0, scheduler.pendingCount())

        // At t = 12000ms -> all done, zero active work
        assertTrue(scheduler.step(nowMs = 12_000L, durationMs = 6_000L))
        assertFalse(scheduler.hasWork())
    }

    @Test
    fun sessionController_roomSwitchLeaveAndAccountChangeResetUnreadAndQueueAndKeepZeroPlaybackCommands() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val gateway = ChatTestFakeGateway()
            val prefStore = WatchPartyChatPreferencesStore(InMemoryChatPreferencesStorage())
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                chatPreferencesStore = prefStore
            )

            // Pre-existing room history is delivered as the initial Firestore snapshot upon subscribing
            val hist = makeMessage(id = "h1", roomId = "room_1", senderUid = "host_1", senderName = "Host", text = "Geçmiş")
            gateway.messagesFlow.value = listOf(hist)

            // Join room 1 as guest
            gateway.nextJoinRoomId = "room_1"
            gateway.nextJoinRoomCode = "AAA111"
            controller.joinRoom("AAA111")
            advanceUntilIdle()

            // Verify single observeMessages listener attached and initial history produces 0 unread / 0 danmaku
            assertEquals(1, gateway.observeMessagesCalls)
            assertEquals(0, controller.uiState.value.unreadMessageCount)
            assertTrue(controller.uiState.value.danmakuQueue.isEmpty())

            // New message arrives while panel closed -> unread=1, danmaku=1
            val live1 = makeMessage(id = "l1", roomId = "room_1", senderUid = "host_1", senderName = "Host", text = "Hoş geldiniz!")
            gateway.messagesFlow.value = listOf(hist, live1)
            advanceUntilIdle()
            assertEquals(1, controller.uiState.value.unreadMessageCount)
            assertEquals(1, controller.uiState.value.danmakuQueue.size)

            // Record playback state before chat interactions
            val activePlayback = WatchPartyPlaybackState(
                roomId = "room_1",
                contentId = "wp_vod_abc",
                contentType = WatchPartyContentType.VOD,
                playbackPosition = 95_000L,
                isPlaying = true,
                commandSequence = 7L,
                hostId = "host_1",
                action = WatchPartyPlaybackAction.PLAY
            )
            gateway.playbackStateFlow.value = activePlayback
            advanceUntilIdle()

            // Open chat panel -> clears unread & danmaku, does NOT affect playback or send playback commands
            controller.setChatPanelOpen(true)
            advanceUntilIdle()
            assertTrue(controller.uiState.value.isChatPanelOpen)
            assertEquals(0, controller.uiState.value.unreadMessageCount)
            assertTrue(controller.uiState.value.danmakuQueue.isEmpty())

            // Send a chat message while panel is open
            var sentOk = false
            controller.sendChatMessage("Harika film 🍿") { sentOk = it }
            advanceUntilIdle()
            assertTrue(sentOk)

            // Update local preferences
            controller.updateChatPreferences { it.copy(speed = DanmakuSpeed.FAST, position = DanmakuPosition.CENTER) }
            advanceUntilIdle()

            // Verify ZERO playback commands emitted and playbackState 100% preserved!
            assertEquals(0, gateway.playbackCommandCalls)
            assertEquals(activePlayback, controller.uiState.value.playbackState)
            assertEquals(1, gateway.observeMessagesCalls)

            // Enter PiP -> closes chat panel and clears danmaku
            controller.setChatPanelOpen(false)
            val live2 = makeMessage(id = "l2", roomId = "room_1", senderUid = "host_1", senderName = "Host", text = "İkinci mesaj")
            gateway.messagesFlow.value = listOf(hist, live1, live2)
            advanceUntilIdle()
            assertEquals(1, controller.uiState.value.unreadMessageCount)
            assertEquals(1, controller.uiState.value.danmakuQueue.size)

            controller.setInPipMode(true)
            advanceUntilIdle()
            assertFalse(controller.uiState.value.isChatPanelOpen)
            assertTrue(controller.uiState.value.danmakuQueue.isEmpty())
            assertEquals(1, controller.uiState.value.unreadMessageCount) // unread preserved for return from PiP
            controller.setInPipMode(false)

            // Leave room -> resets unread, danmaku queue, chat panel, while preserving local preferences
            controller.leaveRoom()
            advanceUntilIdle()
            assertFalse(controller.uiState.value.isInRoom)
            assertEquals(0, controller.uiState.value.unreadMessageCount)
            assertTrue(controller.uiState.value.danmakuQueue.isEmpty())
            assertFalse(controller.uiState.value.isChatPanelOpen)
            assertEquals(DanmakuSpeed.FAST, controller.uiState.value.chatPreferences.speed)

            // Join room 2, get unread message, then switch account -> clears room, unread, and queue
            gateway.nextJoinRoomId = "room_2"
            gateway.nextJoinRoomCode = "BBB222"
            gateway.messagesFlow.value = emptyList()
            controller.joinRoom("BBB222")
            advanceUntilIdle()

            val r2Msg = makeMessage(id = "r2_1", roomId = "room_2", senderUid = "host_2", senderName = "Host2", text = "Yeni oda")
            gateway.messagesFlow.value = listOf(r2Msg)
            advanceUntilIdle()
            assertEquals(1, controller.uiState.value.unreadMessageCount)
            assertEquals(1, controller.uiState.value.danmakuQueue.size)

            // Account switch
            gateway.authFlow.value = WatchPartyAuthUser(uid = "another_user", displayName = "Diğer", email = "other@example.com")
            advanceUntilIdle()
            assertFalse(controller.uiState.value.isInRoom)
            assertEquals(0, controller.uiState.value.unreadMessageCount)
            assertTrue(controller.uiState.value.danmakuQueue.isEmpty())
            assertEquals(0, gateway.playbackCommandCalls)
        } finally {
            scope.cancel()
        }
    }

    private fun makeMessage(
        id: String,
        roomId: String,
        senderUid: String,
        senderName: String,
        text: String,
        senderRole: String = if (senderUid.startsWith("host")) WatchPartyRole.HOST.wireValue else WatchPartyRole.MEMBER.wireValue,
        timeMs: Long = 1_760_000_000_000L
    ): WatchPartyChatMessage {
        return WatchPartyChatMessage(
            id = id,
            roomId = roomId,
            senderUid = senderUid,
            senderName = senderName,
            senderRole = senderRole,
            text = text,
            createdAt = Timestamp(Date(timeMs))
        )
    }

    private class ChatTestFakeGateway : WatchPartyGateway {
        val authFlow = MutableStateFlow<WatchPartyAuthUser?>(
            WatchPartyAuthUser(uid = "guest_1", displayName = "Misafir", email = "guest@example.com")
        )
        val roomFlow = MutableStateFlow<WatchPartyRoom?>(null)
        val participantsFlow = MutableStateFlow<List<WatchPartyParticipant>>(emptyList())
        val messagesFlow = MutableStateFlow<List<WatchPartyChatMessage>>(emptyList())
        val playbackStateFlow = MutableStateFlow<WatchPartyPlaybackState?>(null)
        val syncEventFlow = MutableStateFlow<WatchPartySyncEvent?>(null)
        val presenceFlow = MutableStateFlow<Map<String, WatchPartyPresenceEntry>>(emptyMap())
        val connectionFlow = MutableStateFlow(WatchPartyConnectionState.CONNECTED)

        var nextJoinRoomId: String = "room_1"
        var nextJoinRoomCode: String = "AAA111"
        var observeMessagesCalls: Int = 0
        var playbackCommandCalls: Int = 0

        override fun currentSignedInUser(): WatchPartyAuthUser? = authFlow.value

        override fun observeSignedInUser(): Flow<WatchPartyAuthUser?> = authFlow

        override fun isRealtimeDatabaseConfigured(): Boolean = true

        override suspend fun createRoom(
            content: WatchPartyContentDescriptor,
            initialPositionMs: Long,
            isPlaying: Boolean,
            liveOffsetMs: Long,
            playbackSpeed: Float
        ): Result<CreateRoomResponse> {
            return Result.success(
                CreateRoomResponse(
                    roomId = nextJoinRoomId,
                    roomCode = nextJoinRoomCode,
                    hostId = authFlow.value?.uid ?: "host_1",
                    commandSequence = 1L,
                    serverTimestamp = 1_760_000_000_000L
                )
            )
        }

        override suspend fun joinRoom(rawCodeOrLink: String): Result<JoinRoomResponse> {
            return Result.success(
                JoinRoomResponse(
                    roomId = nextJoinRoomId,
                    roomCode = nextJoinRoomCode,
                    hostId = "host_1",
                    role = WatchPartyRole.MEMBER,
                    participantCount = 2,
                    content = WatchPartyContentDescriptor(
                        contentId = "wp_vod_abc",
                        contentType = WatchPartyContentType.VOD,
                        title = "Test Filmi",
                        normalizedTitle = "test filmi"
                    )
                )
            )
        }

        override suspend fun leaveRoom(roomId: String): Result<Unit> = Result.success(Unit)

        override suspend fun closeRoom(roomId: String): Result<Unit> = Result.success(Unit)

        override suspend fun sendPlaybackCommand(
            roomId: String,
            action: WatchPartyPlaybackAction,
            playbackPositionMs: Long,
            isPlaying: Boolean,
            playbackSpeed: Float,
            liveOffsetMs: Long,
            content: WatchPartyContentDescriptor?
        ): Result<PlaybackCommandResponse> {
            playbackCommandCalls += 1
            return Result.success(
                PlaybackCommandResponse(
                    roomId = roomId,
                    commandSequence = playbackCommandCalls.toLong(),
                    serverTimestamp = 1_760_000_000_000L
                )
            )
        }

        override suspend fun sendMessage(roomId: String, rawText: String): Result<SendMessageResponse> {
            return Result.success(
                SendMessageResponse(
                    messageId = "sent_${System.nanoTime()}",
                    serverTimestamp = 1_760_000_000_000L
                )
            )
        }

        override fun observeRoom(uid: String, roomId: String): Flow<WatchPartyRoom?> = roomFlow

        override fun observeParticipants(uid: String, roomId: String): Flow<List<WatchPartyParticipant>> =
            participantsFlow

        override fun observeMessages(uid: String, roomId: String): Flow<List<WatchPartyChatMessage>> {
            observeMessagesCalls += 1
            return messagesFlow
        }

        override fun observePlaybackState(roomId: String): Flow<WatchPartyPlaybackState?> = playbackStateFlow

        override fun observeLatestSyncEvent(roomId: String): Flow<WatchPartySyncEvent?> = syncEventFlow

        override fun observePresence(roomId: String): Flow<Map<String, WatchPartyPresenceEntry>> = presenceFlow

        override fun observeServerTimeOffsetMs(): Flow<Long> = emptyFlow()

        override fun attachSelfPresence(roomId: String, uid: String): Flow<WatchPartyConnectionState> = connectionFlow

        override suspend fun detachSelfPresence(roomId: String, uid: String) = Unit
    }
}
