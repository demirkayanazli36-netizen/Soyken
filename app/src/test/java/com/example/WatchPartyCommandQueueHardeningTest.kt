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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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
        // Part A: Verify WatchPartyApiClient.executeAuthenticatedPost calls awaitHttpPermit for every wire call (2 on 401 retry)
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
            awaitHttpPermit = {
                wireAttempts += 1
                true
            }
        )
        assertTrue(apiResult.isSuccess)
        assertEquals(2, wireAttempts)

        // Part B: Verify WatchPartySessionController counts 2 wire attempts per Auth/AppCheck retry toward the budget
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

            // Logical command #1 -> consumes 2 wire attempts spaced by >=550ms
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 1_000L, true)
            advanceTimeBy(600L)
            runCurrent()
            assertEquals(2, controller.recentHostHttpAttemptCount())

            // Logical command #2 after 600ms -> consumes 2 more wire attempts -> budget reaches 4/4!
            advanceTimeBy(600L)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PAUSE, 2_000L, false)
            advanceTimeBy(600L)
            runCurrent()
            assertEquals(4, controller.recentHostHttpAttemptCount())

            // Logical command #3 after 600ms -> MUST be delayed until 15_000ms window rolls!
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

    // =========================================================================
    // FINAL ANDROID SOURCE CODE CORRECTIONS — 11 REAL-MECHANISM REGRESSION TESTS
    // =========================================================================

    // -------------------------------------------------------------------------
    // 15. HTTP 401 retry MUST wait at least 550 ms before 2nd real HTTP attempt
    // -------------------------------------------------------------------------

    @Test
    fun auth401Retry_waitsMinimum550msBeforeSecondRealHttpAttempt() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val wireTimestamps = mutableListOf<Long>()
            val gateway = QueueTestGateway(
                initialUser = WatchPartyAuthUser("host_1", "Host", "h@x.dev"),
                monotonicClockMs = { testScheduler.currentTime }
            )
            gateway.customTrackedExecutor = { cmd, awaitPermit ->
                WatchPartyApiClient.executeAuthenticatedPost(
                    endpoint = WatchPartyConfig.ENDPOINT_PLAYBACK_COMMAND,
                    getAuthToken = { force -> if (force) "fresh_tok" else "stale_tok" },
                    getAppCheckToken = { "valid_ac" },
                    executeHttp = { idToken, _ ->
                        wireTimestamps += testScheduler.currentTime
                        if (idToken == "stale_tok") {
                            WatchPartyHttpResponse(401, """{"error":"INVALID_AUTH_TOKEN"}""")
                        } else {
                            WatchPartyHttpResponse(
                                200,
                                """{"roomId":"${cmd.roomId}","commandSequence":2,"serverTimestamp":2000}"""
                            )
                        }
                    },
                    parseSuccess = { PlaybackCommandResponse(cmd.roomId, 2L, 2_000L, httpAttempts = 2) },
                    awaitHttpPermit = awaitPermit
                )
            }
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            controller.createRoom(makeDescriptor("movie_a", "Movie A"))
            advanceUntilIdle()

            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 10_000L, true)
            runCurrent()
            // Initial attempt ran at t=0; 401 retry MUST still be waiting for 550ms permit!
            assertEquals(1, wireTimestamps.size)

            advanceTimeBy(549L)
            runCurrent()
            assertEquals(1, wireTimestamps.size)

            advanceTimeBy(1L)
            advanceUntilIdle()
            assertEquals(2, wireTimestamps.size)
            assertTrue(
                "401 retry must wait >= 550ms (actual delta=${wireTimestamps[1] - wireTimestamps[0]}ms)",
                wireTimestamps[1] - wireTimestamps[0] >= WatchPartyConfig.MIN_HTTP_PLAYBACK_COMMAND_INTERVAL_MS
            )
            assertEquals(2L, controller.uiState.value.lastAppliedCommandSequence)
            assertNull(controller.uiState.value.error)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 16. With 27 requests already sent, initial + 401 retry NEVER exceeds 28 / 15s
    // -------------------------------------------------------------------------

    @Test
    fun twentySevenPriorRequests_initialPlus401RetryNeverExceeds28In15SecondWindow() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val rateLimiter = WatchPartyHostCommandRateLimiter(
                minIntervalMs = WatchPartyConfig.MIN_HTTP_PLAYBACK_COMMAND_INTERVAL_MS,
                windowMs = WatchPartyConfig.PLAYBACK_COMMAND_RATE_WINDOW_MS,
                maxRequestsPerWindow = WatchPartyConfig.MAX_HTTP_PLAYBACK_COMMANDS_PER_15SEC
            )
            val wireTimestamps = mutableListOf<Long>()
            // Pre-populate 27 wire attempts within [1_000ms .. 14_000ms] (all inside active 15s window)
            val roomId = "room_27cap"
            rateLimiter.bindRoom(roomId)
            for (i in 0 until 27) {
                val ts = 1_000L + (i * 500L) // last = 14_000ms
                rateLimiter.recordHttpAttempt(ts)
                wireTimestamps += ts
            }
            // Advance virtual clock to 14_550ms (550ms after 27th attempt, still 1_450ms before 1st expires at 16_000ms)
            advanceTimeBy(14_550L)

            val gateway = QueueTestGateway(
                initialUser = WatchPartyAuthUser("host_1", "Host", "h@x.dev"),
                monotonicClockMs = { testScheduler.currentTime }
            )
            gateway.roomId = roomId
            gateway.customTrackedExecutor = { cmd, awaitPermit ->
                WatchPartyApiClient.executeAuthenticatedPost(
                    endpoint = WatchPartyConfig.ENDPOINT_PLAYBACK_COMMAND,
                    getAuthToken = { "valid_auth" },
                    getAppCheckToken = { force -> if (force) "fresh_ac" else "stale_ac" },
                    executeHttp = { _, appCheckToken ->
                        wireTimestamps += testScheduler.currentTime
                        if (appCheckToken == "stale_ac") {
                            WatchPartyHttpResponse(401, """{"error":"INVALID_APP_CHECK_TOKEN"}""")
                        } else {
                            WatchPartyHttpResponse(
                                200,
                                """{"roomId":"${cmd.roomId}","commandSequence":28,"serverTimestamp":16000}"""
                            )
                        }
                    },
                    parseSuccess = { PlaybackCommandResponse(cmd.roomId, 28L, 16_000L, httpAttempts = 2) },
                    awaitHttpPermit = awaitPermit
                )
            }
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

            // Logical command #28 -> 1st wire attempt takes slot #28 at t=14_550ms and gets 401
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.SEEK, 28_000L, true)
            runCurrent()
            assertEquals(28, wireTimestamps.size)
            assertEquals(14_550L, wireTimestamps.last())

            // Even after 550ms (at t=15_100ms), retry MUST stay blocked by 28/15s sliding window cap until t=16_000ms!
            advanceTimeBy(1_449L) // t=15_999ms
            runCurrent()
            assertEquals(28, wireTimestamps.size)

            // At t=16_000ms (15_000ms after oldest attempt at t=1_000ms), retry is permitted!
            advanceTimeBy(1L)
            advanceUntilIdle()
            assertEquals(29, wireTimestamps.size)
            assertEquals(16_000L, wireTimestamps.last())

            // Strictly verify NO 15-second sliding window ever contains > 28 real wire HTTP attempts!
            for (i in wireTimestamps.indices) {
                val start = wireTimestamps[i]
                val countInWindow = wireTimestamps.count { ts -> ts >= start && ts < start + 15_000L }
                assertTrue(
                    "Window starting at $start exceeded 28 requests (count=$countInWindow)",
                    countInWindow <= 28
                )
            }
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 17. Room switch during rate-limit wait aborts old command without HTTP or fake attempt
    // -------------------------------------------------------------------------

    @Test
    fun roomSwitchDuringRateLimitWait_abortsWaitingCommandWithoutSendingHttpOrFakeAttempt() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val httpSentRooms = mutableListOf<String>()
            val gateway = QueueTestGateway(
                initialUser = WatchPartyAuthUser("host_1", "Host", "h@x.dev"),
                monotonicClockMs = { testScheduler.currentTime }
            )
            gateway.roomId = "room_A"
            gateway.customTrackedExecutor = { cmd, awaitPermit ->
                WatchPartyApiClient.executeAuthenticatedPost(
                    endpoint = WatchPartyConfig.ENDPOINT_PLAYBACK_COMMAND,
                    getAuthToken = { "tok" },
                    getAppCheckToken = { "ac" },
                    executeHttp = { _, _ ->
                        httpSentRooms += cmd.roomId
                        WatchPartyHttpResponse(
                            200,
                            """{"roomId":"${cmd.roomId}","commandSequence":2,"serverTimestamp":2000}"""
                        )
                    },
                    parseSuccess = { PlaybackCommandResponse(cmd.roomId, 2L, 2_000L) },
                    awaitHttpPermit = awaitPermit
                )
            }
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            val desc = makeDescriptor("movie_a", "Movie A")
            controller.createRoom(desc)
            advanceUntilIdle()

            // Send #1 in room_A (succeeds at t=0)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 5_000L, true)
            runCurrent()
            assertEquals(listOf("room_A"), httpSentRooms)

            // Queue #2 in room_A -> suspended in 550ms rate-limit wait
            advanceTimeBy(100L)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PAUSE, 9_000L, false)
            runCurrent()
            assertEquals(1, httpSentRooms.size)

            // Switch to room_B mid-wait (t=200ms < 550ms)
            advanceTimeBy(100L)
            gateway.roomId = "room_B"
            gateway.roomCode = "BBBBBB"
            controller.createRoom(desc)
            advanceUntilIdle()

            // Waiting room_A command MUST NOT send HTTP and MUST NOT record a fake attempt in room_B!
            assertEquals(listOf("room_A"), httpSentRooms)
            assertEquals("room_B", controller.uiState.value.activeRoomId)
            assertFalse(controller.hasPendingHostCommand())
            assertEquals(0, controller.recentHostHttpAttemptCount())

            // Sending first command in room_B works immediately without false penalty
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 1_000L, true)
            runCurrent()
            assertEquals(listOf("room_A", "room_B"), httpSentRooms)
            assertEquals(1, controller.recentHostHttpAttemptCount())
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 18. Coroutine cancellation during token refresh aborts retry cleanly
    // -------------------------------------------------------------------------

    @Test
    fun coroutineCancelDuringTokenRefresh_abortsRetryWithoutHttpCallOrFalseNetworkError() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val tokenRefreshStarted = CompletableDeferred<Unit>()
            val tokenRefreshHold = CompletableDeferred<String?>()
            var httpCalls = 0
            val gateway = QueueTestGateway(
                initialUser = WatchPartyAuthUser("host_1", "Host", "h@x.dev"),
                monotonicClockMs = { testScheduler.currentTime }
            )
            gateway.customTrackedExecutor = { cmd, awaitPermit ->
                WatchPartyApiClient.executeAuthenticatedPost(
                    endpoint = WatchPartyConfig.ENDPOINT_PLAYBACK_COMMAND,
                    getAuthToken = { force ->
                        if (!force) {
                            "stale_tok"
                        } else {
                            tokenRefreshStarted.complete(Unit)
                            tokenRefreshHold.await()
                        }
                    },
                    getAppCheckToken = { "valid_ac" },
                    executeHttp = { _, _ ->
                        httpCalls += 1
                        WatchPartyHttpResponse(401, """{"error":"INVALID_AUTH_TOKEN"}""")
                    },
                    parseSuccess = { PlaybackCommandResponse(cmd.roomId, 2L, 2_000L) },
                    awaitHttpPermit = awaitPermit
                )
            }
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            controller.createRoom(makeDescriptor("movie_a", "Movie A"))
            advanceUntilIdle()

            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 10_000L, true)
            runCurrent()
            assertTrue(tokenRefreshStarted.isCompleted)
            assertEquals(1, httpCalls)
            assertEquals(1, controller.recentHostHttpAttemptCount())

            // Cancel mid-token-refresh by leaving room
            controller.leaveRoom()
            advanceUntilIdle()

            // No 2nd HTTP attempt, no fake budget deduction, no false NetworkUnavailable!
            assertEquals(1, httpCalls)
            assertEquals(1, controller.recentHostHttpAttemptCount())
            assertFalse(controller.isHostCommandWorkerActive())
            assertNull(controller.uiState.value.error)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 19. Fast content switch: B CONTENT_CHANGE in-flight -> C CONTENT_CHANGE -> C PAUSE
    // -------------------------------------------------------------------------

    @Test
    fun fastContentSwitch_bInFlightThenCPendingThenCPause_preservesCAndPausedState() = runTest {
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
            val contentC = makeDescriptor("ch_c", "Channel C")
            controller.createRoom(contentA)
            advanceUntilIdle()

            val bGate = CompletableDeferred<Result<PlaybackCommandResponse>>()
            gateway.nextGates.addLast(bGate)

            // 1) B CONTENT_CHANGE is in-flight
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.CONTENT_CHANGE,
                playbackPositionMs = 0L,
                isPlaying = true,
                content = contentB,
                sourceContentId = contentB.contentId
            )
            runCurrent()
            assertEquals(1, gateway.dispatchedCommands.size)
            assertEquals(contentB.contentId, controller.inFlightHostCommandSnapshot()?.content?.contentId)

            // 2) While B is in-flight, host switches to C
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.CONTENT_CHANGE,
                playbackPositionMs = 0L,
                isPlaying = true,
                content = contentC,
                sourceContentId = contentC.contentId
            )
            // 3) Host pauses on C before B's HTTP returns -> MUST merge into pending C, NOT be rejected against B!
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.PAUSE,
                playbackPositionMs = 12_000L,
                isPlaying = false,
                sourceContentId = contentC.contentId
            )

            val pending = controller.pendingHostCommandSnapshot()
            assertNotNull(pending)
            assertEquals(WatchPartyPlaybackAction.CONTENT_CHANGE, pending!!.action)
            assertEquals(contentC.contentId, pending.content?.contentId)
            assertEquals(12_000L, pending.playbackPositionMs)
            assertFalse(pending.isPlaying)

            // Release B -> merged C (paused at 12_000ms) dispatches next in strict single-flight order
            bGate.complete(Result.success(PlaybackCommandResponse(gateway.roomId, 2L, 1_000L)))
            advanceUntilIdle()

            assertEquals(2, gateway.dispatchedCommands.size)
            val sentC = gateway.dispatchedCommands[1]
            assertEquals(WatchPartyPlaybackAction.CONTENT_CHANGE, sentC.action)
            assertEquals(contentC.contentId, sentC.content?.contentId)
            assertEquals(12_000L, sentC.playbackPositionMs)
            assertFalse(sentC.isPlaying)
            assertEquals(1, controller.maxObservedConcurrentHostCommands())
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 20. Fast content switch: B CONTENT_CHANGE in-flight -> C CONTENT_CHANGE -> C SEEK
    // -------------------------------------------------------------------------

    @Test
    fun fastContentSwitch_bInFlightThenCPendingThenCSeek_preservesCAndSeekPosition() = runTest {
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
            val contentC = makeDescriptor("ch_c", "Channel C")
            controller.createRoom(contentA)
            advanceUntilIdle()

            val bGate = CompletableDeferred<Result<PlaybackCommandResponse>>()
            gateway.nextGates.addLast(bGate)

            // 1) B CONTENT_CHANGE is in-flight
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.CONTENT_CHANGE,
                playbackPositionMs = 0L,
                isPlaying = true,
                content = contentB,
                sourceContentId = contentB.contentId
            )
            runCurrent()

            // 2) C CONTENT_CHANGE queued while B is in-flight
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.CONTENT_CHANGE,
                playbackPositionMs = 0L,
                isPlaying = true,
                content = contentC,
                sourceContentId = contentC.contentId
            )
            // 3) C SEEK(45_000ms) -> MUST merge with pending C!
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.SEEK,
                playbackPositionMs = 45_000L,
                isPlaying = true,
                sourceContentId = contentC.contentId
            )

            val pending = controller.pendingHostCommandSnapshot()
            assertNotNull(pending)
            assertEquals(WatchPartyPlaybackAction.CONTENT_CHANGE, pending!!.action)
            assertEquals(contentC.contentId, pending.content?.contentId)
            assertEquals(45_000L, pending.playbackPositionMs)
            assertTrue(pending.isPlaying)

            bGate.complete(Result.success(PlaybackCommandResponse(gateway.roomId, 2L, 1_000L)))
            advanceUntilIdle()

            assertEquals(2, gateway.dispatchedCommands.size)
            val sentC = gateway.dispatchedCommands[1]
            assertEquals(WatchPartyPlaybackAction.CONTENT_CHANGE, sentC.action)
            assertEquals(contentC.contentId, sentC.content?.contentId)
            assertEquals(45_000L, sentC.playbackPositionMs)
            assertTrue(sentC.isPlaying)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 21. Stale B command MUST NEVER apply to pending C content
    // -------------------------------------------------------------------------

    @Test
    fun fastContentSwitch_staleBCommandsAreRejectedAndNeverMutatePendingCContent() = runTest {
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
            val contentC = makeDescriptor("ch_c", "Channel C")
            controller.createRoom(contentA)
            advanceUntilIdle()

            val bGate = CompletableDeferred<Result<PlaybackCommandResponse>>()
            gateway.nextGates.addLast(bGate)

            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.CONTENT_CHANGE,
                playbackPositionMs = 0L,
                isPlaying = true,
                content = contentB,
                sourceContentId = contentB.contentId
            )
            runCurrent()

            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.CONTENT_CHANGE,
                playbackPositionMs = 5_000L,
                isPlaying = true,
                content = contentC,
                sourceContentId = contentC.contentId
            )

            // Delayed stale SEEK and PAUSE from old content B -> MUST be ignored!
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.SEEK,
                playbackPositionMs = 99_000L,
                isPlaying = true,
                sourceContentId = contentB.contentId
            )
            controller.sendHostPlaybackCommand(
                action = WatchPartyPlaybackAction.PAUSE,
                playbackPositionMs = 99_500L,
                isPlaying = false,
                sourceContentId = contentB.contentId
            )

            val pending = controller.pendingHostCommandSnapshot()
            assertNotNull(pending)
            assertEquals(contentC.contentId, pending!!.content?.contentId)
            assertEquals(5_000L, pending.playbackPositionMs)
            assertTrue(pending.isPlaying)

            bGate.complete(Result.success(PlaybackCommandResponse(gateway.roomId, 2L, 1_000L)))
            advanceUntilIdle()

            val sentC = gateway.dispatchedCommands[1]
            assertEquals(contentC.contentId, sentC.content?.contentId)
            assertEquals(5_000L, sentC.playbackPositionMs)
            assertTrue(sentC.isPlaying)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 22. Coroutine cancellation invokes real OkHttp Call.cancel() & preserves CancellationException
    // -------------------------------------------------------------------------

    @Test
    fun coroutineCancellation_invokesOkHttpCallCancelAndDoesNotMapToNetworkError() = runTest {
        val fakeCall = TrackableOkHttpCall()
        var caughtCancellation = false
        var returnedResult: Result<String>? = null

        val job = launch {
            try {
                returnedResult = WatchPartyApiClient.executeAuthenticatedPost(
                    endpoint = WatchPartyConfig.ENDPOINT_PLAYBACK_COMMAND,
                    getAuthToken = { "valid_auth" },
                    getAppCheckToken = { "valid_ac" },
                    executeHttp = { _, _ -> WatchPartyApiClient.executeCancellableCall(fakeCall) },
                    parseSuccess = { it }
                )
            } catch (_: CancellationException) {
                caughtCancellation = true
            }
        }

        runCurrent()
        assertTrue("Call should be enqueued before cancel", fakeCall.enqueued.get())
        assertFalse(fakeCall.isCanceled())

        job.cancel()
        advanceUntilIdle()

        assertTrue("OkHttp Call.cancel() MUST be called on coroutine cancellation", fakeCall.isCanceled())
        assertEquals(1, fakeCall.cancelCount.get())
        assertTrue("CancellationException MUST propagate instead of mapping to NetworkUnavailable", caughtCancellation)
        assertNull(returnedResult)
    }

    // -------------------------------------------------------------------------
    // 23. Old worker unwinding never corrupts new worker state & blocks same-room parallelism
    // -------------------------------------------------------------------------

    @Test
    fun oldWorkerTeardown_neverCorruptsNewWorkerStateAndBlocksSameRoomParallelDispatch() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            // Part A: Room A old worker finishes NonCancellable teardown AFTER Room B worker is in-flight
            val oldRoomTeardownRelease = CompletableDeferred<Unit>()
            val newRoomGate = CompletableDeferred<Result<PlaybackCommandResponse>>()
            val gateway = QueueTestGateway(
                initialUser = WatchPartyAuthUser("host_1", "Host", "h@x.dev"),
                monotonicClockMs = { testScheduler.currentTime }
            )
            gateway.roomId = "room_A"
            gateway.customTrackedExecutor = { cmd, awaitPermit ->
                if (!awaitPermit()) throw CancellationException("aborted")
                if (cmd.roomId == "room_A") {
                    try {
                        CompletableDeferred<Unit>().await()
                        Result.success(PlaybackCommandResponse("room_A", 2L, 1_000L))
                    } finally {
                        withContext(NonCancellable) {
                            oldRoomTeardownRelease.await()
                        }
                    }
                } else {
                    newRoomGate.await()
                }
            }
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
            val desc = makeDescriptor("movie_a", "Movie A")
            controller.createRoom(desc)
            advanceUntilIdle()

            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 1_000L, true)
            runCurrent()
            assertEquals(1, controller.inFlightHostCommandCount())

            // Switch to room_B -> cancels room_A worker, which stays suspended in teardown
            gateway.roomId = "room_B"
            gateway.roomCode = "BBBBBB"
            controller.createRoom(desc)
            advanceUntilIdle()

            // Start room_B command -> room_B worker is now in-flight
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PAUSE, 2_000L, false)
            runCurrent()
            assertEquals(1, controller.inFlightHostCommandCount())
            assertEquals("room_B", controller.inFlightHostCommandSnapshot()?.roomId)
            assertTrue(controller.isHostCommandWorkerActive())

            // Now let old room_A worker finish its finally block -> MUST NOT wipe room_B's inFlightCommand or counter!
            oldRoomTeardownRelease.complete(Unit)
            runCurrent()
            assertEquals(1, controller.inFlightHostCommandCount())
            assertEquals("room_B", controller.inFlightHostCommandSnapshot()?.roomId)
            assertTrue(controller.isHostCommandWorkerActive())

            newRoomGate.complete(Result.success(PlaybackCommandResponse("room_B", 3L, 3_000L)))
            advanceUntilIdle()
            assertEquals(0, controller.inFlightHostCommandCount())
            assertEquals(3L, controller.uiState.value.lastAppliedCommandSequence)

            // Part B: Same room cancel + re-enqueue MUST wait for old HTTP call termination (no same-room parallelism)
            val sameRoomRelease1 = CompletableDeferred<Unit>()
            var call2Started = false
            var sameRoomCallNumber = 0
            gateway.roomId = "room_same"
            gateway.roomCode = "SAMES1"
            gateway.customTrackedExecutor = { cmd, awaitPermit ->
                if (!awaitPermit()) throw CancellationException("aborted")
                val num = ++sameRoomCallNumber
                if (num == 1) {
                    try {
                        CompletableDeferred<Unit>().await()
                        Result.success(PlaybackCommandResponse(cmd.roomId, 2L, 1_000L))
                    } finally {
                        withContext(NonCancellable) {
                            sameRoomRelease1.await()
                        }
                    }
                } else {
                    call2Started = true
                    Result.success(PlaybackCommandResponse(cmd.roomId, 3L, 2_000L))
                }
            }
            controller.createRoom(desc)
            advanceUntilIdle()

            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.PLAY, 5_000L, true)
            runCurrent()
            assertEquals(1, sameRoomCallNumber)

            // Transient Premium dip triggers clear() cancelling call #1, then immediately renewed & new command sent on SAME room
            controller.syncVerifiedPremiumStatus(false)
            controller.syncVerifiedPremiumStatus(true)
            advanceTimeBy(600L)
            controller.sendHostPlaybackCommand(WatchPartyPlaybackAction.SEEK, 15_000L, true)
            runCurrent()

            // Call #2 MUST wait until call #1 finishes teardown!
            assertFalse("Same-room call #2 must NOT start in parallel while call #1 is still terminating", call2Started)

            sameRoomRelease1.complete(Unit)
            advanceUntilIdle()

            assertTrue("Call #2 must run sequentially right after call #1 finishes terminating", call2Started)
            assertEquals(1, controller.maxObservedConcurrentHostCommandsForRoom("room_same"))
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 24. HTTP Response / ResponseBody resources are ALWAYS closed on cancellation
    // -------------------------------------------------------------------------

    @Test
    fun httpResponseResources_areAlwaysClosedWhenCoroutineIsCancelled() = runTest {
        // Subcase A: Cancelled right before onResponse delivers a real OkHttp Response
        val closedFlagA = AtomicBoolean(false)
        val callA = TrackableOkHttpCall()
        val jobA = launch {
            try {
                WatchPartyApiClient.executeCancellableCall(callA)
            } catch (_: CancellationException) {
                // expected
            }
        }
        runCurrent()
        jobA.cancel()
        runCurrent()
        // Simulate OkHttp background thread delivering late onResponse after cancellation
        callA.capturedCallback?.onResponse(callA, buildTrackedOkHttpResponse("""{"ok":true}""", closedFlagA))
        advanceUntilIdle()
        assertTrue("OkHttp ResponseBody MUST be closed when onResponse runs after cancellation", closedFlagA.get())

        // Subcase B: Cancelled mid-body-read (throws IOException while reading body)
        val closedFlagB = AtomicBoolean(false)
        val callB = TrackableOkHttpCall()
        var caughtCancelB = false
        val jobB = launch {
            try {
                WatchPartyApiClient.executeCancellableCall(callB)
            } catch (_: CancellationException) {
                caughtCancelB = true
            }
        }
        runCurrent()
        val throwingResponse = buildTrackedOkHttpResponse(
            bodyText = """{"ok":true}""",
            closedFlag = closedFlagB,
            onBeforeRead = {
                callB.cancel()
                throw IOException("socket closed on cancel")
            }
        )
        callB.capturedCallback?.onResponse(callB, throwingResponse)
        advanceUntilIdle()

        assertTrue("OkHttp ResponseBody MUST be closed on mid-read cancellation IOException", closedFlagB.get())
        assertTrue("Mid-read cancellation must surface as CancellationException", caughtCancelB)
    }

    // -------------------------------------------------------------------------
    // 25. Watch Party inactive: normal player controls remain unaffected by permit gate or queue
    // -------------------------------------------------------------------------

    @Test
    fun watchPartyInactive_normalPlayerControlsUnaffectedByPermitGateOrQueue() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            var permitGateChecks = 0
            val gateway = QueueTestGateway(
                initialUser = WatchPartyAuthUser("user_1", "User", "u@x.dev"),
                monotonicClockMs = { testScheduler.currentTime }
            )
            gateway.customTrackedExecutor = { _, awaitPermit ->
                permitGateChecks += 1
                awaitPermit()
                Result.success(PlaybackCommandResponse("none", 0L, 0L))
            }
            val controller = WatchPartySessionController(
                gateway = gateway,
                scope = scope,
                logWarn = {},
                logError = { _, _ -> },
                monotonicClockMs = { testScheduler.currentTime }
            )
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
                onConsumeDecision = { seq -> controller.consumeSyncDecision(seq) },
                onOpenLocalChannel = { _, _, _ -> },
                onReportContentUnavailable = {},
                onReportAmbiguousContent = {},
                onReportGuestControlBlocked = {}
            )
            coordinator.attachPlayerTarget(target)

            target.seekTo(12_000L)
            coordinator.onHostPlayerAction(WatchPartyPlaybackAction.SEEK, overridePositionMs = 12_000L)
            target.pause()
            coordinator.onHostPlayerAction(WatchPartyPlaybackAction.PAUSE, overrideIsPlaying = false)
            coordinator.onHostChannelChanged(
                Channel(
                    id = 101L,
                    playlistId = 1L,
                    name = "Local Movie",
                    streamUrl = "https://example.invalid/local.mp4",
                    category = "Film"
                )
            )
            target.play()
            coordinator.onHostPlayerAction(WatchPartyPlaybackAction.PLAY, overrideIsPlaying = true)
            advanceUntilIdle()

            assertEquals(0, permitGateChecks)
            assertEquals(0, controller.recentHostHttpAttemptCount())
            assertFalse(controller.hasPendingHostCommand())
            assertFalse(controller.isHostCommandWorkerActive())
            assertEquals(12_000L, target.positionMs)
            assertTrue(target.isPlaying)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // Helpers & Test Doubles
    // -------------------------------------------------------------------------

    private class TrackableOkHttpCall : Call {
        val enqueued = AtomicBoolean(false)
        val canceled = AtomicBoolean(false)
        val cancelCount = AtomicInteger(0)
        @Volatile
        var capturedCallback: Callback? = null

        private val dummyRequest = Request.Builder()
            .url("https://us-central1-gen-lang-client-0649889808.cloudfunctions.net/sendPlaybackCommand")
            .build()

        override fun request(): Request = dummyRequest
        override fun execute(): Response = throw UnsupportedOperationException("Blocking execute() must not be called")
        override fun enqueue(responseCallback: Callback) {
            enqueued.set(true)
            capturedCallback = responseCallback
        }
        override fun cancel() {
            canceled.set(true)
            cancelCount.incrementAndGet()
        }
        override fun isExecuted(): Boolean = enqueued.get()
        override fun isCanceled(): Boolean = canceled.get()
        override fun timeout(): Timeout = Timeout.NONE
        override fun clone(): Call = TrackableOkHttpCall()
    }

    private fun buildTrackedOkHttpResponse(
        bodyText: String,
        closedFlag: AtomicBoolean,
        onBeforeRead: (() -> Unit)? = null
    ): Response {
        val rawBuffer = Buffer().writeUtf8(bodyText)
        val trackedSource = object : ForwardingSource(rawBuffer) {
            override fun read(sink: Buffer, byteCount: Long): Long {
                onBeforeRead?.invoke()
                return super.read(sink, byteCount)
            }

            override fun close() {
                closedFlag.set(true)
                super.close()
            }
        }
        val body = object : ResponseBody() {
            override fun contentType(): MediaType = "application/json; charset=utf-8".toMediaType()
            override fun contentLength(): Long = -1L
            override fun source(): BufferedSource = trackedSource.buffer()
        }
        return Response.Builder()
            .request(
                Request.Builder()
                    .url("https://us-central1-gen-lang-client-0649889808.cloudfunctions.net/sendPlaybackCommand")
                    .build()
            )
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body)
            .build()
    }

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
        var customTrackedExecutor: (
            suspend (
                cmd: WatchPartyPendingHostCommand,
                awaitHttpPermit: suspend () -> Boolean
            ) -> Result<PlaybackCommandResponse>
        )? = null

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
            val pendingCmd = WatchPartyPendingHostCommand(
                roomId = roomId,
                action = action,
                playbackPositionMs = playbackPositionMs,
                isPlaying = isPlaying,
                playbackSpeed = playbackSpeed,
                liveOffsetMs = liveOffsetMs,
                content = content
            )
            customTrackedExecutor?.let { custom ->
                return custom(pendingCmd, awaitHttpPermit)
            }

            repeat(simulatedHttpAttemptsPerCall.coerceAtLeast(1)) {
                if (!awaitHttpPermit()) {
                    throw CancellationException("Watch Party command aborted by permit gate")
                }
                attemptTimestampsMonoMs += monotonicClockMs()
            }
            dispatchedCommands += pendingCmd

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
