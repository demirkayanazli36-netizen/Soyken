package com.example

import com.example.data.model.Channel
import com.example.watchparty.CreateRoomResponse
import com.example.watchparty.JoinRoomResponse
import com.example.watchparty.PlaybackCommandResponse
import com.example.watchparty.SendMessageResponse
import com.example.watchparty.WatchPartyApiClient
import com.example.watchparty.WatchPartyAuthUser
import com.example.watchparty.WatchPartyChatMessage
import com.example.watchparty.WatchPartyCodeValidator
import com.example.watchparty.WatchPartyCommandCoalescer
import com.example.watchparty.WatchPartyConfig
import com.example.watchparty.WatchPartyConnectionState
import com.example.watchparty.WatchPartyContentDescriptor
import com.example.watchparty.WatchPartyContentMatchResult
import com.example.watchparty.WatchPartyContentType
import com.example.watchparty.WatchPartyError
import com.example.watchparty.WatchPartyFirestoreErrorDecision
import com.example.watchparty.WatchPartyFirestorePermissionRevokedException
import com.example.watchparty.WatchPartyGateway
import com.example.watchparty.WatchPartyHttpResponse
import com.example.watchparty.WatchPartyLocalContentMatcher
import com.example.watchparty.WatchPartyParticipant
import com.example.watchparty.WatchPartyPendingHostCommand
import com.example.watchparty.WatchPartyPlaybackAction
import com.example.watchparty.WatchPartyPlaybackState
import com.example.watchparty.WatchPartyPlayerCoordinator
import com.example.watchparty.WatchPartyPlayerTarget
import com.example.watchparty.WatchPartyPlayerTelemetry
import com.example.watchparty.WatchPartyPresenceEntry
import com.example.watchparty.WatchPartyRole
import com.example.watchparty.WatchPartyRoom
import com.example.watchparty.WatchPartyRoomStatus
import com.example.watchparty.WatchPartySessionController
import com.example.watchparty.WatchPartySyncEvent
import com.example.watchparty.WatchPartyUiState
import com.example.watchparty.classifyWatchPartyFirestoreErrorCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException

@OptIn(ExperimentalCoroutinesApi::class)
class WatchPartyFinalIntegrationTest {

    // -------------------------------------------------------------------------
    // Finding #1: Host Telemetry, Command Coalescing, Guest Sync & ExoPlayer Bridge
    // -------------------------------------------------------------------------

    @Test
    fun hostTelemetryCapture_readsRealPlayerPositionPlayingStateLiveOffsetAndSpeed() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val movie = Channel(
                id = 10L,
                playlistId = 1L,
                name = "Interstellar",
                streamUrl = "https://private.example.com/movie/u/p/interstellar.mp4",
                category = "Filmler"
            )
            val descriptor = WatchPartyContentDescriptor.fromChannel(movie)
            val fakeTarget = FakePlayerTarget(
                positionMs = 42_500L,
                durationMs = 600_000L,
                isPlaying = false,
                isLive = false,
                playbackSpeed = 1.25f,
                activeContentId = descriptor.contentId
            )
            val sentCommands = mutableListOf<WatchPartyPendingHostCommand>()
            val hostState = MutableStateFlow(
                makeActiveHostState(roomId = "room_1", content = descriptor)
            )
            val coordinator = WatchPartyPlayerCoordinator(
                scope = scope,
                stateProvider = { hostState.value },
                localChannelsProvider = { listOf(movie) },
                onSendHostCommand = { sentCommands += it },
                onEvaluateTelemetry = { _, _ -> null },
                onConsumeDecision = {},
                onOpenLocalChannel = { _, _, _ -> },
                onReportContentUnavailable = {},
                onReportAmbiguousContent = {},
                onReportGuestControlBlocked = {},
                coalesceWindowMs = 100L
            )
            coordinator.attachPlayerTarget(fakeTarget)

            // 1. Real telemetry captured for createRoom
            val initial = coordinator.captureHostInitialTelemetry(movie)
            assertEquals(42_500L, initial.positionMs)
            assertFalse(initial.isPlaying)
            assertEquals(1.25f, initial.playbackSpeed, 0.001f)
            assertEquals(descriptor.contentId, initial.activeContentId)

            // 2. Unified dialog play action updates local player AND sends real telemetry (NOT 0L)
            coordinator.onHostDialogPlaybackAction(WatchPartyPlaybackAction.PLAY, shouldPlay = true)
            advanceTimeBy(150L)
            assertTrue(fakeTarget.isPlaying)
            assertEquals(1, sentCommands.size)
            assertEquals(WatchPartyPlaybackAction.PLAY, sentCommands.first().action)
            assertEquals(42_500L, sentCommands.first().playbackPositionMs)
            assertTrue(sentCommands.first().isPlaying)
            assertEquals(1.25f, sentCommands.first().playbackSpeed, 0.001f)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun hostCommandCoalescer_collapsesRapidSeeksAndFlushesLastCommandAndImmediateContentChange() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val dispatched = mutableListOf<WatchPartyPendingHostCommand>()
            val coalescer = WatchPartyCommandCoalescer(
                scope = scope,
                windowMs = 250L,
                onDispatch = { dispatched += it }
            )

            // Rapid scrubbing burst: 10s -> 20s -> 35s -> 48s
            coalescer.submit(
                WatchPartyPendingHostCommand("room_1", WatchPartyPlaybackAction.SEEK, 10_000L, true, 1.0f, 0L)
            )
            advanceTimeBy(80L)
            coalescer.submit(
                WatchPartyPendingHostCommand("room_1", WatchPartyPlaybackAction.SEEK, 20_000L, true, 1.0f, 0L)
            )
            advanceTimeBy(80L)
            coalescer.submit(
                WatchPartyPendingHostCommand("room_1", WatchPartyPlaybackAction.SEEK, 35_000L, true, 1.0f, 0L)
            )
            advanceTimeBy(80L)
            coalescer.submit(
                WatchPartyPendingHostCommand("room_1", WatchPartyPlaybackAction.SEEK, 48_000L, true, 1.0f, 0L)
            )
            assertEquals(0, dispatched.size)

            advanceTimeBy(260L)
            assertEquals(1, dispatched.size)
            assertEquals(48_000L, dispatched.single().playbackPositionMs)

            // CONTENT_CHANGE must flush immediately (0ms delay) and drop stale pending seek
            coalescer.submit(
                WatchPartyPendingHostCommand("room_1", WatchPartyPlaybackAction.SEEK, 55_000L, true, 1.0f, 0L)
            )
            val newDesc = WatchPartyContentDescriptor("wp_vod_2", WatchPartyContentType.VOD, "Dune", "dune")
            coalescer.submit(
                WatchPartyPendingHostCommand(
                    "room_1",
                    WatchPartyPlaybackAction.CONTENT_CHANGE,
                    0L,
                    true,
                    1.0f,
                    0L,
                    content = newDesc
                )
            )
            assertEquals(2, dispatched.size)
            assertEquals(WatchPartyPlaybackAction.CONTENT_CHANGE, dispatched.last().action)
            assertFalse(coalescer.hasPending())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun guestSyncCoordinator_appliesAllDecisionsSuppressesFeedbackLoopAndResetsTemporarySpeed() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val backend = TestBackend()
            val hostGateway = TestGateway(WatchPartyAuthUser("host_1", "Host", "h@x.dev"), backend)
            val guestGateway = TestGateway(WatchPartyAuthUser("guest_1", "Guest", "g@x.dev"), backend)
            val hostController = WatchPartySessionController(hostGateway, scope, logWarn = {}, logError = { _, _ -> })
            val guestController = WatchPartySessionController(guestGateway, scope, logWarn = {}, logError = { _, _ -> })

            val movieA = Channel(1L, 1L, "Matrix", "https://guest.local/movie/1.mp4", "Filmler")
            val movieB = Channel(2L, 1L, "Inception", "https://guest.local/movie/2.mp4", "Filmler")
            val descA = WatchPartyContentDescriptor.fromChannel(movieA)
            val descB = WatchPartyContentDescriptor.fromChannel(movieB)

            var fakeNowMs = 1_000_000L
            backend.serverClockMs = 1_000_000L

            hostController.createRoom(descA, initialPositionMs = 50_000L, isPlaying = true)
            advanceUntilIdle()
            guestController.joinRoom(hostController.uiState.value.roomCode)
            advanceUntilIdle()

            val guestTarget = FakePlayerTarget(
                positionMs = 0L,
                durationMs = 600_000L,
                isPlaying = false,
                isLive = false,
                activeContentId = descA.contentId
            )
            val openedChannels = mutableListOf<Channel>()
            val guestCoordinator = WatchPartyPlayerCoordinator(
                scope = scope,
                stateProvider = { guestController.uiState.value },
                localChannelsProvider = { listOf(movieA, movieB) },
                onSendHostCommand = {},
                onEvaluateTelemetry = { telemetry, now -> guestController.evaluatePlayerTelemetry(telemetry, now) },
                onConsumeDecision = { seq -> guestController.consumeSyncDecision(seq) },
                onOpenLocalChannel = { ch, _, _ ->
                    openedChannels += ch
                    guestTarget.activeContentId = WatchPartyContentDescriptor.fromChannel(ch).contentId
                },
                onReportContentUnavailable = { guestController.reportContentUnavailable(it) },
                onReportAmbiguousContent = { guestController.reportAmbiguousContent(it) },
                onReportGuestControlBlocked = { guestController.reportGuestControlBlocked() },
                clockMs = { fakeNowMs }
            )
            guestCoordinator.attachPlayerTarget(guestTarget)

            // 1. Initial join triggers HardSeek(50_000ms) and activates suppression window
            guestCoordinator.onPlaybackStateUpdated()
            assertEquals(50_000L, guestTarget.positionMs)
            assertTrue(guestTarget.isPlaying)
            assertTrue(guestCoordinator.isSuppressingLocalEvents())

            // Advance past suppression window
            fakeNowMs += 1_000L
            assertFalse(guestCoordinator.isSuppressingLocalEvents())

            // 2. Host sends PLAY checkpoint (seq=2) -> Guest is 900ms behind -> AdjustSpeed(1.05x)
            backend.serverClockMs = fakeNowMs
            guestTarget.positionMs = 59_100L
            hostController.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 60_000L, true, 1.0f)
            advanceUntilIdle()
            guestCoordinator.onPlaybackStateUpdated()
            assertEquals(1.05f, guestTarget.playbackSpeed, 0.001f)
            assertTrue(guestCoordinator.isTemporarySpeedActive())

            // 3. Guest catches up within deadband -> periodic tick resets speed back to 1.0f!
            fakeNowMs += 2_000L // projected = 62_000ms
            guestTarget.positionMs = 61_950L
            guestCoordinator.onPeriodicGuestTelemetryTick()
            assertEquals(1.0f, guestTarget.playbackSpeed, 0.001f)
            assertFalse(guestCoordinator.isTemporarySpeedActive())

            // 4. Host pauses within deadband -> ApplyState(shouldPlay = false)
            fakeNowMs += 1_000L
            backend.serverClockMs = fakeNowMs
            guestTarget.positionMs = 62_900L
            hostController.sendHostPlaybackCommand(WatchPartyPlaybackAction.PAUSE, 63_000L, false, 1.0f)
            advanceUntilIdle()
            guestCoordinator.onPlaybackStateUpdated()
            assertFalse(guestTarget.isPlaying)

            // 5. Host switches to movieB -> ContentChanged opens guest's local movieB
            fakeNowMs += 1_000L
            backend.serverClockMs = fakeNowMs
            hostController.sendHostPlaybackCommand(
                WatchPartyPlaybackAction.CONTENT_CHANGE,
                playbackPositionMs = 12_000L,
                isPlaying = true,
                content = descB
            )
            advanceUntilIdle()
            guestCoordinator.onPlaybackStateUpdated()
            assertEquals(1, openedChannels.size)
            assertEquals(movieB.id, openedChannels.single().id)
            assertTrue(guestCoordinator.hasDeferredDecision())

            // When newly opened channel reaches READY -> deferred seek applies 12_000ms
            guestCoordinator.onMediaReady()
            assertEquals(12_000L, guestTarget.positionMs)
            assertFalse(guestCoordinator.hasDeferredDecision())

            // 6. Temporary speed active when leaving room MUST reset to 1.0f immediately
            guestTarget.playbackSpeed = 1.05f
            backend.serverClockMs = fakeNowMs
            guestTarget.positionMs = 11_100L
            hostController.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 12_000L, true, 1.0f)
            advanceUntilIdle()
            guestCoordinator.onPlaybackStateUpdated()
            assertTrue(guestCoordinator.isTemporarySpeedActive())

            guestCoordinator.onActiveRoomChanged(null)
            assertEquals(1.0f, guestTarget.playbackSpeed, 0.001f)
            assertFalse(guestCoordinator.isTemporarySpeedActive())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun liveTvSync_honestNonDvrNeverCallsSeekToWhileDvrSeeksWithinWindow() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val backend = TestBackend()
            val hostGateway = TestGateway(WatchPartyAuthUser("host_1", "Host", "h@x.dev"), backend)
            val guestGateway = TestGateway(WatchPartyAuthUser("guest_1", "Guest", "g@x.dev"), backend)
            val hostController = WatchPartySessionController(hostGateway, scope, logWarn = {}, logError = { _, _ -> })
            val guestController = WatchPartySessionController(guestGateway, scope, logWarn = {}, logError = { _, _ -> })

            val liveChannel = Channel(5L, 1L, "TRT 1 HD", "http://local/live/1.ts", "Ulusal", tvgId = "trt1.tr")
            val desc = WatchPartyContentDescriptor.fromChannel(liveChannel, WatchPartyContentType.LIVE_TV)

            hostController.createRoom(desc, initialPositionMs = 0L, isPlaying = true, liveOffsetMs = 15_000L)
            advanceUntilIdle()
            guestController.joinRoom(hostController.uiState.value.roomCode)
            advanceUntilIdle()

            // Case A: Non-DVR live TV -> MUST NEVER call seekTo(pos), only seekToLiveEdge()
            val nonDvrTarget = FakePlayerTarget(
                positionMs = 120_000L,
                durationMs = 0L,
                isPlaying = false,
                isLive = true,
                isDvrSupported = false,
                liveOffsetMs = 0L,
                activeContentId = desc.contentId
            )
            val nonDvrCoordinator = WatchPartyPlayerCoordinator(
                scope = scope,
                stateProvider = { guestController.uiState.value },
                localChannelsProvider = { listOf(liveChannel) },
                onSendHostCommand = {},
                onEvaluateTelemetry = { t, now -> guestController.evaluatePlayerTelemetry(t, now) },
                onConsumeDecision = { guestController.consumeSyncDecision(it) },
                onOpenLocalChannel = { _, _, _ -> },
                onReportContentUnavailable = {},
                onReportAmbiguousContent = {},
                onReportGuestControlBlocked = {}
            )
            nonDvrCoordinator.attachPlayerTarget(nonDvrTarget)
            nonDvrCoordinator.onPlaybackStateUpdated()

            assertEquals(0, nonDvrTarget.seekToCalls.size)
            assertEquals(1, nonDvrTarget.seekToLiveEdgeCalls)
            assertTrue(nonDvrTarget.isPlaying)

            // Case B: DVR-capable live TV with 15s liveOffset target -> seeks inside DVR window
            val dvrTarget = FakePlayerTarget(
                positionMs = 100_000L,
                durationMs = 300_000L,
                isPlaying = true,
                isLive = true,
                isDvrSupported = true,
                liveOffsetMs = 1_000L, // live edge = 101_000ms -> target 15_000ms behind = 86_000ms
                activeContentId = desc.contentId
            )
            nonDvrCoordinator.attachPlayerTarget(dvrTarget)
            hostController.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.SEEK,
                playbackPositionMs = 86_000L,
                isPlaying = true,
                liveOffsetMs = 15_000L
            )
            advanceUntilIdle()
            nonDvrCoordinator.onPlaybackStateUpdated()

            assertEquals(1, dvrTarget.seekToCalls.size)
            assertEquals(86_000L, dvrTarget.seekToCalls.single())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun bufferingAndTimelineNotReady_defersSeekAndReplaysOnMediaReady() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val backend = TestBackend()
            val hostGateway = TestGateway(WatchPartyAuthUser("host_1", "Host", "h@x.dev"), backend)
            val guestGateway = TestGateway(WatchPartyAuthUser("guest_1", "Guest", "g@x.dev"), backend)
            val hostController = WatchPartySessionController(hostGateway, scope, logWarn = {}, logError = { _, _ -> })
            val guestController = WatchPartySessionController(guestGateway, scope, logWarn = {}, logError = { _, _ -> })

            val movie = Channel(1L, 1L, "Arrival", "https://local/arrival.mp4", "Filmler")
            val desc = WatchPartyContentDescriptor.fromChannel(movie)
            var nowMs = 5_000_000L
            backend.serverClockMs = nowMs

            hostController.createRoom(desc, initialPositionMs = 40_000L, isPlaying = true)
            advanceUntilIdle()
            guestController.joinRoom(hostController.uiState.value.roomCode)
            advanceUntilIdle()

            // Player is buffering / timeline empty -> MUST defer seek
            val bufferingTarget = FakePlayerTarget(
                positionMs = 0L,
                durationMs = 600_000L,
                isPlaying = false,
                isLive = false,
                activeContentId = desc.contentId,
                readyForSeek = false
            )
            val coordinator = WatchPartyPlayerCoordinator(
                scope = scope,
                stateProvider = { guestController.uiState.value },
                localChannelsProvider = { listOf(movie) },
                onSendHostCommand = {},
                onEvaluateTelemetry = { t, now -> guestController.evaluatePlayerTelemetry(t, now) },
                onConsumeDecision = { guestController.consumeSyncDecision(it) },
                onOpenLocalChannel = { _, _, _ -> },
                onReportContentUnavailable = {},
                onReportAmbiguousContent = {},
                onReportGuestControlBlocked = {},
                clockMs = { nowMs }
            )
            coordinator.attachPlayerTarget(bufferingTarget)
            coordinator.onPlaybackStateUpdated()

            assertTrue(bufferingTarget.seekToCalls.isEmpty())
            assertTrue(coordinator.hasDeferredDecision())

            // 3 seconds pass while buffering; now ExoPlayer reaches STATE_READY
            nowMs += 3_000L
            bufferingTarget.readyForSeek = true
            coordinator.onMediaReady()

            assertFalse(coordinator.hasDeferredDecision())
            assertEquals(1, bufferingTarget.seekToCalls.size)
            // Projected forward by +3000ms during buffering -> 43_000ms!
            assertEquals(43_000L, bufferingTarget.seekToCalls.single())
            assertTrue(bufferingTarget.isPlaying)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun staleCrossRoomCommands_rejectedAndRoomSwitchClearsPendingWork() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val movie = Channel(1L, 1L, "Gladiator", "https://local/gladiator.mp4", "Filmler")
            val desc = WatchPartyContentDescriptor.fromChannel(movie)
            val sent = mutableListOf<WatchPartyPendingHostCommand>()
            val hostState = MutableStateFlow(makeActiveHostState(roomId = "room_A", content = desc))
            val coordinator = WatchPartyPlayerCoordinator(
                scope = scope,
                stateProvider = { hostState.value },
                localChannelsProvider = { listOf(movie) },
                onSendHostCommand = { sent += it },
                onEvaluateTelemetry = { _, _ -> null },
                onConsumeDecision = {},
                onOpenLocalChannel = { _, _, _ -> },
                onReportContentUnavailable = {},
                onReportAmbiguousContent = {},
                onReportGuestControlBlocked = {},
                coalesceWindowMs = 300L
            )
            coordinator.onActiveRoomChanged("room_A")
            coordinator.onHostPlayerAction(WatchPartyPlaybackAction.SEEK, overridePositionMs = 25_000L)

            // Switch room before coalesce window expires -> pending room_A seek MUST be cancelled
            hostState.value = makeActiveHostState(roomId = "room_B", content = desc)
            coordinator.onActiveRoomChanged("room_B")
            advanceTimeBy(500L)
            assertTrue(sent.isEmpty())

            // Cross-room playbackState (room_A state arriving while activeRoomId == room_B) is ignored
            val guestTarget = FakePlayerTarget(positionMs = 0L, isPlaying = false, isLive = false, activeContentId = desc.contentId)
            var evaluated = false
            val guestState = MutableStateFlow(
                WatchPartyUiState(
                    currentUser = WatchPartyAuthUser("guest_1", "Guest", null),
                    activeRoomId = "room_B",
                    room = WatchPartyRoom(id = "room_B", roomCode = "BBBBBB", hostId = "host_2"),
                    playbackState = WatchPartyPlaybackState(
                        roomId = "room_A",
                        contentId = desc.contentId,
                        contentType = WatchPartyContentType.VOD,
                        playbackPosition = 99_000L,
                        isPlaying = true,
                        commandSequence = 9L
                    )
                )
            )
            val guestCoordinator = WatchPartyPlayerCoordinator(
                scope = scope,
                stateProvider = { guestState.value },
                localChannelsProvider = { listOf(movie) },
                onSendHostCommand = {},
                onEvaluateTelemetry = { _, _ -> evaluated = true; null },
                onConsumeDecision = {},
                onOpenLocalChannel = { _, _, _ -> },
                onReportContentUnavailable = {},
                onReportAmbiguousContent = {},
                onReportGuestControlBlocked = {}
            )
            guestCoordinator.attachPlayerTarget(guestTarget)
            guestCoordinator.onPlaybackStateUpdated()
            assertFalse(evaluated)
            assertTrue(guestTarget.seekToCalls.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun localContentMatcher_matchesMetadataRefusesAmbiguousAndNeverLeaksStreamUrls() {
        val trt1 = Channel(
            id = 1L,
            playlistId = 1L,
            name = "TRT 1 FHD",
            streamUrl = "http://secret-iptv.local/user123/pass456/1001.ts",
            category = "Ulusal",
            tvgId = "trt1.tr"
        )
        val duplicateSportsA = Channel(
            id = 2L,
            playlistId = 1L,
            name = "Bein Sports 1 HD",
            streamUrl = "http://secret-iptv.local/live/a.ts",
            category = "Spor"
        )
        val duplicateSportsB = Channel(
            id = 3L,
            playlistId = 1L,
            name = "Bein Sports 1 4K",
            streamUrl = "http://secret-iptv.local/live/b.ts",
            category = "Spor"
        )
        val movieDuplicateLive = Channel(
            id = 4L,
            playlistId = 1L,
            name = "Matrix",
            streamUrl = "http://secret-iptv.local/live/matrix.ts",
            category = "Sinema TV"
        )
        val movieDuplicateVod = Channel(
            id = 5L,
            playlistId = 1L,
            name = "Matrix 1080p",
            streamUrl = "http://secret-iptv.local/movie/matrix.mp4",
            category = "Filmler"
        )

        val localLibrary = listOf(trt1, duplicateSportsA, duplicateSportsB, movieDuplicateLive, movieDuplicateVod)

        // 1. Exact contentId / tvgId match
        val hostTrtDesc = WatchPartyContentDescriptor.fromChannel(
            Channel(99L, 9L, "TR: TRT 1 4K", "https://other.host/token=xyz/trt.m3u8", "TV", tvgId = "TRT1.TR")
        )
        val match1 = WatchPartyLocalContentMatcher.match(hostTrtDesc, localLibrary)
        assertTrue(match1 is WatchPartyContentMatchResult.Matched)
        assertEquals(trt1.id, (match1 as WatchPartyContentMatchResult.Matched).channel.id)
        assertFalse(hostTrtDesc.toString().contains("other.host"))
        assertFalse(hostTrtDesc.toString().contains("token=xyz"))

        // 2. Ambiguous match with identical normalizedTitle + contentType + categoryHint -> REFUSE auto-play
        val sportsDesc = WatchPartyContentDescriptor.fromChannel(duplicateSportsA)
        val match2 = WatchPartyLocalContentMatcher.match(sportsDesc, localLibrary)
        assertTrue(match2 is WatchPartyContentMatchResult.Ambiguous)
        assertEquals(2, (match2 as WatchPartyContentMatchResult.Ambiguous).candidates.size)

        // 3. Disambiguation by contentType (VOD vs LIVE_TV)
        val vodDesc = WatchPartyContentDescriptor.fromChannel(movieDuplicateVod, WatchPartyContentType.VOD)
        val match3 = WatchPartyLocalContentMatcher.match(vodDesc, localLibrary)
        assertTrue(match3 is WatchPartyContentMatchResult.Matched)
        assertEquals(movieDuplicateVod.id, (match3 as WatchPartyContentMatchResult.Matched).channel.id)

        // 4. Not found -> CONTENT_UNAVAILABLE
        val missingDesc = WatchPartyContentDescriptor("wp_vod_missing", WatchPartyContentType.VOD, "Oppenheimer", "oppenheimer")
        val match4 = WatchPartyLocalContentMatcher.match(missingDesc, localLibrary)
        assertEquals(WatchPartyContentMatchResult.NotFound, match4)
    }

    @Test
    fun reconnectAndManualResync_incrementTriggerAndForceGuestSync() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val backend = TestBackend()
            val hostGateway = TestGateway(WatchPartyAuthUser("host_1", "Host", "h@x.dev"), backend)
            val guestGateway = TestGateway(WatchPartyAuthUser("guest_1", "Guest", "g@x.dev"), backend)
            val hostController = WatchPartySessionController(hostGateway, scope, logWarn = {}, logError = { _, _ -> })
            val guestController = WatchPartySessionController(guestGateway, scope, logWarn = {}, logError = { _, _ -> })

            val desc = WatchPartyContentDescriptor("wp_vod_resync", WatchPartyContentType.VOD, "Tenet", "tenet")
            hostController.createRoom(desc, initialPositionMs = 20_000L, isPlaying = true)
            advanceUntilIdle()
            guestController.joinRoom(hostController.uiState.value.roomCode)
            advanceUntilIdle()

            val before = guestController.uiState.value.resyncTriggerCount
            guestController.requestManualResync()
            assertEquals(before + 1L, guestController.uiState.value.resyncTriggerCount)

            guestGateway.emitConnectionState(WatchPartyConnectionState.RECONNECTING)
            advanceUntilIdle()
            guestGateway.emitConnectionState(WatchPartyConnectionState.CONNECTED)
            advanceUntilIdle()
            assertEquals(before + 2L, guestController.uiState.value.resyncTriggerCount)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // Finding #2: Auth / App Check Refresh, Max-1 Retry, Zero Retry on Network/5xx
    // -------------------------------------------------------------------------

    @Test
    fun apiClientRetry_refreshesAuthOnceAndAppCheckOnceAndMapsAppCheckErrorProperly() = runTest {
        // Case 1: 401 INVALID_AUTH_TOKEN -> force-refreshes ID token once and succeeds
        var authRefreshCalls = 0
        var appCheckRefreshCalls = 0
        var requestCount = 0
        val authRecovery = WatchPartyApiClient.executeAuthenticatedPost(
            endpoint = "sendPlaybackCommand",
            getAuthToken = { force ->
                if (force) authRefreshCalls++
                if (force) "fresh_id_token" else "stale_id_token"
            },
            getAppCheckToken = { force ->
                if (force) appCheckRefreshCalls++
                "valid_app_check"
            },
            executeHttp = { idToken, _ ->
                requestCount++
                if (idToken == "stale_id_token") {
                    WatchPartyHttpResponse(401, """{"error":"INVALID_AUTH_TOKEN","message":"Expired"}""")
                } else {
                    WatchPartyHttpResponse(200, """{"ok":true}""")
                }
            },
            parseSuccess = { it }
        )
        assertTrue(authRecovery.isSuccess)
        assertEquals(2, requestCount)
        assertEquals(1, authRefreshCalls)
        assertEquals(0, appCheckRefreshCalls)

        // Case 2: 401 INVALID_APP_CHECK_TOKEN -> force-refreshes App Check once and succeeds
        authRefreshCalls = 0
        appCheckRefreshCalls = 0
        requestCount = 0
        val appCheckRecovery = WatchPartyApiClient.executeAuthenticatedPost(
            endpoint = "sendPlaybackCommand",
            getAuthToken = { force ->
                if (force) authRefreshCalls++
                "valid_id_token"
            },
            getAppCheckToken = { force ->
                if (force) appCheckRefreshCalls++
                if (force) "fresh_app_check" else "stale_app_check"
            },
            executeHttp = { _, appCheckToken ->
                requestCount++
                if (appCheckToken == "stale_app_check") {
                    WatchPartyHttpResponse(401, """{"error":"INVALID_APP_CHECK_TOKEN","message":"Expired App Check"}""")
                } else {
                    WatchPartyHttpResponse(200, """{"ok":true}""")
                }
            },
            parseSuccess = { it }
        )
        assertTrue(appCheckRecovery.isSuccess)
        assertEquals(2, requestCount)
        assertEquals(0, authRefreshCalls)
        assertEquals(1, appCheckRefreshCalls)

        // Case 3: Persistent 401 MISSING_APP_CHECK_TOKEN -> max 1 retry (2 attempts total) and maps to AppCheckFailed (NOT NotSignedIn)
        requestCount = 0
        appCheckRefreshCalls = 0
        val persistentAppCheckFail = WatchPartyApiClient.executeAuthenticatedPost(
            endpoint = "createWatchPartyRoom",
            getAuthToken = { "valid_id_token" },
            getAppCheckToken = { force ->
                if (force) appCheckRefreshCalls++
                ""
            },
            executeHttp = { _, _ ->
                requestCount++
                WatchPartyHttpResponse(401, """{"error":"MISSING_APP_CHECK_TOKEN","message":"Missing header"}""")
            },
            parseSuccess = { it }
        )
        assertTrue(persistentAppCheckFail.isFailure)
        assertEquals(2, requestCount)
        assertEquals(1, appCheckRefreshCalls)
        val appCheckErr = persistentAppCheckFail.exceptionOrNull()
        assertTrue(appCheckErr is WatchPartyError.AppCheckFailed)
        assertFalse(appCheckErr is WatchPartyError.NotSignedIn)
        assertEquals("MISSING_APP_CHECK_TOKEN", (appCheckErr as WatchPartyError.AppCheckFailed).serverCode)
    }

    @Test
    fun apiClientRetry_neverRetriesOnNetworkTimeoutSslOrHttp500() = runTest {
        // Network IOException -> 1 attempt only
        var attempts = 0
        val ioRes = WatchPartyApiClient.executeAuthenticatedPost(
            endpoint = "sendPlaybackCommand",
            getAuthToken = { "tok" },
            getAppCheckToken = { "ac" },
            executeHttp = { _, _ ->
                attempts++
                throw IOException("Connection reset")
            },
            parseSuccess = { it }
        )
        assertEquals(1, attempts)
        assertEquals(WatchPartyError.NetworkUnavailable, ioRes.exceptionOrNull())

        // Timeout -> 1 attempt only
        attempts = 0
        val timeoutRes = WatchPartyApiClient.executeAuthenticatedPost(
            endpoint = "sendPlaybackCommand",
            getAuthToken = { "tok" },
            getAppCheckToken = { "ac" },
            executeHttp = { _, _ ->
                attempts++
                throw SocketTimeoutException("Read timed out")
            },
            parseSuccess = { it }
        )
        assertEquals(1, attempts)
        assertEquals(WatchPartyError.NetworkUnavailable, timeoutRes.exceptionOrNull())

        // SSL -> 1 attempt only
        attempts = 0
        val sslRes = WatchPartyApiClient.executeAuthenticatedPost(
            endpoint = "sendPlaybackCommand",
            getAuthToken = { "tok" },
            getAppCheckToken = { "ac" },
            executeHttp = { _, _ ->
                attempts++
                throw SSLHandshakeException("Handshake failed")
            },
            parseSuccess = { it }
        )
        assertEquals(1, attempts)
        val sslErr = sslRes.exceptionOrNull() as? WatchPartyError.ServerError
        assertNotNull(sslErr)
        assertEquals("SSL_ERROR", sslErr!!.serverCode)

        // HTTP 500 CLOSE_ROOM_FAILED with cleanupPending=true -> 1 attempt only, parses cleanupPending
        attempts = 0
        val http500Res = WatchPartyApiClient.executeAuthenticatedPost(
            endpoint = "closeWatchPartyRoom",
            getAuthToken = { "tok" },
            getAppCheckToken = { "ac" },
            executeHttp = { _, _ ->
                attempts++
                WatchPartyHttpResponse(
                    500,
                    """{"error":"CLOSE_ROOM_FAILED","cleanupPending":true,"message":"RTDB cleanup pending"}"""
                )
            },
            parseSuccess = { it }
        )
        assertEquals(1, attempts)
        val serverErr = http500Res.exceptionOrNull() as? WatchPartyError.ServerError
        assertNotNull(serverErr)
        assertEquals(500, serverErr!!.httpCode)
        assertEquals("CLOSE_ROOM_FAILED", serverErr.serverCode)
        assertTrue(serverErr.cleanupPending)
    }

    // -------------------------------------------------------------------------
    // Finding #3: Partial closeWatchPartyRoom Failure Recovery
    // -------------------------------------------------------------------------

    @Test
    fun closeRoomPartialFailure_handlesCleanupPendingVsStillActiveVsRoomClosed() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val desc = WatchPartyContentDescriptor("wp_vod_close", WatchPartyContentType.VOD, "Dune", "dune")

            // Subcase A: 500 CLOSE_ROOM_FAILED with cleanupPending=true -> isRoomClosing=true, NO false success, RTDB stays stopped
            val backendA = TestBackend()
            val hostGatewayA = TestGateway(WatchPartyAuthUser("host_1", "Host", "h@x.dev"), backendA)
            val hostControllerA = WatchPartySessionController(hostGatewayA, scope, logWarn = {}, logError = { _, _ -> })
            hostControllerA.createRoom(desc)
            advanceUntilIdle()

            hostGatewayA.failCloseWith = WatchPartyError.ServerError(
                httpCode = 500,
                serverCode = "CLOSE_ROOM_FAILED",
                detail = "RTDB wipe deferred",
                cleanupPending = true
            )
            hostControllerA.closeRoom()
            advanceUntilIdle()

            assertTrue(hostControllerA.uiState.value.isInRoom)
            assertTrue(hostControllerA.uiState.value.isRoomClosing)
            assertTrue(hostControllerA.uiState.value.error is WatchPartyError.ServerError)
            assertEquals(0, hostControllerA.activeRtdbListenerCount())

            // Host can exit closing room locally
            hostControllerA.exitClosingRoomLocally()
            assertFalse(hostControllerA.uiState.value.isInRoom)
            assertFalse(hostControllerA.uiState.value.isRoomClosing)

            // Subcase B: Network failure while room is still ACTIVE -> restarts BOTH Firestore & RTDB observers
            val backendB = TestBackend()
            val hostGatewayB = TestGateway(WatchPartyAuthUser("host_1", "Host", "h@x.dev"), backendB)
            val hostControllerB = WatchPartySessionController(hostGatewayB, scope, logWarn = {}, logError = { _, _ -> })
            hostControllerB.createRoom(desc)
            advanceUntilIdle()

            hostGatewayB.failCloseWith = WatchPartyError.NetworkUnavailable
            hostControllerB.closeRoom()
            advanceUntilIdle()

            assertTrue(hostControllerB.uiState.value.isInRoom)
            assertFalse(hostControllerB.uiState.value.isRoomClosing)
            assertEquals(WatchPartyError.NetworkUnavailable, hostControllerB.uiState.value.error)
            assertEquals(3, hostControllerB.activeFirestoreListenerCount())
            assertEquals(5, hostControllerB.activeRtdbListenerCount())

            // Subcase C: 410 ROOM_CLOSED -> safe local exit without error
            hostGatewayB.failCloseWith = WatchPartyError.RoomClosed
            hostControllerB.closeRoom()
            advanceUntilIdle()
            assertFalse(hostControllerB.uiState.value.isInRoom)
            assertNull(hostControllerB.uiState.value.error)
            assertEquals(0, hostControllerB.activeFirestoreListenerCount())
            assertEquals(0, hostControllerB.activeRtdbListenerCount())
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // Finding #4: Privacy-Safe PERMISSION_DENIED Logging Across All Firestore Streams
    // -------------------------------------------------------------------------

    @Test
    fun firestorePermissionDenied_neverLogsErrorOrPiiAndHandlesParticipantsMessagesQuietly() = runTest {
        val infoLogs = mutableListOf<String>()
        val errorLogs = mutableListOf<String>()
        val streams = listOf("room", "participants", "messages")

        streams.forEach { stream ->
            val mapped = classifyWatchPartyFirestoreErrorCode(
                roomId = "room_xyz",
                stream = stream,
                errorCodeName = "PERMISSION_DENIED",
                logInfo = { infoLogs += it },
                logError = { errorLogs += it }
            )
            assertTrue(mapped is WatchPartyFirestoreErrorDecision.PermissionRevoked)
        }

        // ZERO Log.e calls for PERMISSION_DENIED, ZERO PII in info logs
        assertTrue(errorLogs.isEmpty())
        assertEquals(3, infoLogs.size)
        infoLogs.forEach { msg ->
            assertFalse(msg.contains("@"))
            assertFalse(msg.contains("http"))
            assertFalse(msg.contains("uid="))
        }

        // Non-permission errors log code only (still zero PII)
        val unexpected = classifyWatchPartyFirestoreErrorCode(
            roomId = "room_xyz",
            stream = "room",
            errorCodeName = "UNAVAILABLE",
            logInfo = { infoLogs += it },
            logError = { errorLogs += it }
        )
        assertTrue(unexpected is WatchPartyFirestoreErrorDecision.UnexpectedError)
        assertEquals(1, errorLogs.size)
        assertFalse(errorLogs.single().contains("@"))
        assertFalse(errorLogs.single().contains("uid="))

        // SessionController handles participants & messages PERMISSION_DENIED without flashing error
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val warnLogs = mutableListOf<String>()
            val errLogs = mutableListOf<String>()
            val backend = TestBackend()
            val guestGateway = TestGateway(WatchPartyAuthUser("guest_1", "Guest", "secret@user.dev"), backend)
            val hostGateway = TestGateway(WatchPartyAuthUser("host_1", "Host", "host@user.dev"), backend)
            val hostController = WatchPartySessionController(hostGateway, scope, logWarn = {}, logError = { _, _ -> })
            val guestController = WatchPartySessionController(
                guestGateway,
                scope,
                logWarn = { warnLogs += it },
                logError = { m, _ -> errLogs += m }
            )

            hostController.createRoom(WatchPartyContentDescriptor("wp_vod_p", WatchPartyContentType.VOD, "Film", "film"))
            advanceUntilIdle()
            guestController.joinRoom(hostController.uiState.value.roomCode)
            advanceUntilIdle()

            guestGateway.simulateParticipantsPermissionRevoked(backend.roomId)
            guestGateway.simulateMessagesPermissionRevoked(backend.roomId)
            advanceUntilIdle()

            assertTrue(warnLogs.isEmpty())
            assertTrue(errLogs.isEmpty())
            assertNull(guestController.uiState.value.error)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // Finding #5: Premium Renewal Sync & Failure-Safe Chat Input Clearing
    // -------------------------------------------------------------------------

    @Test
    fun premiumRenewal_unlocksHostFlagWhileServerStillEnforcesAndChatPreservesInputOnFailure() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val backend = TestBackend()
            val hostGateway = TestGateway(WatchPartyAuthUser("host_1", "Host", "h@x.dev"), backend)
            val hostController = WatchPartySessionController(hostGateway, scope, logWarn = {}, logError = { _, _ -> })
            val desc = WatchPartyContentDescriptor("wp_vod_prem", WatchPartyContentType.VOD, "Film", "film")

            hostController.createRoom(desc)
            advanceUntilIdle()

            // Server denies playback -> hostPremiumExpired becomes true
            hostGateway.failPlaybackWith = WatchPartyError.PremiumRequired
            hostController.sendHostPlaybackCommand(WatchPartyPlaybackAction.PAUSE, 1_000L, false)
            advanceUntilIdle()
            assertTrue(hostController.uiState.value.hostPremiumExpired)

            // Verified Premium refresh unlocks UI flag
            hostController.syncVerifiedPremiumStatus(isPremiumActive = true)
            assertFalse(hostController.uiState.value.hostPremiumExpired)
            assertNull(hostController.uiState.value.error)

            // Server still enforces PREMIUM_REQUIRED -> re-locks flag
            hostController.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 1_000L, true)
            advanceUntilIdle()
            assertTrue(hostController.uiState.value.hostPremiumExpired)

            // Chat failure returns false -> caller keeps draft text!
            var chatDraft = "Merhaba ekip!"
            hostGateway.failMessageWith = WatchPartyError.RateLimited(retryAfterMs = 2_000L)
            hostController.sendChatMessage(chatDraft) { success ->
                if (success) chatDraft = ""
            }
            advanceUntilIdle()
            assertEquals("Merhaba ekip!", chatDraft)
            assertTrue(hostController.uiState.value.error is WatchPartyError.RateLimited)

            // Chat success returns true -> caller clears input!
            hostGateway.failMessageWith = null
            hostController.sendChatMessage(chatDraft) { success ->
                if (success) chatDraft = ""
            }
            advanceUntilIdle()
            assertEquals("", chatDraft)
            assertNull(hostController.uiState.value.error)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // Finding #6: Deep Link Validation & Inactive Watch Party Safety
    // -------------------------------------------------------------------------

    @Test
    fun deepLinkHandling_validatesStrictlyPrefillsCodeWithoutAutoJoiningAndRejectsInvalidUris() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val backend = TestBackend()
            val gateway = TestGateway(WatchPartyAuthUser("user_1", "User", "u@x.dev"), backend)
            val controller = WatchPartySessionController(gateway, scope, logWarn = {}, logError = { _, _ -> })

            // Valid invite URI -> prefilled, NEVER auto-joined!
            assertTrue(controller.handleDeepLinkUri("soykenplay://watchparty/join?code=ab2-3cd"))
            advanceUntilIdle()
            assertEquals("AB23CD", controller.uiState.value.pendingDeepLinkRoomCode)
            assertFalse(controller.uiState.value.isInRoom)
            assertEquals(0, gateway.joinCallCount)

            controller.consumePendingDeepLinkCode()
            assertNull(controller.uiState.value.pendingDeepLinkRoomCode)

            // Invalid URIs -> strictly rejected
            assertNull(WatchPartyCodeValidator.extractDeepLinkRoomCode(null))
            assertNull(WatchPartyCodeValidator.extractDeepLinkRoomCode(""))
            assertNull(WatchPartyCodeValidator.extractDeepLinkRoomCode("https://evil.example/watchparty/join?code=AB23CD"))
            assertNull(WatchPartyCodeValidator.extractDeepLinkRoomCode("soykenplay://otherhost/join?code=AB23CD"))
            assertNull(WatchPartyCodeValidator.extractDeepLinkRoomCode("soykenplay://watchparty/join?code=BAD"))
            assertNull(WatchPartyCodeValidator.extractDeepLinkRoomCode("soykenplay://watchparty/join?code=TOOLONG99"))
            assertFalse(controller.handleDeepLinkUri("soykenplay://watchparty/join?code=12$456"))
            assertNull(controller.uiState.value.pendingDeepLinkRoomCode)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun inactiveWatchParty_neverBlocksPlayerControlsAndDisposesCleanly() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            var blockedNotified = false
            val idleState = WatchPartyUiState()
            val coordinator = WatchPartyPlayerCoordinator(
                scope = scope,
                stateProvider = { idleState },
                localChannelsProvider = { emptyList() },
                onSendHostCommand = {},
                onEvaluateTelemetry = { _, _ -> null },
                onConsumeDecision = {},
                onOpenLocalChannel = { _, _, _ -> },
                onReportContentUnavailable = {},
                onReportAmbiguousContent = {},
                onReportGuestControlBlocked = { blockedNotified = true }
            )

            assertFalse(coordinator.shouldBlockGuestPlaybackControl())
            assertFalse(coordinator.handleGuestControlAttempt())
            assertFalse(blockedNotified)

            coordinator.dispose()
            assertFalse(coordinator.hasDeferredDecision())
            assertFalse(coordinator.isTemporarySpeedActive())
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // Test Doubles
    // -------------------------------------------------------------------------

    private fun makeActiveHostState(roomId: String, content: WatchPartyContentDescriptor): WatchPartyUiState {
        val hostUid = "host_1"
        return WatchPartyUiState(
            currentUser = WatchPartyAuthUser(hostUid, "Host", "host@test.dev"),
            activeRoomId = roomId,
            room = WatchPartyRoom(
                id = roomId,
                roomCode = "AB23CD",
                hostId = hostUid,
                status = WatchPartyRoomStatus.ACTIVE.wireValue,
                contentId = content.contentId,
                contentType = content.contentType.wireValue,
                contentTitle = content.title,
                normalizedTitle = content.normalizedTitle
            )
        )
    }

    private class FakePlayerTarget(
        var positionMs: Long = 0L,
        var durationMs: Long = 600_000L,
        var isPlaying: Boolean = true,
        var isLive: Boolean = false,
        var isDvrSupported: Boolean = false,
        var liveOffsetMs: Long = 0L,
        @JvmField var playbackSpeed: Float = 1.0f,
        var activeContentId: String = "",
        var readyForSeek: Boolean = true
    ) : WatchPartyPlayerTarget {
        val seekToCalls = mutableListOf<Long>()
        var seekToLiveEdgeCalls = 0

        override fun readTelemetry(): WatchPartyPlayerTelemetry = WatchPartyPlayerTelemetry(
            positionMs = positionMs,
            durationMs = durationMs,
            isPlaying = isPlaying,
            isLive = isLive,
            isDvrSupported = isDvrSupported,
            liveOffsetMs = liveOffsetMs,
            playbackSpeed = playbackSpeed,
            activeContentId = activeContentId,
            isReady = readyForSeek,
            isTimelineReady = readyForSeek,
            isBuffering = !readyForSeek
        )

        override fun isMediaReadyForSeek(): Boolean = readyForSeek
        override fun play() { isPlaying = true }
        override fun pause() { isPlaying = false }
        override fun seekTo(positionMs: Long) {
            this.positionMs = positionMs
            seekToCalls += positionMs
        }
        override fun seekToLiveEdge() {
            seekToLiveEdgeCalls += 1
        }
        override fun setPlaybackSpeed(speed: Float) {
            playbackSpeed = speed
        }
        override fun getCurrentPlaybackSpeed(): Float = playbackSpeed
    }

    private class TestBackend {
        var roomId: String = "room_final_1"
        var roomCode: String = "XY98ZT"
        var serverClockMs: Long = 1_000_000L
        var commandSequence: Long = 0L

        val roomFlow = MutableStateFlow<WatchPartyRoom?>(null)
        val participantsFlow = MutableStateFlow<List<WatchPartyParticipant>>(emptyList())
        val messagesFlow = MutableStateFlow<List<WatchPartyChatMessage>>(emptyList())
        val playbackFlow = MutableStateFlow<WatchPartyPlaybackState?>(null)
        val syncEventFlow = MutableStateFlow<WatchPartySyncEvent?>(null)
        val presenceFlow = MutableStateFlow<Map<String, WatchPartyPresenceEntry>>(emptyMap())
    }

    private class TestGateway(
        private val user: WatchPartyAuthUser,
        private val backend: TestBackend
    ) : WatchPartyGateway {
        var failPlaybackWith: WatchPartyError? = null
        var failCloseWith: WatchPartyError? = null
        var failMessageWith: WatchPartyError? = null
        var joinCallCount: Int = 0

        private val authFlow = MutableStateFlow<WatchPartyAuthUser?>(user)
        private val connectionStateFlow = MutableStateFlow(WatchPartyConnectionState.CONNECTED)
        private val participantsRevoked = MutableSharedFlow<String>(extraBufferCapacity = 4)
        private val messagesRevoked = MutableSharedFlow<String>(extraBufferCapacity = 4)

        fun emitConnectionState(state: WatchPartyConnectionState) {
            connectionStateFlow.value = state
        }

        fun simulateParticipantsPermissionRevoked(roomId: String) {
            participantsRevoked.tryEmit(roomId)
        }

        fun simulateMessagesPermissionRevoked(roomId: String) {
            messagesRevoked.tryEmit(roomId)
        }

        override fun currentSignedInUser(): WatchPartyAuthUser = user
        override fun observeSignedInUser(): Flow<WatchPartyAuthUser?> = authFlow
        override fun isRealtimeDatabaseConfigured(): Boolean = true

        override suspend fun createRoom(
            content: WatchPartyContentDescriptor,
            initialPositionMs: Long,
            isPlaying: Boolean,
            liveOffsetMs: Long,
            playbackSpeed: Float
        ): Result<CreateRoomResponse> {
            backend.commandSequence = 1L
            backend.roomFlow.value = WatchPartyRoom(
                id = backend.roomId,
                roomCode = backend.roomCode,
                hostId = user.uid,
                hostDisplayName = user.displayName,
                status = WatchPartyRoomStatus.ACTIVE.wireValue,
                contentId = content.contentId,
                contentType = content.contentType.wireValue,
                contentTitle = content.title,
                normalizedTitle = content.normalizedTitle,
                tvgId = content.tvgId,
                categoryHint = content.categoryHint,
                participantCount = 1
            )
            backend.playbackFlow.value = WatchPartyPlaybackState(
                roomId = backend.roomId,
                contentId = content.contentId,
                contentType = content.contentType,
                playbackPosition = initialPositionMs,
                isPlaying = isPlaying,
                playbackSpeed = playbackSpeed,
                serverTimestamp = backend.serverClockMs,
                liveOffset = liveOffsetMs,
                commandSequence = backend.commandSequence,
                hostId = user.uid,
                action = if (isPlaying) WatchPartyPlaybackAction.PLAY else WatchPartyPlaybackAction.PAUSE,
                contentTitle = content.title,
                normalizedTitle = content.normalizedTitle,
                tvgId = content.tvgId,
                categoryHint = content.categoryHint
            )
            return Result.success(
                CreateRoomResponse(
                    roomId = backend.roomId,
                    roomCode = backend.roomCode,
                    hostId = user.uid,
                    commandSequence = backend.commandSequence,
                    serverTimestamp = backend.serverClockMs
                )
            )
        }

        override suspend fun joinRoom(rawCodeOrLink: String): Result<JoinRoomResponse> {
            joinCallCount++
            val room = backend.roomFlow.value ?: return Result.failure(WatchPartyError.RoomNotFound)
            if (WatchPartyCodeValidator.normalize(rawCodeOrLink) != room.roomCode) {
                return Result.failure(WatchPartyError.RoomNotFound)
            }
            return Result.success(
                JoinRoomResponse(
                    roomId = room.id,
                    roomCode = room.roomCode,
                    hostId = room.hostId,
                    role = WatchPartyRole.MEMBER,
                    participantCount = room.participantCount + 1,
                    content = room.toContentDescriptor()
                )
            )
        }

        override suspend fun leaveRoom(roomId: String): Result<Unit> = Result.success(Unit)

        override suspend fun closeRoom(roomId: String): Result<Unit> {
            failCloseWith?.let { return Result.failure(it) }
            backend.roomFlow.value = backend.roomFlow.value?.copy(status = WatchPartyRoomStatus.CLOSED.wireValue)
            return Result.success(Unit)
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
            failPlaybackWith?.let { return Result.failure(it) }
            backend.commandSequence += 1L
            val prev = backend.playbackFlow.value
            val desc = content ?: prev?.toContentDescriptor() ?: WatchPartyContentDescriptor(
                "unknown",
                WatchPartyContentType.VOD,
                "",
                ""
            )
            backend.playbackFlow.value = WatchPartyPlaybackState(
                roomId = roomId,
                contentId = desc.contentId,
                contentType = desc.contentType,
                playbackPosition = playbackPositionMs,
                isPlaying = isPlaying,
                playbackSpeed = playbackSpeed,
                serverTimestamp = backend.serverClockMs,
                liveOffset = liveOffsetMs,
                commandSequence = backend.commandSequence,
                hostId = user.uid,
                action = action,
                contentTitle = desc.title,
                normalizedTitle = desc.normalizedTitle,
                tvgId = desc.tvgId,
                categoryHint = desc.categoryHint
            )
            return Result.success(
                PlaybackCommandResponse(roomId, backend.commandSequence, backend.serverClockMs)
            )
        }

        override suspend fun sendMessage(roomId: String, rawText: String): Result<SendMessageResponse> {
            failMessageWith?.let { return Result.failure(it) }
            return Result.success(SendMessageResponse("msg_1", backend.serverClockMs))
        }

        override fun observeRoom(uid: String, roomId: String): Flow<WatchPartyRoom?> = backend.roomFlow

        override fun observeParticipants(uid: String, roomId: String): Flow<List<WatchPartyParticipant>> =
            callbackFlow {
                val dataJob = launch { backend.participantsFlow.collect { trySend(it) } }
                val revJob = launch {
                    participantsRevoked.collect { id ->
                        if (id == roomId) {
                            close(WatchPartyFirestorePermissionRevokedException(roomId, "PERMISSION_DENIED"))
                        }
                    }
                }
                awaitClose {
                    dataJob.cancel()
                    revJob.cancel()
                }
            }

        override fun observeMessages(uid: String, roomId: String): Flow<List<WatchPartyChatMessage>> =
            callbackFlow {
                val dataJob = launch { backend.messagesFlow.collect { trySend(it) } }
                val revJob = launch {
                    messagesRevoked.collect { id ->
                        if (id == roomId) {
                            close(WatchPartyFirestorePermissionRevokedException(roomId, "PERMISSION_DENIED"))
                        }
                    }
                }
                awaitClose {
                    dataJob.cancel()
                    revJob.cancel()
                }
            }

        override fun observePlaybackState(roomId: String): Flow<WatchPartyPlaybackState?> = backend.playbackFlow
        override fun observeLatestSyncEvent(roomId: String): Flow<WatchPartySyncEvent?> = backend.syncEventFlow
        override fun observePresence(roomId: String): Flow<Map<String, WatchPartyPresenceEntry>> = backend.presenceFlow
        override fun observeServerTimeOffsetMs(): Flow<Long> = MutableStateFlow(0L)
        override fun attachSelfPresence(roomId: String, uid: String): Flow<WatchPartyConnectionState> =
            connectionStateFlow
        override suspend fun detachSelfPresence(roomId: String, uid: String) {}
    }
}
