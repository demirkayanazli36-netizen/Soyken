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
import com.example.watchparty.WatchPartyConfig
import com.example.watchparty.WatchPartyConnectionState
import com.example.watchparty.WatchPartyContentDescriptor
import com.example.watchparty.WatchPartyContentType
import com.example.watchparty.WatchPartyError
import com.example.watchparty.WatchPartyFirestorePermissionRevokedException
import com.example.watchparty.WatchPartyGateway
import com.example.watchparty.WatchPartyMessageValidator
import com.example.watchparty.WatchPartyParticipant
import com.example.watchparty.WatchPartyPlaybackAction
import com.example.watchparty.WatchPartyPlaybackState
import com.example.watchparty.WatchPartyPlayerTelemetry
import com.example.watchparty.WatchPartyPresenceEntry
import com.example.watchparty.WatchPartyRealtimePermissionRevokedException
import com.example.watchparty.WatchPartyRealtimeService
import com.example.watchparty.WatchPartyRole
import com.example.watchparty.WatchPartyRoom
import com.example.watchparty.WatchPartyRoomStatus
import com.example.watchparty.WatchPartySessionController
import com.example.watchparty.WatchPartySyncDecision
import com.example.watchparty.WatchPartySyncEngine
import com.example.watchparty.WatchPartySyncEvent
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WatchPartyUnitTest {

    @Test
    fun contentDescriptor_neverLeaksStreamUrlOrCredentialsAndMatchesAcrossUsers() {
        val hostChannel = Channel(
            id = 101L,
            playlistId = 1L,
            name = "TR: TRT 1 FHD",
            streamUrl = "http://secret-host-provider.example.com:8080/live/hostUser/superSecretPass/9991.ts",
            category = "Ulusal",
            tvgId = "trt1.tr"
        )
        val guestChannel = Channel(
            id = 505L,
            playlistId = 7L,
            name = "TRT 1 4K HEVC",
            streamUrl = "https://guest-iptv.example.org/token=abcdef123456/trt1.m3u8",
            category = "Türkiye Kanalları",
            tvgId = "TRT1.TR"
        )

        val hostDesc = WatchPartyContentDescriptor.fromChannel(hostChannel)
        val guestDesc = WatchPartyContentDescriptor.fromChannel(guestChannel)

        // Same contentId and normalizedTitle across completely different private M3U servers
        assertEquals(hostDesc.contentId, guestDesc.contentId)
        assertEquals("trt 1", hostDesc.normalizedTitle)
        assertEquals("trt 1", guestDesc.normalizedTitle)
        assertEquals(WatchPartyContentType.LIVE_TV, hostDesc.contentType)

        // Strict privacy invariant: zero stream URL or credential substrings anywhere
        val serializedHost = hostDesc.toString()
        assertFalse(serializedHost.contains("secret-host-provider"))
        assertFalse(serializedHost.contains("hostUser"))
        assertFalse(serializedHost.contains("superSecretPass"))
        assertFalse(serializedHost.contains("9991.ts"))
    }

    @Test
    fun contentDescriptor_infersVodVsLiveTvCorrectly() {
        val vodMovie = Channel(
            playlistId = 1L,
            name = "Inception (2010)",
            streamUrl = "https://cdn.example.com/movie/user/pass/12345.mp4",
            category = "Filmler"
        )
        val liveChannel = Channel(
            playlistId = 1L,
            name = "CNN Türk HD",
            streamUrl = "http://live.example.com/live/user/pass/42.ts",
            category = "Haber"
        )

        assertEquals(WatchPartyContentType.VOD, WatchPartyContentDescriptor.inferContentType(vodMovie))
        assertEquals(WatchPartyContentType.LIVE_TV, WatchPartyContentDescriptor.inferContentType(liveChannel))
    }

    @Test
    fun roomCodeValidator_normalizesDirectCodesAndInviteLinks() {
        assertEquals("AB23CD", WatchPartyCodeValidator.normalize(" ab2-3cd "))
        assertTrue(WatchPartyCodeValidator.isValid("ab2-3cd"))
        assertEquals(
            "AB23CD",
            WatchPartyCodeValidator.normalize("soykenplay://watchparty/join?code=ab23cd")
        )
        assertTrue(WatchPartyCodeValidator.isValid("soykenplay://watchparty/join?code=AB23CD"))
        assertEquals(
            "soykenplay://watchparty/join?code=AB23CD",
            WatchPartyCodeValidator.buildInviteLink("ab2-3cd")
        )

        assertFalse(WatchPartyCodeValidator.isValid("AB23"))
        assertFalse(WatchPartyCodeValidator.isValid("AB23CDEF"))
        assertFalse(WatchPartyCodeValidator.isValid("AB23$!"))
        assertFalse(WatchPartyCodeValidator.isValid(""))
    }

    @Test
    fun messageValidator_sanitizesAndEnforcesLengthLimits() {
        val valid = WatchPartyMessageValidator.validateAndSanitize("  Merhaba\u0007\n\n\n\ndünya!  ")
        assertTrue(valid is WatchPartyMessageValidator.ValidationResult.Valid)
        assertEquals(
            "Merhaba\n\ndünya!",
            (valid as WatchPartyMessageValidator.ValidationResult.Valid).sanitizedText
        )

        assertTrue(
            WatchPartyMessageValidator.validateAndSanitize("   \n  ") is
                WatchPartyMessageValidator.ValidationResult.Invalid
        )
        val tooLong = "a".repeat(WatchPartyConfig.MAX_MESSAGE_LENGTH + 1)
        assertTrue(
            WatchPartyMessageValidator.validateAndSanitize(tooLong) is
                WatchPartyMessageValidator.ValidationResult.Invalid
        )
    }

    @Test
    fun syncEngine_rejectsStaleAndDuplicateCommandSequenceUnlessForceResync() {
        val state = WatchPartyPlaybackState(
            roomId = "room1",
            contentId = "wp_vod_1",
            contentType = WatchPartyContentType.VOD,
            playbackPosition = 60_000L,
            isPlaying = true,
            playbackSpeed = 1.0f,
            serverTimestamp = 1_000_000L,
            commandSequence = 5L,
            hostId = "host1",
            action = WatchPartyPlaybackAction.PLAY
        )
        val telemetry = WatchPartyPlayerTelemetry(
            positionMs = 60_000L,
            durationMs = 300_000L,
            isPlaying = true,
            isLive = false,
            activeContentId = "wp_vod_1"
        )

        val duplicate = WatchPartySyncEngine.evaluate(
            incoming = state,
            telemetry = telemetry,
            lastAppliedSequence = 5L,
            serverTimeOffsetMs = 0L,
            forceResync = false,
            nowClientMs = 1_000_000L
        )
        assertTrue(duplicate is WatchPartySyncDecision.IgnoreStale)

        val older = WatchPartySyncEngine.evaluate(
            incoming = state.copy(commandSequence = 4L),
            telemetry = telemetry,
            lastAppliedSequence = 5L,
            serverTimeOffsetMs = 0L,
            forceResync = false,
            nowClientMs = 1_000_000L
        )
        assertTrue(older is WatchPartySyncDecision.IgnoreStale)

        val forced = WatchPartySyncEngine.evaluate(
            incoming = state,
            telemetry = telemetry,
            lastAppliedSequence = 5L,
            serverTimeOffsetMs = 0L,
            forceResync = true,
            nowClientMs = 1_002_000L
        )
        assertTrue(forced is WatchPartySyncDecision.HardSeek)
        assertEquals(62_000L, (forced as WatchPartySyncDecision.HardSeek).targetPositionMs)
        assertEquals("reconnect_resync", forced.reason)
    }

    @Test
    fun syncEngine_vodProjectionAndDriftThresholds() {
        val baseState = WatchPartyPlaybackState(
            roomId = "room1",
            contentId = "wp_vod_movie",
            contentType = WatchPartyContentType.VOD,
            playbackPosition = 100_000L,
            isPlaying = true,
            playbackSpeed = 1.0f,
            serverTimestamp = 2_000_000L,
            commandSequence = 10L,
            hostId = "host1",
            action = WatchPartyPlaybackAction.PLAY
        )

        // Server is +500ms ahead of client clock; nowClientMs = 2_000_500 -> serverNow = 2_001_000
        // Projected position = 100_000 + 1_000 = 101_000ms
        val projected = WatchPartySyncEngine.computeProjectedVodPositionMs(
            state = baseState,
            serverTimeOffsetMs = 500L,
            nowClientMs = 2_000_500L,
            mediaDurationMs = 500_000L
        )
        assertEquals(101_000L, projected)

        // Paused state MUST NOT advance clock
        val pausedProjected = WatchPartySyncEngine.computeProjectedVodPositionMs(
            state = baseState.copy(isPlaying = false),
            serverTimeOffsetMs = 500L,
            nowClientMs = 2_010_000L,
            mediaDurationMs = 500_000L
        )
        assertEquals(100_000L, pausedProjected)

        // Within deadband (100ms drift) -> NoOp
        val deadbandDecision = WatchPartySyncEngine.evaluate(
            incoming = baseState,
            telemetry = WatchPartyPlayerTelemetry(
                positionMs = 100_900L,
                durationMs = 500_000L,
                isPlaying = true,
                isLive = false,
                activeContentId = "wp_vod_movie"
            ),
            lastAppliedSequence = 9L,
            serverTimeOffsetMs = 500L,
            nowClientMs = 2_000_500L
        )
        assertTrue(deadbandDecision is WatchPartySyncDecision.NoOp)

        // Behind by 900ms (within 350..1800ms) -> AdjustSpeed(1.05x)
        val catchUpDecision = WatchPartySyncEngine.evaluate(
            incoming = baseState,
            telemetry = WatchPartyPlayerTelemetry(
                positionMs = 100_100L,
                durationMs = 500_000L,
                isPlaying = true,
                isLive = false,
                activeContentId = "wp_vod_movie"
            ),
            lastAppliedSequence = 9L,
            serverTimeOffsetMs = 500L,
            nowClientMs = 2_000_500L
        )
        assertTrue(catchUpDecision is WatchPartySyncDecision.AdjustSpeed)
        assertEquals(1.05f, (catchUpDecision as WatchPartySyncDecision.AdjustSpeed).adjustedSpeed, 0.001f)

        // Ahead by 900ms -> AdjustSpeed(0.95x)
        val slowDownDecision = WatchPartySyncEngine.evaluate(
            incoming = baseState,
            telemetry = WatchPartyPlayerTelemetry(
                positionMs = 101_900L,
                durationMs = 500_000L,
                isPlaying = true,
                isLive = false,
                activeContentId = "wp_vod_movie"
            ),
            lastAppliedSequence = 9L,
            serverTimeOffsetMs = 500L,
            nowClientMs = 2_000_500L
        )
        assertTrue(slowDownDecision is WatchPartySyncDecision.AdjustSpeed)
        assertEquals(0.95f, (slowDownDecision as WatchPartySyncDecision.AdjustSpeed).adjustedSpeed, 0.001f)

        // Drift > 1800ms (3500ms behind) -> HardSeek
        val hardSeekDecision = WatchPartySyncEngine.evaluate(
            incoming = baseState,
            telemetry = WatchPartyPlayerTelemetry(
                positionMs = 97_500L,
                durationMs = 500_000L,
                isPlaying = true,
                isLive = false,
                activeContentId = "wp_vod_movie"
            ),
            lastAppliedSequence = 9L,
            serverTimeOffsetMs = 500L,
            nowClientMs = 2_000_500L
        )
        assertTrue(hardSeekDecision is WatchPartySyncDecision.HardSeek)
        assertEquals(101_000L, (hardSeekDecision as WatchPartySyncDecision.HardSeek).targetPositionMs)
        assertEquals("large_drift", hardSeekDecision.reason)
    }

    @Test
    fun syncEngine_detectsContentChange() {
        val state = WatchPartyPlaybackState(
            roomId = "room1",
            contentId = "wp_live_tv_new",
            contentType = WatchPartyContentType.LIVE_TV,
            contentTitle = "TRT Spor",
            normalizedTitle = "trt spor",
            tvgId = "trtspor.tr",
            isPlaying = true,
            commandSequence = 12L,
            action = WatchPartyPlaybackAction.CONTENT_CHANGE
        )
        val telemetry = WatchPartyPlayerTelemetry(
            positionMs = 0L,
            isPlaying = true,
            isLive = true,
            activeContentId = "wp_live_tv_old"
        )

        val decision = WatchPartySyncEngine.evaluate(
            incoming = state,
            telemetry = telemetry,
            lastAppliedSequence = 11L,
            serverTimeOffsetMs = 0L
        )
        assertTrue(decision is WatchPartySyncDecision.ContentChanged)
        val changed = decision as WatchPartySyncDecision.ContentChanged
        assertEquals("wp_live_tv_new", changed.descriptor.contentId)
        assertEquals("TRT Spor", changed.descriptor.title)
    }

    @Test
    fun syncEngine_liveTvRespectsDvrAndNonDvrHonestly() {
        val liveState = WatchPartyPlaybackState(
            roomId = "room1",
            contentId = "wp_live_1",
            contentType = WatchPartyContentType.LIVE_TV,
            isPlaying = true,
            liveOffset = 12_000L,
            commandSequence = 3L,
            action = WatchPartyPlaybackAction.PLAY
        )

        // Non-DVR stream must NOT pretend to seek to 12s liveOffset
        val nonDvrDecision = WatchPartySyncEngine.evaluate(
            incoming = liveState,
            telemetry = WatchPartyPlayerTelemetry(
                positionMs = 0L,
                isPlaying = false,
                isLive = true,
                isDvrSupported = false,
                liveOffsetMs = 0L,
                activeContentId = "wp_live_1"
            ),
            lastAppliedSequence = 2L,
            serverTimeOffsetMs = 0L
        )
        assertTrue(nonDvrDecision is WatchPartySyncDecision.SyncLiveEdge)
        val nonDvr = nonDvrDecision as WatchPartySyncDecision.SyncLiveEdge
        assertFalse(nonDvr.supportsDvr)
        assertEquals(0L, nonDvr.targetLiveOffsetMs)
        assertTrue(nonDvr.useLiveEdge)

        // DVR stream aligns to 12s liveOffset when local offset differs by > 2500ms
        val dvrDecision = WatchPartySyncEngine.evaluate(
            incoming = liveState,
            telemetry = WatchPartyPlayerTelemetry(
                positionMs = 0L,
                isPlaying = true,
                isLive = true,
                isDvrSupported = true,
                liveOffsetMs = 1_000L,
                activeContentId = "wp_live_1"
            ),
            lastAppliedSequence = 2L,
            serverTimeOffsetMs = 0L
        )
        assertTrue(dvrDecision is WatchPartySyncDecision.SyncLiveEdge)
        val dvr = dvrDecision as WatchPartySyncDecision.SyncLiveEdge
        assertTrue(dvr.supportsDvr)
        assertEquals(12_000L, dvr.targetLiveOffsetMs)
        assertFalse(dvr.useLiveEdge)
    }

    @Test
    fun realtimeUrlResolver_neverFabricatesUrlAndValidatesHttpsFirebaseHosts() {
        // Must return null when neither BuildConfig nor google-services has an RTDB URL
        assertNull(WatchPartyRealtimeService.resolveRealtimeDatabaseUrl("", null))
        assertNull(WatchPartyRealtimeService.resolveRealtimeDatabaseUrl("   ", ""))

        // Must reject insecure http:// or non-Firebase domains
        assertNull(
            WatchPartyRealtimeService.resolveRealtimeDatabaseUrl(
                "http://example.firebaseio.com",
                "https://evil.example.com"
            )
        )

        // Valid regional .firebasedatabase.app URL accepted and trailing slash normalized
        assertEquals(
            "https://soyken-play-default-rtdb.europe-west1.firebasedatabase.app",
            WatchPartyRealtimeService.resolveRealtimeDatabaseUrl(
                "https://soyken-play-default-rtdb.europe-west1.firebasedatabase.app/",
                null
            )
        )

        // Falls back to FirebaseOptions databaseUrl when BuildConfig placeholder is empty
        assertEquals(
            "https://soyken-play-default-rtdb.firebaseio.com",
            WatchPartyRealtimeService.resolveRealtimeDatabaseUrl(
                "",
                "https://soyken-play-default-rtdb.firebaseio.com"
            )
        )

        // Verified project RTDB URL is configured in BuildConfig and resolves cleanly
        assertEquals(
            "https://gen-lang-client-0649889808-default-rtdb.firebaseio.com",
            WatchPartyRealtimeService.resolveRealtimeDatabaseUrl(
                BuildConfig.WATCH_PARTY_RTDB_URL,
                null
            )
        )
    }

    @Test
    fun apiErrorParser_mapsStructuredServerErrorsToTurkishWatchPartyErrors() {
        val full = WatchPartyApiClient.parseServerError(
            409,
            """{"error":"ROOM_FULL","message":"Room capacity reached"}"""
        )
        assertEquals(WatchPartyError.RoomFull, full)

        val hostOnly = WatchPartyApiClient.parseServerError(
            403,
            """{"error":"FORBIDDEN_HOST_ONLY"}"""
        )
        assertEquals(WatchPartyError.UnauthorizedHostAction, hostOnly)

        val locked = WatchPartyApiClient.parseServerError(
            429,
            """{"error":"TOO_MANY_FAILED_ATTEMPTS","retryAfterMs":30000}"""
        )
        assertTrue(locked is WatchPartyError.TooManyFailedAttempts)
        assertEquals(30_000L, (locked as WatchPartyError.TooManyFailedAttempts).retryAfterMs)

        val rtdbMissing = WatchPartyApiClient.parseServerError(
            503,
            """{"error":"RTDB_NOT_CONFIGURED"}"""
        )
        assertEquals(WatchPartyError.RealtimeDatabaseNotConfigured, rtdbMissing)

        val notFoundEndpoint = WatchPartyApiClient.parseServerError(404, "")
        assertTrue(notFoundEndpoint is WatchPartyError.ServerError)
        assertNotEquals("", notFoundEndpoint.userMessage)

        val premiumRequired = WatchPartyApiClient.parseServerError(
            403,
            """{"error":"PREMIUM_REQUIRED","reason":"ENTITLEMENT_EXPIRED"}"""
        )
        assertEquals(WatchPartyError.PremiumRequired, premiumRequired)

        val entitlementFailed = WatchPartyApiClient.parseServerError(
            503,
            """{"error":"ENTITLEMENT_CHECK_FAILED"}"""
        )
        assertEquals(WatchPartyError.EntitlementCheckFailed, entitlementFailed)
    }

    // -------------------------------------------------------------------------
    // Stage 3 Pre-Deployment Hardening Tests:
    // Listener Teardown Order, PERMISSION_DENIED Race Prevention & 2-Device Sync
    // -------------------------------------------------------------------------

    @Test
    fun sessionController_leaveAndCloseRoomCancelRtdbListenersBeforeBackendCall() = runTest {
        val controllerScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val roomBus = SimulatedWatchPartyBackend()
            val hostUser = WatchPartyAuthUser(uid = "host_1", displayName = "Host", email = "host@test.dev")
            val guestUser = WatchPartyAuthUser(uid = "guest_1", displayName = "Guest", email = "guest@test.dev")

            var hostRtdbCountAtClose = -1
            var guestRtdbCountAtLeave = -1

            val hostGateway = FakeWatchPartyGateway(
                user = hostUser,
                backend = roomBus,
                onBeforeCloseRoom = {
                    // Captured inside gateway.closeRoom() before backend wipes RTDB room
                    hostRtdbCountAtClose = it
                }
            )
            val guestGateway = FakeWatchPartyGateway(
                user = guestUser,
                backend = roomBus,
                onBeforeLeaveRoom = {
                    guestRtdbCountAtLeave = it
                }
            )

            val hostController = WatchPartySessionController(
                gateway = hostGateway,
                scope = controllerScope,
                logWarn = {},
                logError = { _, _ -> }
            )
            val guestController = WatchPartySessionController(
                gateway = guestGateway,
                scope = controllerScope,
                logWarn = {},
                logError = { _, _ -> }
            )
            hostGateway.activeRtdbCounter = { hostController.activeRtdbListenerCount() }
            guestGateway.activeRtdbCounter = { guestController.activeRtdbListenerCount() }

            val movie = WatchPartyContentDescriptor(
                contentId = "wp_vod_matrix",
                contentType = WatchPartyContentType.VOD,
                title = "The Matrix",
                normalizedTitle = "the matrix"
            )

            hostController.createRoom(content = movie, initialPositionMs = 15_000L, isPlaying = true)
            advanceUntilIdle()
            assertTrue(hostController.uiState.value.isInRoom)
            assertEquals(5, hostController.activeRtdbListenerCount())
            assertEquals(3, hostController.activeFirestoreListenerCount())

            val code = hostController.uiState.value.roomCode
            guestController.joinRoom(code)
            advanceUntilIdle()
            assertTrue(guestController.uiState.value.isInRoom)
            assertEquals(5, guestController.activeRtdbListenerCount())

            // Guest leaves: RTDB listeners MUST already be 0 BEFORE gateway.leaveRoom executes
            guestController.leaveRoom()
            advanceUntilIdle()
            assertEquals(0, guestRtdbCountAtLeave)
            assertEquals(0, guestController.activeRtdbListenerCount())
            assertEquals(0, guestController.activeFirestoreListenerCount())
            assertFalse(guestController.uiState.value.isInRoom)
            assertNull(guestController.uiState.value.error)

            // Host closes: RTDB listeners MUST already be 0 BEFORE gateway.closeRoom executes
            hostController.closeRoom()
            advanceUntilIdle()
            assertEquals(0, hostRtdbCountAtClose)
            assertEquals(0, hostController.activeRtdbListenerCount())
            assertEquals(0, hostController.activeFirestoreListenerCount())
            assertFalse(hostController.uiState.value.isInRoom)
            assertNull(hostController.uiState.value.error)
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun sessionController_remoteHostCloseSuppressesRtdbPermissionDeniedRaceWithoutFlashingError() = runTest {
        val controllerScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val backend = SimulatedWatchPartyBackend()
            val hostUser = WatchPartyAuthUser(uid = "host_1", displayName = "Host", email = "host@test.dev")
            val guestUser = WatchPartyAuthUser(uid = "guest_1", displayName = "Guest", email = "guest@test.dev")

            val hostGateway = FakeWatchPartyGateway(user = hostUser, backend = backend)
            val guestGateway = FakeWatchPartyGateway(user = guestUser, backend = backend)

            val hostController = WatchPartySessionController(
                gateway = hostGateway,
                scope = controllerScope,
                permissionRevokedGraceMs = 600L,
                logWarn = {},
                logError = { _, _ -> }
            )
            val guestController = WatchPartySessionController(
                gateway = guestGateway,
                scope = controllerScope,
                permissionRevokedGraceMs = 600L,
                logWarn = {},
                logError = { _, _ -> }
            )

            val movie = WatchPartyContentDescriptor(
                contentId = "wp_vod_dune",
                contentType = WatchPartyContentType.VOD,
                title = "Dune",
                normalizedTitle = "dune"
            )
            hostController.createRoom(content = movie, initialPositionMs = 0L, isPlaying = true)
            advanceUntilIdle()
            guestController.joinRoom(hostController.uiState.value.roomCode)
            advanceUntilIdle()
            assertEquals(5, guestController.activeRtdbListenerCount())

            // Simulate the exact real-world race: RTDB wipes members/{uid} & fails Guest playback observer
            // with PERMISSION_DENIED 200ms BEFORE Firestore delivers room.status == CLOSED.
            guestGateway.simulateRtdbPermissionRevoked(backend.roomId)
            advanceTimeBy(100L)

            // Guest RTDB listeners are already cancelled cleanly, and NO error is flashed!
            assertEquals(0, guestController.activeRtdbListenerCount())
            assertNull(guestController.uiState.value.error)

            // Now Firestore snapshot delivers CLOSED 200ms later
            backend.markRoomClosedInFirestore()
            advanceUntilIdle()

            assertFalse(guestController.uiState.value.isInRoom)
            assertNull(guestController.uiState.value.error)
            assertEquals(0, guestController.activeFirestoreListenerCount())
            assertEquals(
                "Oda sahibi Birlikte İzle odasını kapattı.",
                guestController.uiState.value.notice
            )
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun twoDevicePlaybackSync_hostCommandsSynchronizeGuestWithDriftSeekPauseContentChangeAndReconnect() = runTest {
        val controllerScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val backend = SimulatedWatchPartyBackend()
            val hostUser = WatchPartyAuthUser(uid = "host_1", displayName = "Host", email = "host@test.dev")
            val guestUser = WatchPartyAuthUser(uid = "guest_1", displayName = "Guest", email = "guest@test.dev")

            val hostGateway = FakeWatchPartyGateway(user = hostUser, backend = backend, serverOffsetMs = 0L)
            val guestGateway = FakeWatchPartyGateway(user = guestUser, backend = backend, serverOffsetMs = 400L)

            val hostController = WatchPartySessionController(
                gateway = hostGateway,
                scope = controllerScope,
                logWarn = {},
                logError = { _, _ -> }
            )
            val guestController = WatchPartySessionController(
                gateway = guestGateway,
                scope = controllerScope,
                logWarn = {},
                logError = { _, _ -> }
            )

        val movieA = WatchPartyContentDescriptor(
            contentId = "wp_vod_movie_a",
            contentType = WatchPartyContentType.VOD,
            title = "Interstellar",
            normalizedTitle = "interstellar"
        )
        val movieB = WatchPartyContentDescriptor(
            contentId = "wp_vod_movie_b",
            contentType = WatchPartyContentType.VOD,
            title = "Inception",
            normalizedTitle = "inception"
        )

        // 1. Host creates room at 30_000ms (seq=1) at serverTime = 1_000_000
        backend.serverClockMs = 1_000_000L
        hostController.createRoom(content = movieA, initialPositionMs = 30_000L, isPlaying = true)
        advanceUntilIdle()

        // 2. Guest joins room -> receives initial playbackState (seq=1) and performs initial reconnect/join HardSeek
        guestController.joinRoom(hostController.uiState.value.roomCode)
        advanceUntilIdle()
        assertEquals(1L, guestController.uiState.value.playbackState?.commandSequence)

        // Guest local clock is 1_000_600 -> with +400ms serverOffset -> serverNow = 1_001_000 (+1000ms elapsed)
        // Expected projected position = 31_000ms
        val joinDecision = guestController.evaluatePlayerTelemetry(
            telemetry = WatchPartyPlayerTelemetry(
                positionMs = 0L,
                durationMs = 600_000L,
                isPlaying = false,
                isLive = false,
                activeContentId = movieA.contentId
            ),
            nowClientMs = 1_000_600L
        )
        assertTrue(joinDecision is WatchPartySyncDecision.HardSeek)
        assertEquals(31_000L, (joinDecision as WatchPartySyncDecision.HardSeek).targetPositionMs)
        assertEquals(1L, guestController.uiState.value.lastAppliedCommandSequence)

        // Duplicate evaluation of seq=1 is ignored as stale
        val staleDecision = guestController.evaluatePlayerTelemetry(
            telemetry = WatchPartyPlayerTelemetry(
                positionMs = 31_000L,
                durationMs = 600_000L,
                isPlaying = true,
                isLive = false,
                activeContentId = movieA.contentId
            ),
            nowClientMs = 1_000_700L
        )
        assertTrue(staleDecision is WatchPartySyncDecision.IgnoreStale)

        // 3. Host sends PLAY sync checkpoint (seq=2) at 60_000ms; Guest is slightly behind by 800ms -> smooth AdjustSpeed(1.05x)
        backend.serverClockMs = 1_030_000L
        hostController.sendHostPlaybackCommand(
            action = WatchPartyPlaybackAction.PLAY,
            playbackPositionMs = 60_000L,
            isPlaying = true,
            playbackSpeed = 1.0f
        )
        advanceUntilIdle()
        assertEquals(2L, guestController.uiState.value.playbackState?.commandSequence)

        val driftDecision = guestController.evaluatePlayerTelemetry(
            telemetry = WatchPartyPlayerTelemetry(
                positionMs = 59_700L, // projected at serverNow=1_030_500 is 60_500 -> 800ms behind
                durationMs = 600_000L,
                isPlaying = true,
                isLive = false,
                activeContentId = movieA.contentId
            ),
            nowClientMs = 1_030_100L // +400ms offset = 1_030_500
        )
        assertTrue(driftDecision is WatchPartySyncDecision.AdjustSpeed)
        assertEquals(1.05f, (driftDecision as WatchPartySyncDecision.AdjustSpeed).adjustedSpeed, 0.001f)

        // 4. Host sends SEEK to 180_000ms (seq=3) -> Guest executes HardSeek(host_seek)
        backend.serverClockMs = 1_040_000L
        hostController.sendHostPlaybackCommand(
            action = WatchPartyPlaybackAction.SEEK,
            playbackPositionMs = 180_000L,
            isPlaying = true
        )
        advanceUntilIdle()
        val seekDecision = guestController.evaluatePlayerTelemetry(
            telemetry = WatchPartyPlayerTelemetry(
                positionMs = 61_000L,
                durationMs = 600_000L,
                isPlaying = true,
                isLive = false,
                activeContentId = movieA.contentId
            ),
            nowClientMs = 1_039_600L // +400ms offset = 1_040_000
        )
        assertTrue(seekDecision is WatchPartySyncDecision.HardSeek)
        assertEquals(180_000L, (seekDecision as WatchPartySyncDecision.HardSeek).targetPositionMs)
        assertEquals("host_seek", seekDecision.reason)

        // 5. Host sends PAUSE at 185_000ms (seq=4) -> Guest pauses via ApplyState (within 350ms deadband)
        backend.serverClockMs = 1_045_000L
        hostController.sendHostPlaybackCommand(
            action = WatchPartyPlaybackAction.PAUSE,
            playbackPositionMs = 185_000L,
            isPlaying = false
        )
        advanceUntilIdle()
        val pauseDecision = guestController.evaluatePlayerTelemetry(
            telemetry = WatchPartyPlayerTelemetry(
                positionMs = 184_900L,
                durationMs = 600_000L,
                isPlaying = true,
                isLive = false,
                activeContentId = movieA.contentId
            ),
            nowClientMs = 1_044_600L
        )
        assertTrue(pauseDecision is WatchPartySyncDecision.ApplyState)
        assertFalse((pauseDecision as WatchPartySyncDecision.ApplyState).shouldPlay)

        // 6. Host changes content to movieB (seq=5) -> Guest gets ContentChanged
        backend.serverClockMs = 1_050_000L
        hostController.sendHostPlaybackCommand(
            action = WatchPartyPlaybackAction.CONTENT_CHANGE,
            playbackPositionMs = 0L,
            isPlaying = true,
            content = movieB
        )
        advanceUntilIdle()
        val contentDecision = guestController.evaluatePlayerTelemetry(
            telemetry = WatchPartyPlayerTelemetry(
                positionMs = 185_000L,
                durationMs = 600_000L,
                isPlaying = false,
                isLive = false,
                activeContentId = movieA.contentId
            ),
            nowClientMs = 1_049_600L
        )
        assertTrue(contentDecision is WatchPartySyncDecision.ContentChanged)
        assertEquals(movieB.contentId, (contentDecision as WatchPartySyncDecision.ContentChanged).descriptor.contentId)

        // 7. Guest disconnects and reconnects -> forceResync triggers HardSeek even on already-applied seq=5
        guestGateway.emitConnectionState(WatchPartyConnectionState.RECONNECTING)
        advanceUntilIdle()
        guestGateway.emitConnectionState(WatchPartyConnectionState.CONNECTED)
        advanceUntilIdle()

        val reconnectDecision = guestController.evaluatePlayerTelemetry(
            telemetry = WatchPartyPlayerTelemetry(
                positionMs = 1_000L,
                durationMs = 600_000L,
                isPlaying = true,
                isLive = false,
                activeContentId = movieB.contentId
            ),
            nowClientMs = 1_054_600L // +400ms offset = 1_055_000 -> +5000ms since seq=5 -> projected=5000ms
        )
        assertTrue(reconnectDecision is WatchPartySyncDecision.HardSeek)
        assertEquals(5_000L, (reconnectDecision as WatchPartySyncDecision.HardSeek).targetPositionMs)
        assertEquals("reconnect_resync", reconnectDecision.reason)
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun sessionController_firestorePermissionRevokedOnClosedRoomExitsCleanlyWithoutError() = runTest {
        val controllerScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val backend = SimulatedWatchPartyBackend()
            val hostUser = WatchPartyAuthUser(uid = "host_1", displayName = "Host", email = "host@test.dev")
            val guestUser = WatchPartyAuthUser(uid = "guest_1", displayName = "Guest", email = "guest@test.dev")

            val hostGateway = FakeWatchPartyGateway(user = hostUser, backend = backend)
            val guestGateway = FakeWatchPartyGateway(user = guestUser, backend = backend)

            val hostController = WatchPartySessionController(
                gateway = hostGateway,
                scope = controllerScope,
                logWarn = {},
                logError = { _, _ -> }
            )
            val guestController = WatchPartySessionController(
                gateway = guestGateway,
                scope = controllerScope,
                logWarn = {},
                logError = { _, _ -> }
            )

            val movie = WatchPartyContentDescriptor(
                contentId = "wp_vod_close_fs",
                contentType = WatchPartyContentType.VOD,
                title = "Avatar",
                normalizedTitle = "avatar"
            )
            hostController.createRoom(content = movie, initialPositionMs = 0L, isPlaying = true)
            advanceUntilIdle()
            guestController.joinRoom(hostController.uiState.value.roomCode)
            advanceUntilIdle()
            assertTrue(guestController.uiState.value.isInRoom)

            // Hardened firestore.rules denies reads once status transitions to CLOSED
            guestGateway.simulateFirestorePermissionRevoked(backend.roomId)
            advanceUntilIdle()

            assertFalse(guestController.uiState.value.isInRoom)
            assertNull(guestController.uiState.value.error)
            assertEquals(0, guestController.activeFirestoreListenerCount())
            assertEquals(0, guestController.activeRtdbListenerCount())
            assertEquals(
                "Oda sahibi Birlikte İzle odasını kapattı.",
                guestController.uiState.value.notice
            )
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun sessionController_hostLosingPremiumDisablesPlaybackFlagWhileKeepingCloseRoomWorking() = runTest {
        val controllerScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val backend = SimulatedWatchPartyBackend()
            val hostUser = WatchPartyAuthUser(uid = "host_1", displayName = "Host", email = "host@test.dev")
            val hostGateway = FakeWatchPartyGateway(user = hostUser, backend = backend)
            val hostController = WatchPartySessionController(
                gateway = hostGateway,
                scope = controllerScope,
                logWarn = {},
                logError = { _, _ -> }
            )

            val movie = WatchPartyContentDescriptor(
                contentId = "wp_vod_exp",
                contentType = WatchPartyContentType.VOD,
                title = "Tenet",
                normalizedTitle = "tenet"
            )
            hostController.createRoom(content = movie, initialPositionMs = 0L, isPlaying = true)
            advanceUntilIdle()
            assertTrue(hostController.uiState.value.isHost)
            assertFalse(hostController.uiState.value.hostPremiumExpired)

            // Simulate backend rejecting playback command with PREMIUM_REQUIRED
            hostGateway.failPlaybackWith = WatchPartyError.PremiumRequired
            hostController.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.PAUSE,
                playbackPositionMs = 5_000L,
                isPlaying = false
            )
            advanceUntilIdle()

            assertTrue(hostController.uiState.value.hostPremiumExpired)
            assertEquals(WatchPartyError.PremiumRequired, hostController.uiState.value.error)

            // Host MUST still be able to close their room cleanly
            hostController.closeRoom()
            advanceUntilIdle()
            assertFalse(hostController.uiState.value.isInRoom)
            assertFalse(hostController.uiState.value.hostPremiumExpired)
            assertNull(hostController.uiState.value.error)
        } finally {
            controllerScope.cancel()
        }
    }

    @Test
    fun watchPartyRoomStatusClosingAndUnknownAreFailClosed() {
        assertEquals(WatchPartyRoomStatus.ACTIVE, WatchPartyRoomStatus.fromWire("ACTIVE"))
        assertEquals(WatchPartyRoomStatus.CLOSING, WatchPartyRoomStatus.fromWire("CLOSING"))
        assertEquals(WatchPartyRoomStatus.CLOSED, WatchPartyRoomStatus.fromWire("CLOSED"))
        assertEquals(WatchPartyRoomStatus.CLOSED, WatchPartyRoomStatus.fromWire(""))
        assertEquals(WatchPartyRoomStatus.CLOSED, WatchPartyRoomStatus.fromWire(null))
        assertEquals(WatchPartyRoomStatus.CLOSED, WatchPartyRoomStatus.fromWire("UNKNOWN"))

        val closingRoom = WatchPartyRoom(
            id = "room_closing",
            roomCode = "AB23CD",
            hostId = "host_1",
            status = WatchPartyRoomStatus.CLOSING.wireValue
        )
        assertFalse(closingRoom.isActiveRoom)
        assertEquals(WatchPartyRoomStatus.CLOSING, closingRoom.parsedStatus)
    }

    private class SimulatedWatchPartyBackend {
        var roomId: String = "room_sim_1"
        var roomCode: String = "AB23CD"
        var serverClockMs: Long = 1_000_000L
        var commandSequence: Long = 0L

        val roomFlow = MutableStateFlow<WatchPartyRoom?>(null)
        val participantsFlow = MutableStateFlow<List<WatchPartyParticipant>>(emptyList())
        val messagesFlow = MutableStateFlow<List<WatchPartyChatMessage>>(emptyList())
        val playbackFlow = MutableStateFlow<WatchPartyPlaybackState?>(null)
        val syncEventFlow = MutableStateFlow<WatchPartySyncEvent?>(null)
        val presenceFlow = MutableStateFlow<Map<String, WatchPartyPresenceEntry>>(emptyMap())

        fun markRoomClosedInFirestore() {
            roomFlow.value = roomFlow.value?.copy(status = WatchPartyRoomStatus.CLOSED.wireValue)
        }
    }

    private class FakeWatchPartyGateway(
        private val user: WatchPartyAuthUser,
        private val backend: SimulatedWatchPartyBackend,
        private val serverOffsetMs: Long = 0L,
        private val onBeforeLeaveRoom: (Int) -> Unit = {},
        private val onBeforeCloseRoom: (Int) -> Unit = {}
    ) : WatchPartyGateway {
        var activeRtdbCounter: () -> Int = { 0 }
        var failPlaybackWith: WatchPartyError? = null

        private val authFlow = MutableStateFlow<WatchPartyAuthUser?>(user)
        private val connectionStateFlow = MutableStateFlow(WatchPartyConnectionState.CONNECTED)
        private val permissionRevokedSignal = MutableSharedFlow<String>(extraBufferCapacity = 4)
        private val firestorePermissionRevokedSignal = MutableSharedFlow<String>(extraBufferCapacity = 4)

        fun simulateRtdbPermissionRevoked(roomId: String) {
            permissionRevokedSignal.tryEmit(roomId)
        }

        fun simulateFirestorePermissionRevoked(roomId: String) {
            firestorePermissionRevokedSignal.tryEmit(roomId)
        }

        fun emitConnectionState(state: WatchPartyConnectionState) {
            connectionStateFlow.value = state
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
            val room = WatchPartyRoom(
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
            backend.roomFlow.value = room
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
            val room = backend.roomFlow.value ?: return Result.failure(WatchPartyError.RoomNotFound)
            if (WatchPartyCodeValidator.normalize(rawCodeOrLink) != room.roomCode) {
                return Result.failure(WatchPartyError.RoomNotFound)
            }
            val updated = room.copy(participantCount = room.participantCount + 1)
            backend.roomFlow.value = updated
            return Result.success(
                JoinRoomResponse(
                    roomId = room.id,
                    roomCode = room.roomCode,
                    hostId = room.hostId,
                    role = WatchPartyRole.MEMBER,
                    participantCount = updated.participantCount,
                    content = room.toContentDescriptor()
                )
            )
        }

        override suspend fun leaveRoom(roomId: String): Result<Unit> {
            onBeforeLeaveRoom(activeRtdbCounter())
            return Result.success(Unit)
        }

        override suspend fun closeRoom(roomId: String): Result<Unit> {
            onBeforeCloseRoom(activeRtdbCounter())
            backend.markRoomClosedInFirestore()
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
                contentId = "unknown",
                contentType = WatchPartyContentType.VOD,
                title = "",
                normalizedTitle = ""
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
                PlaybackCommandResponse(
                    roomId = roomId,
                    commandSequence = backend.commandSequence,
                    serverTimestamp = backend.serverClockMs
                )
            )
        }

        override suspend fun sendMessage(roomId: String, rawText: String): Result<SendMessageResponse> =
            Result.success(SendMessageResponse(messageId = "msg_1", serverTimestamp = backend.serverClockMs))

        override fun observeRoom(uid: String, roomId: String): Flow<WatchPartyRoom?> = callbackFlow {
            val roomJob = launch {
                backend.roomFlow.collect { trySend(it) }
            }
            val revokeJob = launch {
                firestorePermissionRevokedSignal.collect { revokedRoomId ->
                    if (revokedRoomId == roomId) {
                        close(
                            WatchPartyFirestorePermissionRevokedException(
                                roomId = roomId,
                                detail = "PERMISSION_DENIED"
                            )
                        )
                    }
                }
            }
            awaitClose {
                roomJob.cancel()
                revokeJob.cancel()
            }
        }
        override fun observeParticipants(uid: String, roomId: String): Flow<List<WatchPartyParticipant>> =
            backend.participantsFlow
        override fun observeMessages(uid: String, roomId: String): Flow<List<WatchPartyChatMessage>> =
            backend.messagesFlow

        override fun observePlaybackState(roomId: String): Flow<WatchPartyPlaybackState?> = callbackFlow {
            val stateJob = launch {
                backend.playbackFlow.collect { trySend(it) }
            }
            val revokeJob = launch {
                permissionRevokedSignal.collect { revokedRoomId ->
                    if (revokedRoomId == roomId) {
                        close(
                            WatchPartyRealtimePermissionRevokedException(
                                roomId = roomId,
                                node = WatchPartyConfig.RTDB_NODE_PLAYBACK_STATE,
                                detail = "Permission denied"
                            )
                        )
                    }
                }
            }
            awaitClose {
                stateJob.cancel()
                revokeJob.cancel()
            }
        }

        override fun observeLatestSyncEvent(roomId: String): Flow<WatchPartySyncEvent?> = backend.syncEventFlow
        override fun observePresence(roomId: String): Flow<Map<String, WatchPartyPresenceEntry>> = backend.presenceFlow
        override fun observeServerTimeOffsetMs(): Flow<Long> = MutableStateFlow(serverOffsetMs)
        override fun attachSelfPresence(roomId: String, uid: String): Flow<WatchPartyConnectionState> =
            connectionStateFlow
        override suspend fun detachSelfPresence(roomId: String, uid: String) {}
    }
}

