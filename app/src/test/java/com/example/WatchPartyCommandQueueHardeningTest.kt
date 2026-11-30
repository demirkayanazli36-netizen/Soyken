package com.example

import com.example.data.model.Channel
import com.example.watchparty.CreateRoomResponse
import com.example.watchparty.JoinRoomResponse
import com.example.watchparty.PlaybackCommandResponse
import com.example.watchparty.SendMessageResponse
import com.example.watchparty.WatchPartyApiClient
import com.example.watchparty.WatchPartyAuthUser
import com.example.watchparty.WatchPartyChatMessage
import com.example.watchparty.WatchPartyConfig
import com.example.watchparty.WatchPartyConnectionState
import com.example.watchparty.WatchPartyContentDescriptor
import com.example.watchparty.WatchPartyContentType
import com.example.watchparty.WatchPartyError
import com.example.watchparty.WatchPartyGateway
import com.example.watchparty.WatchPartyHostCommandRateLimiter
import com.example.watchparty.WatchPartyHttpResponse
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WatchPartyCommandQueueHardeningTest {

    // -------------------------------------------------------------------------
    // 1. Delayed first HTTP request MUST hold second request (strict single-flight)
    // -------------------------------------------------------------------------

    @Test
    fun singleFlightQueue_secondCommandWaitsUntilDelayedFirstHttpCompletes() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val gateway = QueueTestGateway(WatchPartyAuthUser("host_1", "Host", "h@x.dev"))
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            val contentA = makeDescriptor("movie_a", "Movie A")
            controller.createRoom(contentA, initialPositionMs = 0L, isPlaying = true)
            advanceUntilIdle()

            val firstGate = CompletableDeferred<Result<PlaybackCommandResponse>>()
            gateway.nextGates.addLast(firstGate)

            // Send #1 (blocks in-flight)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.SEEK, 15_000L, true)
            runCurrent()
            assertEquals(1, gateway.dispatchedCommands.size)
            assertEquals(1, controller.inFlightHostCommandCount())

            // Send #2 while #1 is still in-flight -> MUST wait, NOT fire concurrently
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PAUSE, 15_000L, false)
            advanceTimeBy(1_500L)
            runCurrent()
            assertEquals(1, gateway.dispatchedCommands.size)
            assertEquals(1, controller.inFlightHostCommandCount())
            assertTrue(controller.hasPendingHostCommand())

            // Release #1 -> #2 dispatches strictly after #1 finishes
            firstGate.complete(Result.success(PlaybackCommandResponse(gateway.roomId, 2L, 1_000L)))
            advanceUntilIdle()

            assertEquals(2, gateway.dispatchedCommands.size)
            assertEquals(WatchPartyPlaybackAction.SEEK, gateway.dispatchedCommands[0].action)
            assertEquals(WatchPartyPlaybackAction.PAUSE, gateway.dispatchedCommands[1].action)
            assertEquals(1, controller.maxObservedConcurrentHostCommands())
            assertEquals(0, controller.inFlightHostCommandCount())
            assertFalse(controller.isHostCommandWorkerActive())
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 2. Rapid SEEK -> PAUSE ordering (both in-flight & merged pending)
    // -------------------------------------------------------------------------

    @Test
    fun rapidSeekThenPause_preservesOrderingAndFinalPausedPositionState() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val gateway = QueueTestGateway(WatchPartyAuthUser("host_1", "Host", "h@x.dev"))
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            controller.createRoom(makeDescriptor("movie_a", "Movie A"))
            advanceUntilIdle()

            // Hold request #1 so rapid SEEK -> PAUSE queue up behind it
            val holdGate = CompletableDeferred<Result<PlaybackCommandResponse>>()
            gateway.nextGates.addLast(holdGate)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 10_000L, true)
            runCurrent()

            // Rapid SEEK(42s) then PAUSE(42s) while #1 is in-flight -> merges without losing position or paused state
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.SEEK, 42_000L, true)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PAUSE, 42_000L, false)
            runCurrent()

            val pending = controller.pendingHostCommandSnapshot()
            assertNotNull(pending)
            assertEquals(WatchPartyPlaybackAction.PAUSE, pending!!.action)
            assertEquals(42_000L, pending.playbackPositionMs)
            assertFalse(pending.isPlaying)

            holdGate.complete(Result.success(PlaybackCommandResponse(gateway.roomId, 2L, 1_000L)))
            advanceUntilIdle()

            assertEquals(2, gateway.dispatchedCommands.size)
            assertEquals(WatchPartyPlaybackAction.PLAY, gateway.dispatchedCommands[0].action)
            assertEquals(WatchPartyPlaybackAction.PAUSE, gateway.dispatchedCommands[1].action)
            assertEquals(42_000L, gateway.dispatchedCommands[1].playbackPositionMs)
            assertFalse(gateway.dispatchedCommands[1].isPlaying)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 3. SEEK -> CONTENT_CHANGE ordering & old SEEK never applied to new content
    // -------------------------------------------------------------------------

    @Test
    fun seekThenContentChange_dropsStalePendingOldSeekAndNeverBypassesQueue() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val gateway = QueueTestGateway(WatchPartyAuthUser("host_1", "Host", "h@x.dev"))
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            val contentA = makeDescriptor("movie_a", "Movie A")
            val contentB = makeDescriptor("movie_b", "Movie B")
            controller.createRoom(contentA)
            advanceUntilIdle()

            val firstGate = CompletableDeferred<Result<PlaybackCommandResponse>>()
            gateway.nextGates.addLast(firstGate)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 5_000L, true)
            runCurrent()

            // Queue SEEK on old content A, then switch to content B -> old SEEK MUST be replaced by CONTENT_CHANGE(B)
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.SEEK,
                playbackPositionMs = 99_000L,
                isPlaying = true,
                sourceContentId = contentA.contentId
            )
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.CONTENT_CHANGE,
                playbackPositionMs = 0L,
                isPlaying = true,
                content = contentB,
                sourceContentId = contentB.contentId
            )
            runCurrent()

            // CONTENT_CHANGE MUST NOT bypass the in-flight request!
            assertEquals(1, gateway.dispatchedCommands.size)

            firstGate.complete(Result.success(PlaybackCommandResponse(gateway.roomId, 2L, 1_000L)))
            advanceUntilIdle()

            assertEquals(2, gateway.dispatchedCommands.size)
            val second = gateway.dispatchedCommands[1]
            assertEquals(WatchPartyPlaybackAction.CONTENT_CHANGE, second.action)
            assertEquals(contentB.contentId, second.content?.contentId)
            assertEquals(0L, second.playbackPositionMs) // Old content SEEK(99_000L) NEVER leaked to content B!
            assertEquals(1, controller.maxObservedConcurrentHostCommands())
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 4. CONTENT_CHANGE -> SEEK ordering (preserves content switch + position, rejects old SEEK)
    // -------------------------------------------------------------------------

    @Test
    fun contentChangeThenSeek_preservesContentSwitchWithNewSeekAndRejectsStaleOldContentSeek() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val gateway = QueueTestGateway(WatchPartyAuthUser("host_1", "Host", "h@x.dev"))
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            val contentA = makeDescriptor("movie_a", "Movie A")
            val contentB = makeDescriptor("movie_b", "Movie B")
            controller.createRoom(contentA)
            advanceUntilIdle()

            // Case 1: CONTENT_CHANGE(B) is pending behind an in-flight request
            val holdGate = CompletableDeferred<Result<PlaybackCommandResponse>>()
            gateway.nextGates.addLast(holdGate)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 1_000L, true)
            runCurrent()

            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.CONTENT_CHANGE,
                playbackPositionMs = 0L,
                isPlaying = true,
                content = contentB,
                sourceContentId = contentB.contentId
            )
            // Stale SEEK from OLD content A arrives -> MUST be ignored!
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.SEEK,
                playbackPositionMs = 88_000L,
                isPlaying = false,
                sourceContentId = contentA.contentId
            )
            assertEquals(0L, controller.pendingHostCommandSnapshot()?.playbackPositionMs)
            assertTrue(controller.pendingHostCommandSnapshot()?.isPlaying == true)

            // Valid SEEK on NEW content B arrives -> merges while preserving action=CONTENT_CHANGE and contentB!
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.SEEK,
                playbackPositionMs = 33_000L,
                isPlaying = false,
                sourceContentId = contentB.contentId
            )
            val merged = controller.pendingHostCommandSnapshot()
            assertNotNull(merged)
            assertEquals(WatchPartyPlaybackAction.CONTENT_CHANGE, merged!!.action)
            assertEquals(contentB.contentId, merged.content?.contentId)
            assertEquals(33_000L, merged.playbackPositionMs)
            assertFalse(merged.isPlaying)

            holdGate.complete(Result.success(PlaybackCommandResponse(gateway.roomId, 2L, 1_000L)))
            advanceUntilIdle()

            assertEquals(2, gateway.dispatchedCommands.size)
            assertEquals(WatchPartyPlaybackAction.CONTENT_CHANGE, gateway.dispatchedCommands[1].action)
            assertEquals(contentB.contentId, gateway.dispatchedCommands[1].content?.contentId)
            assertEquals(33_000L, gateway.dispatchedCommands[1].playbackPositionMs)
            assertFalse(gateway.dispatchedCommands[1].isPlaying)

            // Case 2: CONTENT_CHANGE(A) is IN-FLIGHT when SEEK(A, 50s) arrives -> runs sequentially AFTER
            advanceTimeBy(1_000L)
            val switchGate = CompletableDeferred<Result<PlaybackCommandResponse>>()
            gateway.nextGates.addLast(switchGate)
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.CONTENT_CHANGE,
                playbackPositionMs = 0L,
                isPlaying = true,
                content = contentA,
                sourceContentId = contentA.contentId
            )
            runCurrent()
            // Old-content B seek while switching to A is rejected
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.SEEK,
                playbackPositionMs = 77_000L,
                isPlaying = true,
                sourceContentId = contentB.contentId
            )
            assertFalse(controller.hasPendingHostCommand())
            // New-content A seek queues and runs after switch completes
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.SEEK,
                playbackPositionMs = 50_000L,
                isPlaying = true,
                sourceContentId = contentA.contentId
            )
            assertTrue(controller.hasPendingHostCommand())

            switchGate.complete(Result.success(PlaybackCommandResponse(gateway.roomId, 4L, 2_000L)))
            advanceUntilIdle()

            assertEquals(4, gateway.dispatchedCommands.size)
            assertEquals(WatchPartyPlaybackAction.CONTENT_CHANGE, gateway.dispatchedCommands[2].action)
            assertEquals(WatchPartyPlaybackAction.SEEK, gateway.dispatchedCommands[3].action)
            assertEquals(50_000L, gateway.dispatchedCommands[3].playbackPositionMs)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 5. Latest user command preserved under rapid burst (bounded O(1) queue)
    // -------------------------------------------------------------------------

    @Test
    fun rapidBurstOfTwentyCommands_staysBoundedAndPreservesFinalUserIntent() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val gateway = QueueTestGateway(WatchPartyAuthUser("host_1", "Host", "h@x.dev"))
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            controller.createRoom(makeDescriptor("movie_a", "Movie A"))
            advanceUntilIdle()

            val firstGate = CompletableDeferred<Result<PlaybackCommandResponse>>()
            gateway.nextGates.addLast(firstGate)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.SEEK, 1_000L, true)
            runCurrent()

            // Fire 20 rapid commands while #1 is in-flight -> collapses into 1 bounded slot
            for (i in 1..19) {
                controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.SEEK, i * 2_000L, true)
            }
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PAUSE, 99_500L, false)

            firstGate.complete(Result.success(PlaybackCommandResponse(gateway.roomId, 2L, 1_000L)))
            advanceUntilIdle()

            // Only 2 HTTP calls total (first + final merged intent), NEVER 21!
            assertEquals(2, gateway.dispatchedCommands.size)
            val last = gateway.dispatchedCommands.last()
            assertEquals(WatchPartyPlaybackAction.PAUSE, last.action)
            assertEquals(99_500L, last.playbackPositionMs)
            assertFalse(last.isPlaying)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 6. Minimum 550ms monotonic HTTP spacing (including CONTENT_CHANGE)
    // -------------------------------------------------------------------------

    @Test
    fun rapidSequentialClicks_enforces550msMinimumMonotonicSpacingIncludingContentChange() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val gateway = QueueTestGateway(
                initialUser = WatchPartyAuthUser("host_1", "Host", "h@x.dev"),
                monotonicClockMs = { testScheduler.currentTime }
            )
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            val contentA = makeDescriptor("ch_a", "Channel A")
            val contentB = makeDescriptor("ch_b", "Channel B")
            controller.createRoom(contentA)
            advanceUntilIdle()

            // Click 1 at t=0
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 1_000L, true)
            runCurrent()
            assertEquals(1, gateway.attemptTimestampsMonoMs.size)

            // Click 2 (CONTENT_CHANGE) at t=100ms -> MUST wait until t>=550ms (does NOT bypass rate-limit!)
            advanceTimeBy(100L)
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.CONTENT_CHANGE,
                playbackPositionMs = 0L,
                isPlaying = true,
                content = contentB
            )
            runCurrent()
            assertEquals(1, gateway.attemptTimestampsMonoMs.size)

            advanceTimeBy(449L) // t=549ms -> still blocked
            runCurrent()
            assertEquals(1, gateway.attemptTimestampsMonoMs.size)

            advanceTimeBy(1L) // t=550ms -> dispatches!
            runCurrent()
            assertEquals(2, gateway.attemptTimestampsMonoMs.size)
            assertTrue(
                gateway.attemptTimestampsMonoMs[1] - gateway.attemptTimestampsMonoMs[0] >=
                    WatchPartyConfig.MIN_HTTP_PLAYBACK_COMMAND_INTERVAL_MS
            )

            // Click 3 at t=650ms -> must wait until t>=1100ms
            advanceTimeBy(100L)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PAUSE, 2_000L, false)
            advanceUntilIdle()

            assertEquals(3, gateway.attemptTimestampsMonoMs.size)
            assertTrue(
                gateway.attemptTimestampsMonoMs[2] - gateway.attemptTimestampsMonoMs[1] >=
                    WatchPartyConfig.MIN_HTTP_PLAYBACK_COMMAND_INTERVAL_MS
            )
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 7. Sliding 15-second window cap (max 28 HTTP commands per 15s)
    // -------------------------------------------------------------------------

    @Test
    fun sliding15SecondWindow_capsAt28HttpCommandsAndResumesAfterWindowRolls() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            // Use a 400ms spacing override strictly to prove the 15s sliding window cap of 28 independently
            val customRateLimiter = WatchPartyHostCommandRateLimiter(
                minIntervalMs = 400L,
                windowMs = WatchPartyConfig.PLAYBACK_COMMAND_RATE_WINDOW_MS,
                maxRequestsPerWindow = WatchPartyConfig.MAX_HTTP_PLAYBACK_COMMANDS_PER_15SEC
            )
            val gateway = QueueTestGateway(
                initialUser = WatchPartyAuthUser("host_1", "Host", "h@x.dev"),
                monotonicClockMs = { testScheduler.currentTime }
            )
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime },
                commandRateLimiter = customRateLimiter
            )
            controller.createRoom(makeDescriptor("movie_a", "Movie A"))
            advanceUntilIdle()

            // Issue 32 commands spaced every 450ms -> first 28 fit within 15s, 29th MUST wait until t >= t0 + 15_000ms
            for (i in 1..32) {
                controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.SEEK, i * 1_000L, true)
                advanceTimeBy(450L)
                runCurrent()
            }
            advanceUntilIdle()

            // Verify NO 15-second sliding window ever contains > 28 real wire HTTP attempts!
            val times = gateway.attemptTimestampsMonoMs
            assertTrue("Expected at least 29 total sends", times.size >= 29)
            for (i in times.indices) {
                val windowStart = times[i]
                val countInWindow = times.count { ts -> ts >= windowStart && ts < windowStart + 15_000L }
                assertTrue(
                    "Sliding 15s window starting at $windowStart had $countInWindow attempts (>28)",
                    countInWindow <= WatchPartyConfig.MAX_HTTP_PLAYBACK_COMMANDS_PER_15SEC
                )
            }
            // Final command (32_000ms) was NEVER silently dropped
            assertEquals(32_000L, gateway.dispatchedCommands.last().playbackPositionMs)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 8. Auth / App Check automatic retries counted in real HTTP request budget
    // -------------------------------------------------------------------------

    @Test
    fun authAndAppCheckRetries_areCountedInRealHttpSlidingWindowBudget() = runTest {
        // Part A: Verify WatchPartyApiClient.executeAuthenticatedPost fires onHttpAttempt for every wire call (2 on 401 retry)
        var wireAttempts = 0
        val apiResult = WatchPartyApiClient.executeAuthenticatedPost(
            endpoint = WatchPartyConfig.ENDPOINT_PLAYBACK_COMMAND,
            getAuthToken = { force -> if (force) "fresh" else "stale" },
            getAppCheckToken = { "valid_ac" },
            executeHttp = { idToken, _ ->
                if (idToken == "stale") {
                    WatchPartyHttpResponse(401, """{"error":"INVALID_AUTH_TOKEN"}""")
                } else {
                    WatchPartyHttpResponse(200, """{"roomId":"r1","commandSequence":2,"serverTimestamp":100}""")
                }
            },
            parseSuccess = { it },
            onHttpAttempt = { wireAttempts += 1 }
        )
        assertTrue(apiResult.isSuccess)
        assertEquals(2, wireAttempts)

        // Part B: Verify WatchPartySessionController counts 2 wire attempts per Auth/AppCheck retry toward the 28/15s budget
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val rateLimiter = WatchPartyHostCommandRateLimiter(
                minIntervalMs = 550L,
                windowMs = 15_000L,
                maxRequestsPerWindow = 4 // small budget to prove 2x retry exhausts budget after 2 logical commands
            )
            val gateway = QueueTestGateway(
                initialUser = WatchPartyAuthUser("host_1", "Host", "h@x.dev"),
                monotonicClockMs = { testScheduler.currentTime }
            )
            gateway.simulatedHttpAttemptsPerCall = 2 // Each logical command triggers 1 Auth/AppCheck retry = 2 wire HTTP calls
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime },
                commandRateLimiter = rateLimiter
            )
            controller.createRoom(makeDescriptor("movie_a", "Movie A"))
            advanceUntilIdle()

            // Logical command #1 -> consumes 2 wire attempts
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 1_000L, true)
            runCurrent()
            assertEquals(2, controller.recentHostHttpAttemptCount())

            // Logical command #2 after 600ms -> consumes 2 more wire attempts -> budget reaches 4/4!
            advanceTimeBy(600L)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PAUSE, 2_000L, false)
            runCurrent()
            assertEquals(4, controller.recentHostHttpAttemptCount())

            // Logical command #3 after 600ms -> MUST be delayed until 15_000ms window rolls (NOT sent at 1_200ms!)
            advanceTimeBy(600L)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 3_000L, true)
            runCurrent()
            assertEquals(2, gateway.dispatchedCommands.size)
            assertTrue(controller.hasPendingHostCommand())

            advanceUntilIdle()
            assertEquals(3, gateway.dispatchedCommands.size)
            assertTrue(
                "3rd command must wait for 15s window expiration after 2x2=4 wire attempts",
                gateway.attemptTimestampsMonoMs[4] - gateway.attemptTimestampsMonoMs[0] >= 15_000L
            )
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 9. 429 RATE_LIMITED: honors Retry-After header/body, delivers latest once, NO retry loop
    // -------------------------------------------------------------------------

    @Test
    fun rateLimited429_honorsRetryAfterHeaderDeliversOnceAndStopsPersistentLoop() = runTest {
        // Verify HTTP Retry-After header parsing in WatchPartyApiClient
        val parsedFromHeader = WatchPartyApiClient.parseServerError(
            httpCode = 429,
            responseBody = """{"error":"RATE_LIMITED"}""",
            retryAfterHeader = "7"
        )
        assertTrue(parsedFromHeader is WatchPartyError.RateLimited)
        assertEquals(7_000L, (parsedFromHeader as WatchPartyError.RateLimited).retryAfterMs)

        val parsedMaxOfHeaderAndJson = WatchPartyApiClient.parseServerError(
            httpCode = 429,
            responseBody = """{"error":"RATE_LIMITED","retryAfterMs":3000}""",
            retryAfterHeader = "6"
        )
        assertEquals(6_000L, (parsedMaxOfHeaderAndJson as WatchPartyError.RateLimited).retryAfterMs)

        // Subcase A: Transient 429 with retryAfterMs=3000 -> waits 3000ms and delivers last user command ONCE
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val gateway = QueueTestGateway(
                initialUser = WatchPartyAuthUser("host_1", "Host", "h@x.dev"),
                monotonicClockMs = { testScheduler.currentTime }
            )
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            controller.createRoom(makeDescriptor("movie_a", "Movie A"))
            advanceUntilIdle()

            gateway.queuedResults.addLast(Result.failure(WatchPartyError.RateLimited(retryAfterMs = 3_000L)))
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.SEEK, 75_000L, true)
            runCurrent()

            assertEquals(1, gateway.dispatchedCommands.size)
            assertTrue(controller.uiState.value.error is WatchPartyError.RateLimited)
            assertTrue(controller.hasPendingHostCommand())

            // At +2900ms: still respecting Retry-After!
            advanceTimeBy(2_900L)
            runCurrent()
            assertEquals(1, gateway.dispatchedCommands.size)

            // At +3000ms: single controlled retry succeeds and preserves user's 75_000ms seek!
            advanceTimeBy(200L)
            advanceUntilIdle()
            assertEquals(2, gateway.dispatchedCommands.size)
            assertEquals(75_000L, gateway.dispatchedCommands.last().playbackPositionMs)
            assertNull(controller.uiState.value.error)

            // Subcase B: Persistent 429 -> at most 1 retry (2 attempts total), NEVER an infinite loop!
            advanceTimeBy(1_000L)
            gateway.alwaysFailWith = WatchPartyError.RateLimited(retryAfterMs = 2_000L)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PAUSE, 80_000L, false)
            advanceUntilIdle()

            assertEquals(4, gateway.dispatchedCommands.size) // 2 previous + 1 initial + 1 capped retry = 4 total
            assertFalse(controller.hasPendingHostCommand())
            assertFalse(controller.isHostCommandWorkerActive())
            assertTrue(controller.uiState.value.error is WatchPartyError.RateLimited)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 10. Ambiguous timeout & 5xx: NO blind retry, RTDB reconciliation, SyncUncertain + resync
    // -------------------------------------------------------------------------

    @Test
    fun ambiguousTimeoutAnd5xx_neverBlindlyRetriesReconcilesWithRtdbAndSupportsResync() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val gateway = QueueTestGateway(
                initialUser = WatchPartyAuthUser("host_1", "Host", "h@x.dev"),
                monotonicClockMs = { testScheduler.currentTime }
            )
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            val desc = makeDescriptor("movie_a", "Movie A")
            controller.createRoom(desc, initialPositionMs = 10_000L, isPlaying = true)
            advanceUntilIdle()

            // Subcase A: Timeout where RTDB does NOT confirm -> ZERO blind retry, syncUncertain = true
            gateway.queuedResults.addLast(Result.failure(WatchPartyError.NetworkUnavailable))
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PAUSE, 25_000L, false)
            advanceUntilIdle()

            assertEquals(1, gateway.dispatchedCommands.size) // NEVER blindly retried!
            assertFalse(controller.hasPendingHostCommand())
            assertTrue(controller.uiState.value.syncUncertain)
            assertTrue(controller.uiState.value.error is WatchPartyError.SyncUncertain)

            // Late RTDB snapshot confirms server actually applied PAUSE(25_000ms, seq=2) -> auto-reconciles!
            gateway.playbackFlow.value = WatchPartyPlaybackState(
                roomId = gateway.roomId,
                contentId = desc.contentId,
                contentType = desc.contentType,
                playbackPosition = 25_000L,
                isPlaying = false,
                playbackSpeed = 1.0f,
                serverTimestamp = 2_000L,
                liveOffset = 0L,
                commandSequence = 2L,
                hostId = "host_1",
                action = WatchPartyPlaybackAction.PAUSE
            )
            advanceUntilIdle()

            assertFalse(controller.uiState.value.syncUncertain)
            assertNull(controller.uiState.value.error)
            assertEquals(2L, controller.uiState.value.lastAppliedCommandSequence)

            // Subcase B: HTTP 503 where RTDB never advances -> stays SyncUncertain until controlled manual resync
            advanceTimeBy(1_000L)
            gateway.queuedResults.addLast(
                Result.failure(WatchPartyError.ServerError(503, "UNAVAILABLE", "Temporary outage"))
            )
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.SEEK, 60_000L, true)
            advanceUntilIdle()

            assertEquals(2, gateway.dispatchedCommands.size) // Still zero blind retry
            assertTrue(controller.uiState.value.syncUncertain)
            assertTrue(controller.uiState.value.error is WatchPartyError.SyncUncertain)

            val resyncBefore = controller.uiState.value.resyncTriggerCount
            controller.requestManualResync()
            assertFalse(controller.uiState.value.syncUncertain)
            assertNull(controller.uiState.value.error)
            assertEquals(resyncBefore + 1L, controller.uiState.value.resyncTriggerCount)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 11. Room change clears pending commands AND discards delayed responses from old room
    // -------------------------------------------------------------------------

    @Test
    fun roomSwitch_clearsPendingOldCommandsAndDiscardsDelayedOldRoomResponse() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val gateway = QueueTestGateway(WatchPartyAuthUser("host_1", "Host", "h@x.dev"))
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            val desc = makeDescriptor("movie_a", "Movie A")
            gateway.roomId = "room_A"
            gateway.roomCode = "AAAAAA"
            controller.createRoom(desc)
            advanceUntilIdle()

            // Start an in-flight command + queue a pending command in room_A
            val delayedOldRoomGate = CompletableDeferred<Result<PlaybackCommandResponse>>()
            gateway.nextGates.addLast(delayedOldRoomGate)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.SEEK, 15_000L, true)
            runCurrent()
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PAUSE, 20_000L, false)
            assertTrue(controller.hasPendingHostCommand())

            // Create/switch to room_B while room_A command is still in-flight
            gateway.roomId = "room_B"
            gateway.roomCode = "BBBBBB"
            controller.createRoom(desc)
            advanceUntilIdle()

            assertEquals("room_B", controller.uiState.value.activeRoomId)
            assertFalse(controller.hasPendingHostCommand())
            assertEquals(1L, controller.uiState.value.lastAppliedCommandSequence)

            // Delayed room_A HTTP response finally arrives with seq=99 (or failure) -> MUST be discarded!
            delayedOldRoomGate.complete(Result.success(PlaybackCommandResponse("room_A", 99L, 9_000L)))
            advanceUntilIdle()

            assertEquals("room_B", controller.uiState.value.activeRoomId)
            assertEquals(1L, controller.uiState.value.lastAppliedCommandSequence) // NOT corrupted to 99!
            assertEquals(1, gateway.dispatchedCommands.size) // Pending room_A PAUSE was NEVER sent!
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 12. Leaving room / closing room / sign-out cleans queue and worker coroutine
    // -------------------------------------------------------------------------

    @Test
    fun leaveRoomAndSignOut_clearsPendingQueueAndCancelsWorkerCoroutine() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val gateway = QueueTestGateway(WatchPartyAuthUser("host_1", "Host", "h@x.dev"))
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            controller.createRoom(makeDescriptor("movie_a", "Movie A"))
            advanceUntilIdle()

            val inFlightGate = CompletableDeferred<Result<PlaybackCommandResponse>>()
            gateway.nextGates.addLast(inFlightGate)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 5_000L, true)
            runCurrent()
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.SEEK, 40_000L, true)
            assertTrue(controller.hasPendingHostCommand())
            assertTrue(controller.isHostCommandWorkerActive())

            // Leave room -> queue & worker cleared immediately
            controller.leaveRoom()
            advanceUntilIdle()

            assertFalse(controller.uiState.value.isInRoom)
            assertFalse(controller.hasPendingHostCommand())
            assertFalse(controller.isHostCommandWorkerActive())
            assertEquals(1, gateway.dispatchedCommands.size) // Pending SEEK never dispatched

            // Now verify account sign-out mid-room also cleans queue & worker
            gateway.roomId = "room_signout"
            controller.createRoom(makeDescriptor("movie_a", "Movie A"))
            advanceUntilIdle()

            val gate2 = CompletableDeferred<Result<PlaybackCommandResponse>>()
            gateway.nextGates.addLast(gate2)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 5_000L, true)
            runCurrent()
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PAUSE, 9_000L, false)
            assertTrue(controller.hasPendingHostCommand())

            gateway.emitAuthUser(null)
            advanceUntilIdle()

            assertFalse(controller.uiState.value.isInRoom)
            assertFalse(controller.hasPendingHostCommand())
            assertFalse(controller.isHostCommandWorkerActive())
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 13. Premium expiry halts pending host commands immediately
    // -------------------------------------------------------------------------

    @Test
    fun premiumExpiry_haltsPendingHostCommandsViaBothEntitlementSyncAndServerError() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val gateway = QueueTestGateway(WatchPartyAuthUser("host_1", "Host", "h@x.dev"))
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            controller.createRoom(makeDescriptor("movie_a", "Movie A"))
            advanceUntilIdle()

            // Subcase A: Server responds PREMIUM_REQUIRED on command #1 while command #2 is queued
            val gate1 = CompletableDeferred<Result<PlaybackCommandResponse>>()
            gateway.nextGates.addLast(gate1)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 10_000L, true)
            runCurrent()
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.SEEK, 20_000L, true)
            assertTrue(controller.hasPendingHostCommand())

            gate1.complete(Result.failure(WatchPartyError.PremiumRequired))
            advanceUntilIdle()

            assertTrue(controller.uiState.value.hostPremiumExpired)
            assertEquals(WatchPartyError.PremiumRequired, controller.uiState.value.error)
            assertFalse(controller.hasPendingHostCommand())
            assertEquals(1, gateway.dispatchedCommands.size) // Queued SEEK was halted and NEVER sent!

            // Subcase B: Premium renewed, then verified entitlement transitions to false mid-session
            controller.syncVerifiedPremiumStatus(true)
            advanceTimeBy(1_000L)

            val gate2 = CompletableDeferred<Result<PlaybackCommandResponse>>()
            gateway.nextGates.addLast(gate2)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 30_000L, true)
            runCurrent()
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PAUSE, 35_000L, false)
            assertTrue(controller.hasPendingHostCommand())

            controller.syncVerifiedPremiumStatus(false)
            gate2.complete(Result.success(PlaybackCommandResponse(gateway.roomId, 5L, 5_000L)))
            advanceUntilIdle()

            assertTrue(controller.uiState.value.hostPremiumExpired)
            assertFalse(controller.hasPendingHostCommand())
            assertFalse(controller.isHostCommandWorkerActive())
            assertEquals(2, gateway.dispatchedCommands.size) // Queued PAUSE halted!
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 14. Inactive Watch Party preserves normal player behavior untouched
    // -------------------------------------------------------------------------

    @Test
    fun inactiveWatchParty_preservesNormalPlayerControlsWithZeroQueuedCommands() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val gateway = QueueTestGateway(WatchPartyAuthUser("user_1", "User", "u@x.dev"))
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            var guestBlocked = false
            val target = SimpleFakeTarget()
            val coordinator = WatchPartyPlayerCoordinator(
                scope = scope,
                stateProvider = { controller.uiState.value },
                localChannelsProvider = { emptyList() },
                onSendHostCommand = { cmd ->
                    controller.sendHostPlaybackCommand(
                        action = cmd.action,
                        playbackPositionMs = cmd.playbackPositionMs,
                        isPlaying = cmd.isPlaying,
                        playbackSpeed = cmd.playbackSpeed,
                        liveOffsetMs = cmd.liveOffsetMs,
                        content = cmd.content,
                        sourceContentId = cmd.sourceContentId
                    )
                },
                onEvaluateTelemetry = { t, now -> controller.evaluatePlayerTelemetry(t, now) },
                onConsumeDecision = { controller.consumeSyncDecision(it) },
                onOpenLocalChannel = { _, _, _ -> },
                onReportContentUnavailable = {},
                onReportAmbiguousContent = {},
                onReportGuestControlBlocked = { guestBlocked = true }
            )
            coordinator.attachPlayerTarget(target)

            // Normal local player operations while Watch Party is inactive
            assertFalse(coordinator.shouldBlockGuestPlaybackControl())
            assertFalse(coordinator.handleGuestControlAttempt())
            target.pause()
            coordinator.onHostPlayerAction(WatchPartyPlaybackAction.PAUSE, overrideIsPlaying = false)
            target.seekTo(45_000L)
            coordinator.onHostPlayerAction(WatchPartyPlaybackAction.SEEK, overridePositionMs = 45_000L)
            target.play()
            coordinator.onHostPlayerAction(WatchPartyPlaybackAction.PLAY, overrideIsPlaying = true)
            advanceUntilIdle()

            assertFalse(guestBlocked)
            assertEquals(45_000L, target.positionMs)
            assertTrue(target.isPlaying)
            assertEquals(1.0f, target.currentSpeed, 0.001f)
            assertTrue(gateway.dispatchedCommands.isEmpty())
            assertFalse(controller.hasPendingHostCommand())
            assertFalse(controller.isHostCommandWorkerActive())
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // Helpers & Test Doubles
    // -------------------------------------------------------------------------

    private fun makeDescriptor(id: String, title: String): WatchPartyContentDescriptor =
        WatchPartyContentDescriptor(
            contentId = "wp_vod_$id",
            contentType = WatchPartyContentType.VOD,
            title = title,
            normalizedTitle = title.lowercase()
        )

    private class SimpleFakeTarget : WatchPartyPlayerTarget {
        var positionMs: Long = 0L
        var isPlaying: Boolean = true
        var currentSpeed: Float = 1.0f
        override fun readTelemetry(): WatchPartyPlayerTelemetry = WatchPartyPlayerTelemetry(
            positionMs = positionMs,
            durationMs = 300_000L,
            isPlaying = isPlaying,
            isLive = false,
            playbackSpeed = currentSpeed,
            activeContentId = "local_movie"
        )
        override fun isMediaReadyForSeek(): Boolean = true
        override fun play() { isPlaying = true }
        override fun pause() { isPlaying = false }
        override fun seekTo(positionMs: Long) { this.positionMs = positionMs }
        override fun seekToLiveEdge() {}
        override fun setPlaybackSpeed(speed: Float) { currentSpeed = speed }
        override fun getCurrentPlaybackSpeed(): Float = currentSpeed
    }

    private class QueueTestGateway(
        initialUser: WatchPartyAuthUser,
        private val monotonicClockMs: () -> Long = { 0L }
    ) : WatchPartyGateway {
        var roomId: String = "room_q_1"
        var roomCode: String = "Q1W2E3"
        var commandSeq: Long = 1L
        var simulatedHttpAttemptsPerCall: Int = 1
        var alwaysFailWith: WatchPartyError? = null

        val nextGates = ArrayDeque<CompletableDeferred<Result<PlaybackCommandResponse>>>()
        val queuedResults = ArrayDeque<Result<PlaybackCommandResponse>>()
        val dispatchedCommands = mutableListOf<WatchPartyPendingHostCommand>()
        val attemptTimestampsMonoMs = mutableListOf<Long>()

        private val authFlow = MutableStateFlow<WatchPartyAuthUser?>(initialUser)
        val roomFlow = MutableStateFlow<WatchPartyRoom?>(null)
        val playbackFlow = MutableStateFlow<WatchPartyPlaybackState?>(null)

        fun emitAuthUser(user: WatchPartyAuthUser?) {
            authFlow.value = user
        }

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
            val uid = authFlow.value?.uid ?: return Result.failure(WatchPartyError.NotSignedIn)
            commandSeq = 1L
            roomFlow.value = WatchPartyRoom(
                id = roomId,
                roomCode = roomCode,
                hostId = uid,
                status = WatchPartyRoomStatus.ACTIVE.wireValue,
                contentId = content.contentId,
                contentType = content.contentType.wireValue,
                contentTitle = content.title,
                normalizedTitle = content.normalizedTitle,
                participantCount = 1
            )
            playbackFlow.value = WatchPartyPlaybackState(
                roomId = roomId,
                contentId = content.contentId,
                contentType = content.contentType,
                playbackPosition = initialPositionMs,
                isPlaying = isPlaying,
                playbackSpeed = playbackSpeed,
                serverTimestamp = 1_000L,
                liveOffset = liveOffsetMs,
                commandSequence = 1L,
                hostId = uid,
                action = if (isPlaying) WatchPartyPlaybackAction.PLAY else WatchPartyPlaybackAction.PAUSE,
                contentTitle = content.title
            )
            return Result.success(CreateRoomResponse(roomId, roomCode, uid, 1L, 1_000L))
        }

        override suspend fun joinRoom(rawCodeOrLink: String): Result<JoinRoomResponse> =
            Result.failure(WatchPartyError.RoomNotFound)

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
            return sendPlaybackCommandTracked(
                roomId = roomId,
                action = action,
                playbackPositionMs = playbackPositionMs,
                isPlaying = isPlaying,
                playbackSpeed = playbackSpeed,
                liveOffsetMs = liveOffsetMs,
                content = content,
                onHttpAttempt = {}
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
            onHttpAttempt: () -> Unit
        ): Result<PlaybackCommandResponse> {
            dispatchedCommands += WatchPartyPendingHostCommand(
                roomId = roomId,
                action = action,
                playbackPositionMs = playbackPositionMs,
                isPlaying = isPlaying,
                playbackSpeed = playbackSpeed,
                liveOffsetMs = liveOffsetMs,
                content = content
            )
            repeat(simulatedHttpAttemptsPerCall.coerceAtLeast(1)) {
                attemptTimestampsMonoMs += monotonicClockMs()
                onHttpAttempt()
            }

            if (nextGates.isNotEmpty()) {
                return nextGates.removeFirst().await()
            }
            alwaysFailWith?.let { return Result.failure(it) }
            if (queuedResults.isNotEmpty()) {
                return queuedResults.removeFirst()
            }

            commandSeq += 1L
            return Result.success(
                PlaybackCommandResponse(
                    roomId = roomId,
                    commandSequence = commandSeq,
                    serverTimestamp = 1_000L + commandSeq,
                    httpAttempts = simulatedHttpAttemptsPerCall
                )
            )
        }

        override suspend fun sendMessage(roomId: String, rawText: String): Result<SendMessageResponse> =
            Result.success(SendMessageResponse("m1", 1_000L))

        override fun observeRoom(uid: String, roomId: String): Flow<WatchPartyRoom?> = roomFlow
        override fun observeParticipants(uid: String, roomId: String): Flow<List<WatchPartyParticipant>> =
            MutableStateFlow(emptyList())
        override fun observeMessages(uid: String, roomId: String): Flow<List<WatchPartyChatMessage>> =
            MutableStateFlow(emptyList())
        override fun observePlaybackState(roomId: String): Flow<WatchPartyPlaybackState?> = playbackFlow
        override fun observeLatestSyncEvent(roomId: String): Flow<WatchPartySyncEvent?> = MutableStateFlow(null)
        override fun observePresence(roomId: String): Flow<Map<String, WatchPartyPresenceEntry>> =
            MutableStateFlow(emptyMap())
        override fun observeServerTimeOffsetMs(): Flow<Long> = MutableStateFlow(0L)
        override fun attachSelfPresence(roomId: String, uid: String): Flow<WatchPartyConnectionState> =
            MutableStateFlow(WatchPartyConnectionState.CONNECTED)
        override suspend fun detachSelfPresence(roomId: String, uid: String) {}
    }
}
