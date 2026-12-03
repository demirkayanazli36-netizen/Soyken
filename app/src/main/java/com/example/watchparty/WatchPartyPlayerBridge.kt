package com.example.watchparty

import com.example.data.model.Channel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.ContinuationInterceptor
import kotlin.math.abs

/**
 * Result of matching a privacy-safe [WatchPartyContentDescriptor] against the local user's M3U/M3U8 library.
 *
 * SECURITY INVARIANT: Matching uses ONLY `contentId`, `tvgId`, `normalizedTitle`, `contentType`,
 * and `categoryHint`. It NEVER reads, logs, compares, or transmits `streamUrl` or credentials.
 */
sealed class WatchPartyContentMatchResult {
    data class Matched(
        val channel: Channel,
        val strategy: String
    ) : WatchPartyContentMatchResult()

    data class Ambiguous(
        val candidates: List<Channel>,
        val reason: String
    ) : WatchPartyContentMatchResult()

    data object NotFound : WatchPartyContentMatchResult()
}

object WatchPartyLocalContentMatcher {

    fun match(
        descriptor: WatchPartyContentDescriptor,
        localChannels: List<Channel>
    ): WatchPartyContentMatchResult {
        if (localChannels.isEmpty()) return WatchPartyContentMatchResult.NotFound

        val indexed = localChannels.map { channel ->
            channel to WatchPartyContentDescriptor.fromChannel(channel)
        }

        // Tier 1a: Exact deterministic contentId match
        if (descriptor.contentId.isNotBlank()) {
            val contentIdMatches = indexed.filter { (_, localDesc) ->
                localDesc.contentId == descriptor.contentId
            }
            if (contentIdMatches.isNotEmpty()) {
                return resolveCandidates(
                    candidates = contentIdMatches,
                    descriptor = descriptor,
                    strategy = "contentId"
                )
            }

            // Tier 1b: Safe cross-type contentId compatibility (wp_live_tv_* <-> wp_vod_*)
            // strictly validated against tvgId and categoryHint so unrelated items sharing a title
            // are never equated.
            val crossTypeMatches = indexed.filter { (channel, localDesc) ->
                val altId = WatchPartyContentDescriptor.alternateContentIdFor(
                    channel = channel,
                    primaryType = localDesc.contentType
                )
                altId == descriptor.contentId &&
                    WatchPartyContentDescriptor.areCrossTypeMetadataCompatible(
                        incomingTvgId = descriptor.tvgId,
                        incomingCategoryHint = descriptor.categoryHint,
                        localTvgId = localDesc.tvgId,
                        localCategoryHint = localDesc.categoryHint
                    )
            }
            if (crossTypeMatches.isNotEmpty()) {
                return resolveCandidates(
                    candidates = crossTypeMatches,
                    descriptor = descriptor,
                    strategy = "crossTypeContentId"
                )
            }
        }

        // Tier 2: Exact tvgId match (case-insensitive)
        val targetTvgId = descriptor.tvgId.trim()
        if (targetTvgId.isNotEmpty()) {
            val tvgMatches = indexed.filter { (_, localDesc) ->
                localDesc.tvgId.isNotBlank() &&
                    localDesc.tvgId.equals(targetTvgId, ignoreCase = true)
            }
            if (tvgMatches.isNotEmpty()) {
                return resolveCandidates(
                    candidates = tvgMatches,
                    descriptor = descriptor,
                    strategy = "tvgId"
                )
            }
        }

        // Tier 3: Exact normalizedTitle match
        val targetNormalizedTitle = descriptor.normalizedTitle.trim()
            .ifBlank { WatchPartyContentDescriptor.normalizeTitle(descriptor.title) }
        if (targetNormalizedTitle.isNotEmpty()) {
            val titleMatches = indexed.filter { (_, localDesc) ->
                localDesc.normalizedTitle.isNotBlank() &&
                    localDesc.normalizedTitle == targetNormalizedTitle
            }
            if (titleMatches.isNotEmpty()) {
                return resolveCandidates(
                    candidates = titleMatches,
                    descriptor = descriptor,
                    strategy = "normalizedTitle"
                )
            }
        }

        return WatchPartyContentMatchResult.NotFound
    }

    private fun resolveCandidates(
        candidates: List<Pair<Channel, WatchPartyContentDescriptor>>,
        descriptor: WatchPartyContentDescriptor,
        strategy: String
    ): WatchPartyContentMatchResult {
        if (candidates.size == 1) {
            return WatchPartyContentMatchResult.Matched(
                channel = candidates.first().first,
                strategy = strategy
            )
        }

        // Disambiguate strictly by contentType
        val byType = candidates.filter { (_, localDesc) ->
            localDesc.contentType == descriptor.contentType
        }
        if (byType.size == 1) {
            return WatchPartyContentMatchResult.Matched(
                channel = byType.first().first,
                strategy = "${strategy}+contentType"
            )
        }

        val narrowed = byType.ifEmpty { candidates }

        // Disambiguate strictly by categoryHint if available
        val hint = descriptor.categoryHint.trim()
        if (hint.isNotEmpty()) {
            val byCategory = narrowed.filter { (_, localDesc) ->
                localDesc.categoryHint.equals(hint, ignoreCase = true)
            }
            if (byCategory.size == 1) {
                return WatchPartyContentMatchResult.Matched(
                    channel = byCategory.first().first,
                    strategy = "${strategy}+categoryHint"
                )
            }
        }

        return WatchPartyContentMatchResult.Ambiguous(
            candidates = narrowed.map { it.first },
            reason = "multiple_${strategy}_matches"
        )
    }
}

data class WatchPartyPendingHostCommand(
    val roomId: String,
    val action: WatchPartyPlaybackAction,
    val playbackPositionMs: Long,
    val isPlaying: Boolean,
    val playbackSpeed: Float,
    val liveOffsetMs: Long,
    val content: WatchPartyContentDescriptor? = null,
    val sourceContentId: String = ""
)

/**
 * Deterministically merges two pending host commands for the same room inside the bounded
 * single-slot queue so the user's latest playback intent is preserved without losing
 * content switches, playback position, or play/pause state:
 * - A newer `CONTENT_CHANGE` supersedes any older unsent command (never applies an old-content
 *   `SEEK` to a new channel/VOD).
 * - When a `CONTENT_CHANGE` is already pending and a subsequent command arrives for the NEW
 *   content (e.g. `CONTENT_CHANGE -> SEEK` or `CONTENT_CHANGE -> PAUSE`), `action = CONTENT_CHANGE`
 *   and `content` are preserved while updating position, `isPlaying`, `playbackSpeed`, and `liveOffsetMs`.
 * - If a stale command arrives whose `sourceContentId` explicitly belongs to an OLD content while
 *   a `CONTENT_CHANGE` to a DIFFERENT `contentId` is pending, the stale old-content command is dropped.
 */
internal fun mergePendingHostCommands(
    existing: WatchPartyPendingHostCommand,
    incoming: WatchPartyPendingHostCommand
): WatchPartyPendingHostCommand {
    if (incoming.roomId != existing.roomId) return incoming

    if (incoming.action == WatchPartyPlaybackAction.CONTENT_CHANGE) {
        return incoming
    }

    if (existing.action == WatchPartyPlaybackAction.CONTENT_CHANGE) {
        val targetContentId = existing.content?.contentId.orEmpty()
        if (targetContentId.isNotBlank() &&
            incoming.sourceContentId.isNotBlank() &&
            incoming.sourceContentId != targetContentId
        ) {
            return existing
        }
        return existing.copy(
            playbackPositionMs = incoming.playbackPositionMs,
            isPlaying = incoming.isPlaying,
            playbackSpeed = incoming.playbackSpeed,
            liveOffsetMs = incoming.liveOffsetMs,
            sourceContentId = targetContentId.ifBlank { incoming.sourceContentId }
        )
    }

    return incoming.copy(
        content = incoming.content ?: existing.content,
        sourceContentId = incoming.sourceContentId.ifBlank { existing.sourceContentId }
    )
}

/**
 * Monotonic-clock HTTP rate-limit budget for `sendPlaybackCommand`.
 *
 * Aligns strictly beneath the live backend limit (`MAX_COMMANDS_PER_15SEC = 30`):
 * - Minimum spacing between real wire HTTP requests: [minIntervalMs] (default `550 ms`).
 * - Sliding window cap: [maxRequestsPerWindow] (default `28`) per [windowMs] (`15_000 ms`).
 * - Counts EVERY wire HTTP attempt, including automatic 401 Auth / App Check retries.
 * - Honors server `Retry-After` cooldowns without spawning retry loops.
 */
class WatchPartyHostCommandRateLimiter(
    val minIntervalMs: Long = WatchPartyConfig.MIN_HTTP_PLAYBACK_COMMAND_INTERVAL_MS,
    val windowMs: Long = WatchPartyConfig.PLAYBACK_COMMAND_RATE_WINDOW_MS,
    val maxRequestsPerWindow: Int = WatchPartyConfig.MAX_HTTP_PLAYBACK_COMMANDS_PER_15SEC
) {
    private val lock = Any()
    private val attemptTimestampsMonoMs = ArrayDeque<Long>()
    private var lastAttemptMonoMs: Long = Long.MIN_VALUE
    private var serverBlockedUntilMonoMs: Long = Long.MIN_VALUE
    private var activeRoomId: String? = null

    fun bindRoom(roomId: String?) = synchronized(lock) {
        if (roomId != null && activeRoomId != null && activeRoomId != roomId) {
            resetLocked()
        }
        if (roomId != null) {
            activeRoomId = roomId
        }
    }

    fun recordHttpAttempt(nowMonoMs: Long) = synchronized(lock) {
        recordHttpAttemptLocked(nowMonoMs)
    }

    fun recordServerRetryAfter(retryAfterMs: Long, nowMonoMs: Long) = synchronized(lock) {
        val safeRetryAfterMs = retryAfterMs.coerceIn(1_000L, 60_000L)
        val blockedUntil = nowMonoMs + safeRetryAfterMs
        serverBlockedUntilMonoMs = if (serverBlockedUntilMonoMs == Long.MIN_VALUE) {
            blockedUntil
        } else {
            maxOf(serverBlockedUntilMonoMs, blockedUntil)
        }
    }

    fun computeDelayUntilNextAllowedMs(nowMonoMs: Long): Long = synchronized(lock) {
        computeDelayUntilNextAllowedMsLocked(nowMonoMs)
    }

    /**
     * Atomically checks whether an actual wire HTTP request is permitted right now.
     * - Returns `0L` AND reserves the budget slot immediately if permitted.
     * - Returns `> 0L` (exact monotonic wait duration in ms) WITHOUT recording any attempt
     *   if blocked by the 550 ms minimum spacing, the 28 / 15 s sliding window cap, or a
     *   server `Retry-After` cooldown.
     */
    fun tryReserveOrComputeDelayMs(nowMonoMs: Long): Long = synchronized(lock) {
        val waitMs = computeDelayUntilNextAllowedMsLocked(nowMonoMs)
        if (waitMs > 0L) {
            waitMs
        } else {
            recordHttpAttemptLocked(nowMonoMs)
            0L
        }
    }

    fun recentAttemptCount(nowMonoMs: Long): Int = synchronized(lock) {
        pruneExpiredLocked(nowMonoMs)
        attemptTimestampsMonoMs.size
    }

    fun reset() = synchronized(lock) {
        resetLocked()
    }

    private fun recordHttpAttemptLocked(nowMonoMs: Long) {
        pruneExpiredLocked(nowMonoMs)
        attemptTimestampsMonoMs.addLast(nowMonoMs)
        while (attemptTimestampsMonoMs.size > MAX_RETAINED_TIMESTAMPS) {
            attemptTimestampsMonoMs.removeFirst()
        }
        lastAttemptMonoMs = if (lastAttemptMonoMs == Long.MIN_VALUE) {
            nowMonoMs
        } else {
            maxOf(lastAttemptMonoMs, nowMonoMs)
        }
    }

    private fun computeDelayUntilNextAllowedMsLocked(nowMonoMs: Long): Long {
        pruneExpiredLocked(nowMonoMs)

        val spacingDelayMs = if (lastAttemptMonoMs != Long.MIN_VALUE) {
            (lastAttemptMonoMs + minIntervalMs - nowMonoMs).coerceAtLeast(0L)
        } else {
            0L
        }

        val windowDelayMs = if (attemptTimestampsMonoMs.size >= maxRequestsPerWindow) {
            // Wait until enough old entries expire to drop count below maxRequestsPerWindow.
            val overflowIndex = (attemptTimestampsMonoMs.size - maxRequestsPerWindow)
                .coerceIn(0, attemptTimestampsMonoMs.size - 1)
            val thresholdTs = attemptTimestampsMonoMs[overflowIndex]
            (thresholdTs + windowMs - nowMonoMs).coerceAtLeast(1L)
        } else {
            0L
        }

        val serverCooldownMs = if (serverBlockedUntilMonoMs != Long.MIN_VALUE) {
            (serverBlockedUntilMonoMs - nowMonoMs).coerceAtLeast(0L)
        } else {
            0L
        }

        return maxOf(spacingDelayMs, windowDelayMs, serverCooldownMs)
    }

    private fun resetLocked() {
        attemptTimestampsMonoMs.clear()
        lastAttemptMonoMs = Long.MIN_VALUE
        serverBlockedUntilMonoMs = Long.MIN_VALUE
        activeRoomId = null
    }

    private fun pruneExpiredLocked(nowMonoMs: Long) {
        while (attemptTimestampsMonoMs.isNotEmpty() &&
            nowMonoMs - attemptTimestampsMonoMs.first() >= windowMs
        ) {
            attemptTimestampsMonoMs.removeFirst()
        }
    }

    companion object {
        private const val MAX_RETAINED_TIMESTAMPS = 64
    }
}

/**
 * Bounded, single-flight, serial host playback command queue.
 *
 * Guarantees:
 * - Strictly O(1) memory: at most 1 in-flight HTTP request + 1 coalesced pending slot + 1 worker Job.
 *   Never spawns unbounded waiting coroutines (unlike a Mutex per caller).
 * - ALL host playback actions (`PLAY`, `PAUSE`, `SEEK`, `RESUME`, `CONTENT_CHANGE`) AND all automatic
 *   401 Auth / App Check retry HTTP calls acquire a suspendable dispatch permit before wire send
 *   (`550 ms` min interval, `28 / 15s` sliding window cap, and `Retry-After` cooldown).
 * - Prioritizes the latest pending `CONTENT_CHANGE` target over an older in-flight `CONTENT_CHANGE`
 *   so fast `B -> C -> PAUSE/SEEK(C)` transitions preserve C's intent while rejecting stale B commands.
 * - Epoch-isolated in-flight flight entries prevent a cancelling old worker from ever clobbering a
 *   newer worker's `inFlightCommand`, counters, or `workerJob`.
 * - Same-room retiring-job barrier prevents dispatching a new HTTP request for the same room until
 *   any cancelling prior HTTP call for that room has fully completed teardown.
 * - On `429 RATE_LIMITED`: respects server `Retry-After` and permits at most ONE controlled deferred
 *   delivery per logical command (no uncontrolled retry loops; latest user intent preserved).
 * - On ambiguous failures (timeout, connection drop, 5xx): NEVER blindly re-sends the old command;
 *   delegates to caller for RTDB reconciliation and controlled manual resync.
 */
class WatchPartyHostCommandQueue(
    private val scope: CoroutineScope,
    private val rateLimiter: WatchPartyHostCommandRateLimiter = WatchPartyHostCommandRateLimiter(),
    private val canExecuteForRoom: (roomId: String) -> Boolean,
    private val executeCommand: suspend (
        command: WatchPartyPendingHostCommand,
        awaitHttpPermit: suspend () -> Boolean
    ) -> Result<PlaybackCommandResponse>,
    private val onCommandBeforeExecute: (WatchPartyPendingHostCommand) -> Unit = {},
    private val onCommandSucceeded: (WatchPartyPendingHostCommand, PlaybackCommandResponse) -> Unit,
    private val onCommandFailed: (WatchPartyPendingHostCommand, Throwable, willRetryAfterCooldown: Boolean) -> Unit,
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
    explicitMonotonicClockMs: (() -> Long)? = null
) {
    private data class InFlightEntry(
        val flightId: Long,
        val epoch: Long,
        val roomId: String,
        val command: WatchPartyPendingHostCommand
    )

    private val queueLock = Any()
    private val hasExplicitClock: Boolean = explicitMonotonicClockMs != null
    private val rawMonotonicClockMs: () -> Long = explicitMonotonicClockMs ?: { System.nanoTime() / 1_000_000L }
    private val isVirtualTestDispatcher: Boolean = !hasExplicitClock &&
        (scope.coroutineContext[ContinuationInterceptor]?.javaClass?.name?.contains("TestDispatcher") == true)
    private var virtualDelayCompensatedMs: Long = 0L

    private var boundRoomId: String? = null
    private var sessionEpoch: Long = 0L
    private var nextFlightId: Long = 0L
    private var pendingCommand: WatchPartyPendingHostCommand? = null
    private var pendingRateLimitRetriesUsed: Int = 0
    private var workerJob: Job? = null
    private val activeFlights = LinkedHashMap<Long, InFlightEntry>()
    private val retiringJobsByRoom = HashMap<String, MutableList<Job>>()
    private val maxConcurrentPerRoomObserved = HashMap<String, Int>()
    private var maxConcurrentInFlightObserved: Int = 0

    private fun nowMonoMs(): Long = synchronized(queueLock) {
        rawMonotonicClockMs() + virtualDelayCompensatedMs
    }

    private suspend fun delayWithClockCompensation(waitMs: Long) {
        if (waitMs <= 0L) return
        val beforeRaw = rawMonotonicClockMs()
        delayFn(waitMs)
        if (isVirtualTestDispatcher) {
            val realElapsed = (rawMonotonicClockMs() - beforeRaw).coerceAtLeast(0L)
            if (realElapsed < waitMs) {
                synchronized(queueLock) {
                    virtualDelayCompensatedMs += (waitMs - realElapsed)
                }
            }
        }
    }

    fun enqueue(command: WatchPartyPendingHostCommand) {
        if (!canExecuteForRoom(command.roomId)) return

        var jobToCancelOnRoomSwitch: Job? = null
        synchronized(queueLock) {
            if (boundRoomId != null && boundRoomId != command.roomId) {
                jobToCancelOnRoomSwitch = clearLocked()
            }
            boundRoomId = command.roomId
            rateLimiter.bindRoom(command.roomId)

            val currentPending = pendingCommand
            val active = activeFlights.values.lastOrNull {
                it.epoch == sessionEpoch && it.roomId == command.roomId
            }?.command

            // Prioritize the latest pending CONTENT_CHANGE target (e.g. C) over an older in-flight
            // CONTENT_CHANGE (e.g. B). Only filter against the in-flight CONTENT_CHANGE when no
            // newer CONTENT_CHANGE is pending; otherwise mergePendingHostCommands validates against C.
            if (command.action != WatchPartyPlaybackAction.CONTENT_CHANGE) {
                val hasPendingContentChange =
                    currentPending?.action == WatchPartyPlaybackAction.CONTENT_CHANGE
                if (!hasPendingContentChange &&
                    active != null &&
                    active.action == WatchPartyPlaybackAction.CONTENT_CHANGE
                ) {
                    val activeContentId = active.content?.contentId.orEmpty()
                    if (activeContentId.isNotBlank() &&
                        command.sourceContentId.isNotBlank() &&
                        command.sourceContentId != activeContentId
                    ) {
                        return
                    }
                }
            }

            pendingCommand = if (currentPending == null) {
                command
            } else {
                mergePendingHostCommands(currentPending, command)
            }
            pendingRateLimitRetriesUsed = 0

            if (workerJob?.isActive != true) {
                val launchEpoch = sessionEpoch
                workerJob = scope.launch {
                    runWorkerLoop(launchEpoch)
                }
            }
        }
        jobToCancelOnRoomSwitch?.cancel()
    }

    fun clear() {
        val jobToCancel = synchronized(queueLock) {
            clearLocked()
        }
        jobToCancel?.cancel()
    }

    private fun clearLocked(): Job? {
        sessionEpoch += 1L
        val previousRoomId = boundRoomId
        val previousJob = workerJob
        boundRoomId = null
        pendingCommand = null
        pendingRateLimitRetriesUsed = 0
        workerJob = null

        if (previousRoomId != null && previousJob != null && !previousJob.isCompleted) {
            retiringJobsByRoom.getOrPut(previousRoomId) { mutableListOf() }.add(previousJob)
            previousJob.invokeOnCompletion {
                synchronized(queueLock) {
                    val list = retiringJobsByRoom[previousRoomId]
                    list?.remove(previousJob)
                    if (list != null && list.isEmpty()) {
                        retiringJobsByRoom.remove(previousRoomId)
                    }
                }
            }
        }
        return previousJob
    }

    fun bindRoom(roomId: String) {
        synchronized(queueLock) {
            boundRoomId = roomId
            rateLimiter.bindRoom(roomId)
        }
    }

    fun resetRateLimitWindow() {
        rateLimiter.reset()
    }

    fun hasPending(): Boolean = synchronized(queueLock) { pendingCommand != null }

    fun pendingSnapshot(): WatchPartyPendingHostCommand? = synchronized(queueLock) { pendingCommand }

    fun inFlightCommandSnapshot(): WatchPartyPendingHostCommand? = synchronized(queueLock) {
        activeFlights.values.lastOrNull { it.epoch == sessionEpoch }?.command
    }

    fun inFlightCount(): Int = synchronized(queueLock) {
        activeFlights.values.count { it.epoch == sessionEpoch }
    }

    fun totalInFlightCount(): Int = synchronized(queueLock) { activeFlights.size }

    fun maxObservedConcurrentInFlight(): Int = synchronized(queueLock) { maxConcurrentInFlightObserved }

    fun maxObservedConcurrentForRoom(roomId: String): Int = synchronized(queueLock) {
        maxConcurrentPerRoomObserved[roomId] ?: 0
    }

    fun isWorkerActive(): Boolean = synchronized(queueLock) { workerJob?.isActive == true }

    fun recentHttpAttemptCount(): Int = rateLimiter.recentAttemptCount(nowMonoMs())

    /**
     * Suspendable HTTP dispatch permit gate invoked strictly BEFORE EVERY actual wire HTTP call
     * (both initial attempt and any automatic 401 Auth / App Check retry).
     *
     * Enforces:
     * - Coroutine cancellation checks before and after waiting.
     * - Monotonic minimum spacing (550 ms), sliding 15 s window (max 28), and `Retry-After` cooldown.
     * - Atomic epoch + room + host eligibility verification immediately coupled with slot reservation
     *   so an invalidated session NEVER sends an HTTP request and NEVER records a fake attempt.
     */
    private suspend fun awaitAndReserveHttpPermit(launchEpoch: Long, roomId: String): Boolean {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (!canExecuteForRoom(roomId)) return false

            val waitMs = synchronized(queueLock) {
                if (launchEpoch != sessionEpoch || boundRoomId != roomId) {
                    return false
                }
                rateLimiter.tryReserveOrComputeDelayMs(nowMonoMs())
            }

            if (waitMs <= 0L) {
                return true
            }
            delayWithClockCompensation(waitMs)
        }
    }

    private suspend fun runWorkerLoop(launchEpoch: Long) {
        val selfJob = currentCoroutineContext()[Job]
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val peek = synchronized(queueLock) {
                    if (launchEpoch != sessionEpoch) {
                        null
                    } else {
                        pendingCommand
                    }
                } ?: break

                val stillBound = synchronized(queueLock) {
                    launchEpoch == sessionEpoch && boundRoomId == peek.roomId
                }
                if (!stillBound || !canExecuteForRoom(peek.roomId)) {
                    synchronized(queueLock) {
                        if (launchEpoch == sessionEpoch) {
                            pendingCommand = null
                            pendingRateLimitRetriesUsed = 0
                        }
                    }
                    break
                }

                // Never dispatch a new HTTP call for the same room until any cancelling prior HTTP
                // call for that same room has finished terminating.
                val retiringSameRoomJobs = synchronized(queueLock) {
                    retiringJobsByRoom[peek.roomId]
                        ?.filter { it !== selfJob && !it.isCompleted }
                        .orEmpty()
                }
                if (retiringSameRoomJobs.isNotEmpty()) {
                    retiringSameRoomJobs.forEach { it.join() }
                    continue
                }

                // Pre-pop rate-limit wait (WITHOUT reserving yet) so newer user commands arriving
                // during cooldown can still coalesce into pendingCommand before dispatch freezes.
                val preWaitMs = rateLimiter.computeDelayUntilNextAllowedMs(nowMonoMs())
                if (preWaitMs > 0L) {
                    delayWithClockCompensation(preWaitMs)
                    continue
                }

                var poppedRetriesUsed = 0
                var myFlightId = 0L
                val toSend = synchronized(queueLock) {
                    if (launchEpoch != sessionEpoch) return@synchronized null
                    val next = pendingCommand ?: return@synchronized null
                    if (boundRoomId != next.roomId) return@synchronized null
                    pendingCommand = null
                    poppedRetriesUsed = pendingRateLimitRetriesUsed
                    pendingRateLimitRetriesUsed = 0

                    myFlightId = ++nextFlightId
                    activeFlights[myFlightId] = InFlightEntry(
                        flightId = myFlightId,
                        epoch = launchEpoch,
                        roomId = next.roomId,
                        command = next
                    )
                    val totalActive = activeFlights.size
                    if (totalActive > maxConcurrentInFlightObserved) {
                        maxConcurrentInFlightObserved = totalActive
                    }
                    val roomActive = activeFlights.values.count { it.roomId == next.roomId }
                    val prevRoomMax = maxConcurrentPerRoomObserved[next.roomId] ?: 0
                    if (roomActive > prevRoomMax) {
                        maxConcurrentPerRoomObserved[next.roomId] = roomActive
                    }
                    next
                } ?: break

                if (!canExecuteForRoom(toSend.roomId)) {
                    synchronized(queueLock) {
                        activeFlights.remove(myFlightId)
                    }
                    break
                }

                onCommandBeforeExecute(toSend)

                val result = try {
                    executeCommand(toSend) {
                        awaitAndReserveHttpPermit(launchEpoch = launchEpoch, roomId = toSend.roomId)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Result.failure(e)
                } finally {
                    synchronized(queueLock) {
                        activeFlights.remove(myFlightId)
                    }
                }

                // Stale-response guard: discard delayed HTTP result if room/session/epoch changed while in-flight.
                val stillCurrentAfterExecute = synchronized(queueLock) {
                    launchEpoch == sessionEpoch && boundRoomId == toSend.roomId
                } && canExecuteForRoom(toSend.roomId)
                if (!stillCurrentAfterExecute) {
                    break
                }

                result.onSuccess { response ->
                    onCommandSucceeded(toSend, response)
                }.onFailure { err ->
                    val mapped = err as? WatchPartyError
                    when (mapped) {
                        is WatchPartyError.RateLimited -> {
                            rateLimiter.recordServerRetryAfter(
                                retryAfterMs = mapped.retryAfterMs,
                                nowMonoMs = nowMonoMs()
                            )
                            val canDeferOnce = synchronized(queueLock) {
                                launchEpoch == sessionEpoch &&
                                    boundRoomId == toSend.roomId &&
                                    poppedRetriesUsed < MAX_RATE_LIMIT_RETRIES_PER_COMMAND &&
                                    pendingCommand == null
                            } && canExecuteForRoom(toSend.roomId)
                            if (canDeferOnce) {
                                synchronized(queueLock) {
                                    if (launchEpoch == sessionEpoch && pendingCommand == null) {
                                        pendingCommand = toSend
                                        pendingRateLimitRetriesUsed = poppedRetriesUsed + 1
                                    }
                                }
                                onCommandFailed(toSend, err, true)
                            } else {
                                onCommandFailed(toSend, err, false)
                            }
                        }
                        is WatchPartyError.PremiumRequired,
                        is WatchPartyError.RoomClosed,
                        is WatchPartyError.RoomNotFound,
                        is WatchPartyError.UnauthorizedHostAction,
                        is WatchPartyError.NotSignedIn -> {
                            synchronized(queueLock) {
                                if (launchEpoch == sessionEpoch) {
                                    pendingCommand = null
                                    pendingRateLimitRetriesUsed = 0
                                }
                            }
                            onCommandFailed(toSend, err, false)
                            return
                        }
                        else -> {
                            // Timeout, connection drop, or ambiguous 5xx: NEVER blindly re-enqueue.
                            onCommandFailed(toSend, err, false)
                        }
                    }
                }
            }
        } finally {
            synchronized(queueLock) {
                if (workerJob === selfJob) {
                    workerJob = null
                }
            }
        }
    }

    companion object {
        const val MAX_RATE_LIMIT_RETRIES_PER_COMMAND = 1
    }
}

/**
 * Trailing-edge UI interaction coalescer collapsing rapid scrub/seek bursts within 250 ms
 * before handing commands to the single-flight HTTP [WatchPartyHostCommandQueue] (which
 * independently enforces serial ordering and server rate-limit compliance for ALL actions,
 * including `CONTENT_CHANGE`).
 */
class WatchPartyCommandCoalescer(
    private val scope: CoroutineScope,
    private val windowMs: Long = DEFAULT_COALESCE_WINDOW_MS,
    private val onDispatch: (WatchPartyPendingHostCommand) -> Unit
) {
    private var pendingJob: Job? = null
    private var pendingCommand: WatchPartyPendingHostCommand? = null
    private var activeRoomId: String? = null

    fun submit(command: WatchPartyPendingHostCommand) {
        if (activeRoomId != null && activeRoomId != command.roomId) {
            clear()
        }
        activeRoomId = command.roomId

        if (command.action == WatchPartyPlaybackAction.CONTENT_CHANGE || windowMs <= 0L) {
            pendingJob?.cancel()
            pendingJob = null
            pendingCommand = null
            onDispatch(command)
            return
        }

        val existing = pendingCommand
        pendingCommand = if (existing == null) command else mergePendingHostCommands(existing, command)
        pendingJob?.cancel()
        pendingJob = scope.launch {
            delay(windowMs)
            val toSend = pendingCommand ?: return@launch
            if (activeRoomId != toSend.roomId) return@launch
            pendingCommand = null
            pendingJob = null
            onDispatch(toSend)
        }
    }

    fun clear() {
        pendingJob?.cancel()
        pendingJob = null
        pendingCommand = null
        activeRoomId = null
    }

    fun hasPending(): Boolean = pendingCommand != null

    companion object {
        const val DEFAULT_COALESCE_WINDOW_MS = 250L
    }
}

/**
 * Minimal adapter implemented by `PlayerView` around its single existing `ExoPlayer` instance.
 * Pure Kotlin contract so [WatchPartyPlayerCoordinator] can be tested deterministically on the JVM.
 */
interface WatchPartyPlayerTarget {
    fun readTelemetry(): WatchPartyPlayerTelemetry
    fun isMediaReadyForSeek(): Boolean
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    fun seekToLiveEdge()
    fun setPlaybackSpeed(speed: Float)
    fun getCurrentPlaybackSpeed(): Float
}

data class WatchPartyHostCreateRoomParams(
    val descriptor: WatchPartyContentDescriptor,
    val telemetry: WatchPartyPlayerTelemetry
)

/**
 * Pure JVM-testable coordinator bridging Watch Party session state with the single active player.
 *
 * Responsibilities:
 * - Captures verified real host telemetry for `createRoom` and all host playback commands.
 * - Unifies host controls across `PlayerView` and `WatchPartyDialog` through one coalesced path.
 * - Suppresses feedback loops when applying remote decisions to ExoPlayer.
 * - Binds deferred decisions to roomId, contentId, commandSequence, and mediaGeneration so
 *   stale old-media READY events can never consume a new channel's seek/sync decision.
 * - Enforces honest DVR vs non-DVR Live TV rules (never calls `seekToLiveEdge()` on VOD media
 *   or on non-DVR PAUSE, and never fabricates `seekTo(pos)` on non-DVR live streams).
 * - Corrects both playing and paused VOD drift with anti-thrashing seek cooldowns and resets
 *   temporary speed (`0.95x`/`1.05x`) back to the host's base playbackSpeed on convergence/exit.
 * - Guards against stale/cross-room commands and cancels pending work on room/account change.
 * - Resolves guest channels strictly from the guest's own local playlist without ever touching URLs.
 */
class WatchPartyPlayerCoordinator(
    scope: CoroutineScope,
    private val stateProvider: () -> WatchPartyUiState,
    private val localChannelsProvider: () -> List<Channel>,
    private val onSendHostCommand: (WatchPartyPendingHostCommand) -> Unit,
    private val onEvaluateTelemetry: (WatchPartyPlayerTelemetry, Long) -> WatchPartySyncDecision?,
    private val onConsumeDecision: (Long) -> Unit,
    private val onOpenLocalChannel: (Channel, Long, Boolean) -> Unit,
    private val onReportContentUnavailable: (String) -> Unit,
    private val onReportAmbiguousContent: (String) -> Unit,
    private val onReportGuestControlBlocked: () -> Unit,
    private val coalesceWindowMs: Long = WatchPartyCommandCoalescer.DEFAULT_COALESCE_WINDOW_MS,
    private val suppressionWindowMs: Long = DEFAULT_SUPPRESSION_WINDOW_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private data class DeferredSyncEntry(
        val roomId: String,
        val contentId: String,
        val alternateContentId: String,
        val targetChannelKey: String,
        val commandSequence: Long,
        val minMediaGeneration: Long,
        val requireContentMatch: Boolean,
        val decision: WatchPartySyncDecision
    )

    private val coalescer = WatchPartyCommandCoalescer(
        scope = scope,
        windowMs = coalesceWindowMs,
        onDispatch = { command ->
            val currentState = stateProvider()
            if (currentState.isInRoom &&
                currentState.isHost &&
                !currentState.isRoomClosing &&
                !currentState.hostPremiumExpired &&
                currentState.activeRoomId == command.roomId
            ) {
                onSendHostCommand(command)
            }
        }
    )

    @Volatile
    private var playerTarget: WatchPartyPlayerTarget? = null

    @Volatile
    private var boundRoomId: String? = null

    @Volatile
    private var isApplyingRemoteDecision: Boolean = false

    @Volatile
    private var suppressLocalEventsUntilMs: Long = 0L

    @Volatile
    private var temporarySpeedActive: Boolean = false

    @Volatile
    private var activeHostChannel: Channel? = null

    private var deferredEntry: DeferredSyncEntry? = null
    private var lastReportedContentKey: String? = null
    private var lastProcessedResyncTrigger: Long = 0L
    private var lastPeriodicSeekAtMs: Long = 0L
    private var lastSubmittedHostContentId: String? = null
    private var lastCorrectedContentKey: String? = null

    fun attachPlayerTarget(target: WatchPartyPlayerTarget?) {
        playerTarget = target
        if (target != null) {
            onMediaReady()
        }
    }

    fun detachPlayerTarget(target: WatchPartyPlayerTarget) {
        if (playerTarget === target) {
            if (temporarySpeedActive) {
                runWithFeedbackSuppression {
                    target.setPlaybackSpeed(1.0f)
                }
                temporarySpeedActive = false
            }
            playerTarget = null
        }
    }

    fun isSuppressingLocalEvents(): Boolean =
        isApplyingRemoteDecision || clockMs() < suppressLocalEventsUntilMs

    fun isTemporarySpeedActive(): Boolean = temporarySpeedActive

    fun hasDeferredDecision(): Boolean = deferredEntry != null

    /**
     * Must be invoked whenever `WatchPartyUiState.activeRoomId` changes (including exit to `null`
     * or account switch).
     */
    fun onActiveRoomChanged(newRoomId: String?) {
        if (boundRoomId == newRoomId) return
        coalescer.clear()
        deferredEntry = null
        lastReportedContentKey = null
        lastProcessedResyncTrigger = 0L
        lastPeriodicSeekAtMs = 0L
        lastSubmittedHostContentId = null
        lastCorrectedContentKey = null

        if (temporarySpeedActive) {
            val target = playerTarget
            if (target != null) {
                runWithFeedbackSuppression {
                    target.setPlaybackSpeed(1.0f)
                }
            }
            temporarySpeedActive = false
        }
        boundRoomId = newRoomId
    }

    fun dispose() {
        onActiveRoomChanged(null)
        activeHostChannel = null
        playerTarget = null
    }

    /**
     * Resolves verified initial content descriptor and player telemetry for `createRoom`
     * (and unified host channel-change classification).
     *
     * Guarantees:
     * - Verifies that live player telemetry genuinely belongs to [channel] before using it.
     * - Prefers verified ready ExoPlayer timeline (`isReady && isTimelineReady`) over static
     *   category/URL heuristics.
     * - Never leaks stale position or media type from a previously playing channel or an unready
     *   player into a newly created room.
     */
    fun resolveHostCreateRoomParams(channel: Channel): WatchPartyHostCreateRoomParams {
        activeHostChannel = channel
        val channelKey = channelKeyFor(channel)
        val target = playerTarget
        val liveTelemetry = target?.readTelemetry()
        val belongsToChannel = liveTelemetry != null && telemetryMatchesChannel(channel, liveTelemetry)
        val isVerifiedReady = belongsToChannel &&
            liveTelemetry!!.isReady &&
            liveTelemetry.isTimelineReady

        if (isVerifiedReady) {
            val effectiveType = WatchPartyContentDescriptor.resolveEffectiveContentType(
                channel = channel,
                telemetry = liveTelemetry
            )
            val descriptor = WatchPartyContentDescriptor.fromChannel(channel, effectiveType)
            val alternateId = WatchPartyContentDescriptor.alternateContentIdFor(channel, effectiveType)
            val isLive = effectiveType == WatchPartyContentType.LIVE_TV
            val verifiedTelemetry = liveTelemetry.copy(
                positionMs = liveTelemetry.positionMs.coerceAtLeast(0L),
                durationMs = liveTelemetry.durationMs.coerceAtLeast(0L),
                isLive = isLive,
                liveOffsetMs = if (isLive) liveTelemetry.liveOffsetMs.coerceAtLeast(0L) else 0L,
                playbackSpeed = WatchPartySyncEngine.clampPlaybackSpeed(liveTelemetry.playbackSpeed),
                activeContentId = descriptor.contentId,
                alternateContentId = alternateId,
                activeChannelKey = channelKey,
                activeTvgId = descriptor.tvgId,
                activeCategoryHint = descriptor.categoryHint
            )
            return WatchPartyHostCreateRoomParams(
                descriptor = descriptor,
                telemetry = verifiedTelemetry
            )
        }

        val inferredType = WatchPartyContentDescriptor.inferContentType(channel)
        val descriptor = WatchPartyContentDescriptor.fromChannel(channel, inferredType)
        val alternateId = WatchPartyContentDescriptor.alternateContentIdFor(channel, inferredType)
        val isLive = inferredType == WatchPartyContentType.LIVE_TV
        val safePlaying = if (belongsToChannel) liveTelemetry!!.isPlaying else true
        val safeSpeed = if (belongsToChannel) {
            WatchPartySyncEngine.clampPlaybackSpeed(liveTelemetry!!.playbackSpeed)
        } else {
            1.0f
        }
        val fallbackTelemetry = WatchPartyPlayerTelemetry(
            positionMs = 0L,
            durationMs = 0L,
            isPlaying = safePlaying,
            isLive = isLive,
            isDvrSupported = false,
            liveOffsetMs = 0L,
            playbackSpeed = safeSpeed,
            activeContentId = descriptor.contentId,
            isReady = false,
            isTimelineReady = false,
            isBuffering = belongsToChannel && liveTelemetry!!.isBuffering,
            isSeekable = !isLive,
            mediaGeneration = if (belongsToChannel) liveTelemetry!!.mediaGeneration else 0L,
            activeChannelKey = channelKey,
            alternateContentId = alternateId,
            activeTvgId = descriptor.tvgId,
            activeCategoryHint = descriptor.categoryHint
        )
        return WatchPartyHostCreateRoomParams(
            descriptor = descriptor,
            telemetry = fallbackTelemetry
        )
    }

    /**
     * Captures verified player telemetry for `createRoom` when the host is already playing [channel].
     */
    fun captureHostInitialTelemetry(channel: Channel): WatchPartyPlayerTelemetry =
        resolveHostCreateRoomParams(channel).telemetry

    fun shouldBlockGuestPlaybackControl(): Boolean {
        val state = stateProvider()
        return state.isInRoom && !state.isHost && !state.isRoomClosing
    }

    fun handleGuestControlAttempt(): Boolean {
        if (!shouldBlockGuestPlaybackControl()) return false
        onReportGuestControlBlocked()
        return true
    }

    /**
     * Called by `PlayerView` after the host performs a local Play, Pause, Seek, Live-Edge,
     * or Resume action on the player UI / media keys / PiP controls.
     */
    fun onHostPlayerAction(
        action: WatchPartyPlaybackAction,
        overridePositionMs: Long? = null,
        overrideIsPlaying: Boolean? = null,
        overrideLiveOffsetMs: Long? = null,
        overrideSpeed: Float? = null,
        content: WatchPartyContentDescriptor? = null
    ) {
        if (isSuppressingLocalEvents()) return
        val state = stateProvider()
        val roomId = state.activeRoomId ?: return
        if (!state.isHost || state.isRoomClosing || state.hostPremiumExpired) return

        val telemetry = playerTarget?.readTelemetry()
        val isLive = when {
            telemetry != null && WatchPartySyncEngine.isTelemetryVerifiedVod(telemetry) -> false
            telemetry != null && WatchPartySyncEngine.isTelemetryVerifiedLive(telemetry) -> true
            else -> (state.playbackState?.contentType ?: state.room?.parsedContentType) == WatchPartyContentType.LIVE_TV
        }
        val positionMs = (overridePositionMs ?: telemetry?.positionMs ?: 0L).coerceAtLeast(0L)
        val isPlaying = overrideIsPlaying ?: telemetry?.isPlaying ?: (action != WatchPartyPlaybackAction.PAUSE)
        val speed = WatchPartySyncEngine.clampPlaybackSpeed(
            overrideSpeed ?: telemetry?.playbackSpeed ?: 1.0f
        )
        val liveOffsetMs = if (isLive) {
            (overrideLiveOffsetMs ?: telemetry?.liveOffsetMs ?: 0L).coerceAtLeast(0L)
        } else {
            0L
        }

        val sourceContentId = content?.contentId?.ifBlank { null }
            ?: telemetry?.activeContentId?.ifBlank { null }
            ?: state.playbackState?.contentId?.ifBlank { null }
            ?: state.room?.contentId.orEmpty()

        coalescer.submit(
            WatchPartyPendingHostCommand(
                roomId = roomId,
                action = action,
                playbackPositionMs = positionMs,
                isPlaying = isPlaying,
                playbackSpeed = speed,
                liveOffsetMs = liveOffsetMs,
                content = content,
                sourceContentId = sourceContentId
            )
        )
    }

    /**
     * Called when the host switches to a different channel/VOD while in an active room.
     * Uses the exact same telemetry-first classification as `createRoom` and handles rapid
     * `A -> B -> A` switches cleanly.
     */
    fun onHostChannelChanged(channel: Channel) {
        activeHostChannel = channel
        if (isSuppressingLocalEvents()) return
        val state = stateProvider()
        val roomId = state.activeRoomId ?: return
        if (!state.isHost || state.isRoomClosing || state.hostPremiumExpired) return

        val params = resolveHostCreateRoomParams(channel)
        val descriptor = params.descriptor
        val telemetry = params.telemetry
        val currentRoomContentId = state.playbackState?.contentId?.ifBlank { state.room?.contentId }
            ?: state.room?.contentId.orEmpty()
        val effectiveKnownContentId = lastSubmittedHostContentId ?: currentRoomContentId
        if (effectiveKnownContentId == descriptor.contentId) return

        // If this channel switch is also correcting a misclassified type for the same channel,
        // mark the correction key so onMediaReady() will never emit a duplicate CONTENT_CHANGE.
        val isCrossTypeSelfCorrection = currentRoomContentId == telemetry.alternateContentId
        if (isCrossTypeSelfCorrection && telemetry.isReady && telemetry.isTimelineReady) {
            lastCorrectedContentKey = "$roomId:${channelKeyFor(channel)}:${descriptor.contentType.wireValue}"
        }

        lastSubmittedHostContentId = descriptor.contentId
        coalescer.submit(
            WatchPartyPendingHostCommand(
                roomId = roomId,
                action = WatchPartyPlaybackAction.CONTENT_CHANGE,
                playbackPositionMs = telemetry.positionMs,
                isPlaying = telemetry.isPlaying,
                playbackSpeed = telemetry.playbackSpeed,
                liveOffsetMs = if (descriptor.contentType == WatchPartyContentType.LIVE_TV) telemetry.liveOffsetMs else 0L,
                content = descriptor,
                sourceContentId = descriptor.contentId
            )
        )
    }

    /**
     * Unified handler for `WatchPartyDialog` Play/Pause buttons when the user is the host.
     * Applies the change directly to the local ExoPlayer (with feedback suppression) AND
     * sends real player telemetry through the single host command path.
     */
    fun onHostDialogPlaybackAction(
        action: WatchPartyPlaybackAction,
        shouldPlay: Boolean
    ) {
        val state = stateProvider()
        val roomId = state.activeRoomId ?: return
        if (!state.isHost || state.isRoomClosing || state.hostPremiumExpired) return

        val target = playerTarget
        if (target != null) {
            runWithFeedbackSuppression {
                if (shouldPlay) target.play() else target.pause()
            }
        }
        val telemetry = target?.readTelemetry()
        val isLive = when {
            telemetry != null && WatchPartySyncEngine.isTelemetryVerifiedVod(telemetry) -> false
            telemetry != null && WatchPartySyncEngine.isTelemetryVerifiedLive(telemetry) -> true
            else -> (state.playbackState?.contentType ?: state.room?.parsedContentType) == WatchPartyContentType.LIVE_TV
        }
        val positionMs = (telemetry?.positionMs ?: state.playbackState?.playbackPosition ?: 0L)
            .coerceAtLeast(0L)
        val liveOffsetMs = if (isLive) {
            (telemetry?.liveOffsetMs ?: state.playbackState?.liveOffset ?: 0L).coerceAtLeast(0L)
        } else {
            0L
        }
        val speed = WatchPartySyncEngine.clampPlaybackSpeed(
            telemetry?.playbackSpeed ?: state.playbackState?.playbackSpeed ?: 1.0f
        )
        val sourceContentId = telemetry?.activeContentId?.ifBlank { null }
            ?: state.playbackState?.contentId?.ifBlank { null }
            ?: state.room?.contentId.orEmpty()

        coalescer.submit(
            WatchPartyPendingHostCommand(
                roomId = roomId,
                action = action,
                playbackPositionMs = positionMs,
                isPlaying = shouldPlay,
                playbackSpeed = speed,
                liveOffsetMs = liveOffsetMs,
                sourceContentId = sourceContentId
            )
        )
    }

    /**
     * Called when `WatchPartyUiState.playbackState` or `resyncTriggerCount` updates.
     */
    fun onPlaybackStateUpdated() {
        val state = stateProvider()
        onActiveRoomChanged(state.activeRoomId)
        if (state.isRoomClosing || state.hostPremiumExpired) {
            coalescer.clear()
            deferredEntry = null
        }
        val roomId = state.activeRoomId ?: return
        if (state.isRoomClosing) return
        val incoming = state.playbackState ?: return

        // Strict roomId guard: reject stale cross-room state
        if (incoming.roomId.isNotBlank() && incoming.roomId != roomId) return

        if (state.isHost && lastSubmittedHostContentId == incoming.contentId) {
            lastSubmittedHostContentId = null
        }

        val resyncRequested = state.resyncTriggerCount != lastProcessedResyncTrigger
        if (resyncRequested) {
            lastProcessedResyncTrigger = state.resyncTriggerCount
        }
        if (state.isHost && !resyncRequested) return

        val target = playerTarget
        val nowMs = clockMs()

        // If a deferred channel switch is waiting for the NEW media generation to finish loading,
        // keep the generation barrier intact for commands targeting the SAME new content (updating
        // its sequence so the latest RTDB state applies on ready), and invalidate it only if the
        // host switched to a different content or the room changed.
        val pending = deferredEntry
        if (pending != null) {
            if (pending.roomId != roomId) {
                deferredEntry = null
            } else if (pending.minMediaGeneration > 0L) {
                val currentTelemetry = target?.readTelemetry()
                val stillWaitingForNewGeneration = currentTelemetry == null ||
                    !currentTelemetry.isReady ||
                    !currentTelemetry.isTimelineReady ||
                    currentTelemetry.mediaGeneration < pending.minMediaGeneration
                if (stillWaitingForNewGeneration) {
                    val samePendingContent = incoming.contentId.isBlank() ||
                        incoming.contentId == pending.contentId ||
                        (pending.alternateContentId.isNotBlank() && incoming.contentId == pending.alternateContentId)
                    if (samePendingContent) {
                        if (incoming.commandSequence >= pending.commandSequence) {
                            deferredEntry = pending.copy(commandSequence = incoming.commandSequence)
                        }
                        return
                    } else {
                        // Host switched to yet another channel while previous channel was still loading!
                        deferredEntry = null
                    }
                } else {
                    // New generation already arrived; stale deferred entry can be replaced by fresh evaluation.
                    deferredEntry = null
                }
            } else if (incoming.commandSequence > pending.commandSequence) {
                // Same-media buffering defer superseded by a newer RTDB command.
                deferredEntry = null
            }
        }

        // Guest has no active player open yet -> resolve local channel from descriptor first
        if (!state.isHost && (target == null || target.readTelemetry().activeContentId.isBlank())) {
            val descriptor = incoming.toContentDescriptor().let { desc ->
                if (desc.contentId.isNotBlank()) desc else state.room?.toContentDescriptor()
            }
            if (descriptor != null && descriptor.contentId.isNotBlank()) {
                val projectedPos = if (descriptor.contentType == WatchPartyContentType.VOD) {
                    WatchPartySyncEngine.computeProjectedVodPositionMs(
                        state = incoming,
                        serverTimeOffsetMs = state.serverTimeOffsetMs,
                        nowClientMs = nowMs
                    )
                } else {
                    incoming.playbackPosition.coerceAtLeast(0L)
                }
                val syntheticDecision = WatchPartySyncDecision.ContentChanged(
                    sequence = incoming.commandSequence,
                    descriptor = descriptor,
                    targetPositionMs = projectedPos,
                    shouldPlay = incoming.isPlaying,
                    playbackSpeed = WatchPartySyncEngine.clampPlaybackSpeed(incoming.playbackSpeed),
                    liveOffsetMs = incoming.liveOffset.coerceAtLeast(0L)
                )
                handleContentChangedDecision(
                    roomId = roomId,
                    incoming = incoming,
                    decision = syntheticDecision,
                    allowDuplicateReport = resyncRequested
                )
            }
            return
        }

        val activeTarget = target ?: return
        val telemetry = activeTarget.readTelemetry()
        val decision = onEvaluateTelemetry(telemetry, nowMs) ?: return
        applySyncDecision(
            roomId = roomId,
            incoming = incoming,
            target = activeTarget,
            telemetry = telemetry,
            decision = decision,
            allowDuplicateContentReport = resyncRequested
        )
    }

    /**
     * Called inside `PlayerView`'s existing periodic telemetry loop ONLY when this device is
     * an active guest. Keeps VOD temporary catch-up/slow-down speed converged back to the host's
     * base `playbackSpeed`, aligns paused VOD drift, and recovers from local buffering stalls
     * with anti-thrashing cooldowns.
     */
    fun onPeriodicGuestTelemetryTick() {
        val state = stateProvider()
        val roomId = state.activeRoomId ?: return
        if (state.isHost || state.isRoomClosing) return
        val incoming = state.playbackState ?: return
        if (incoming.roomId.isNotBlank() && incoming.roomId != roomId) return

        val target = playerTarget ?: return
        if (isSuppressingLocalEvents()) return
        if (!target.isMediaReadyForSeek()) return

        // If a deferred decision is still waiting and player is now ready, try applying it first.
        if (deferredEntry != null && deferredEntry?.roomId == roomId) {
            onMediaReady()
            return
        }

        val telemetry = target.readTelemetry()
        if (!telemetry.isReady || !telemetry.isTimelineReady) return

        if (incoming.contentId.isNotBlank() &&
            telemetry.activeContentId.isNotBlank() &&
            !WatchPartySyncEngine.isSameContent(incoming, telemetry)
        ) {
            onPlaybackStateUpdated()
            return
        }

        val isVodSession = WatchPartySyncEngine.isTelemetryVerifiedVod(telemetry) ||
            (incoming.contentType == WatchPartyContentType.VOD &&
                !WatchPartySyncEngine.isTelemetryVerifiedLive(telemetry))
        if (!isVodSession) {
            return
        }

        val nowMs = clockMs()
        val baseSpeed = WatchPartySyncEngine.clampPlaybackSpeed(incoming.playbackSpeed)
        val projectedMs = WatchPartySyncEngine.computeProjectedVodPositionMs(
            state = incoming,
            serverTimeOffsetMs = state.serverTimeOffsetMs,
            nowClientMs = nowMs,
            mediaDurationMs = telemetry.durationMs
        )
        val driftMs = projectedMs - telemetry.positionMs
        val absDriftMs = abs(driftMs)

        // Paused VOD: ensure paused, reset speed to baseSpeed, and correct position drift > deadband.
        if (!incoming.isPlaying) {
            val speedNeedsReset = temporarySpeedActive ||
                abs(target.getCurrentPlaybackSpeed() - baseSpeed) > 0.01f
            if (absDriftMs > WatchPartySyncEngine.DEADBAND_MS && canRunPeriodicHardSeek(nowMs)) {
                runWithFeedbackSuppression {
                    target.setPlaybackSpeed(baseSpeed)
                    target.seekTo(projectedMs)
                    target.pause()
                }
                lastPeriodicSeekAtMs = nowMs
                temporarySpeedActive = false
            } else if (telemetry.isPlaying || speedNeedsReset) {
                runWithFeedbackSuppression {
                    if (speedNeedsReset) target.setPlaybackSpeed(baseSpeed)
                    if (telemetry.isPlaying) target.pause()
                }
                temporarySpeedActive = false
            }
            return
        }

        when {
            absDriftMs <= WatchPartySyncEngine.DEADBAND_MS -> {
                val speedNeedsReset = temporarySpeedActive ||
                    abs(target.getCurrentPlaybackSpeed() - baseSpeed) > 0.01f
                if (speedNeedsReset || !telemetry.isPlaying) {
                    runWithFeedbackSuppression {
                        if (speedNeedsReset) target.setPlaybackSpeed(baseSpeed)
                        if (!telemetry.isPlaying) target.play()
                    }
                    temporarySpeedActive = false
                }
            }
            absDriftMs > WatchPartySyncEngine.HARD_SEEK_THRESHOLD_MS -> {
                if (!telemetry.isBuffering && canRunPeriodicHardSeek(nowMs)) {
                    runWithFeedbackSuppression {
                        target.setPlaybackSpeed(baseSpeed)
                        target.seekTo(projectedMs)
                        target.play()
                    }
                    lastPeriodicSeekAtMs = nowMs
                    temporarySpeedActive = false
                }
            }
            else -> {
                val multiplier = if (driftMs > 0L) {
                    WatchPartySyncEngine.SPEED_CATCH_UP_MULTIPLIER
                } else {
                    WatchPartySyncEngine.SPEED_SLOW_DOWN_MULTIPLIER
                }
                val targetNudge = WatchPartySyncEngine.clampPlaybackSpeed(baseSpeed * multiplier)
                if (!temporarySpeedActive ||
                    abs(target.getCurrentPlaybackSpeed() - targetNudge) > 0.01f ||
                    !telemetry.isPlaying
                ) {
                    runWithFeedbackSuppression {
                        target.setPlaybackSpeed(targetNudge)
                        if (!telemetry.isPlaying) target.play()
                    }
                    temporarySpeedActive = true
                }
            }
        }
    }

    /**
     * Called inside `PlayerView`'s existing `Player.Listener.onPlaybackStateChanged` when
     * `STATE_READY` is reached and the timeline is non-empty.
     *
     * - For the **host**: performs at most ONE correcting `CONTENT_CHANGE` if verified ready
     *   ExoPlayer timeline contradicts the room's static/pre-ready `contentType`.
     * - For a **guest**: verifies `roomId`, `mediaGeneration`, and target channel/content
     *   identity before consuming a deferred decision, then applies the latest valid RTDB state.
     */
    fun onMediaReady() {
        val state = stateProvider()
        val roomId = state.activeRoomId ?: return
        if (state.isRoomClosing) return

        if (state.isHost) {
            maybeCorrectHostRoomContentTypeOnReady(state, roomId)
            return
        }

        val pending = deferredEntry ?: return
        if (pending.roomId != roomId) {
            deferredEntry = null
            return
        }
        val target = playerTarget ?: return
        if (!target.isMediaReadyForSeek()) return

        val telemetry = target.readTelemetry()
        if (!telemetry.isReady || !telemetry.isTimelineReady) return

        // Race barrier #1: reject stale READY events from an earlier mediaLoadGeneration.
        if (pending.minMediaGeneration > 0L && telemetry.mediaGeneration < pending.minMediaGeneration) {
            return
        }

        // Race barrier #2: verify active channel / content identity matches the deferred target.
        if (pending.targetChannelKey.isNotBlank() &&
            telemetry.activeChannelKey.isNotBlank() &&
            telemetry.activeChannelKey != pending.targetChannelKey
        ) {
            return
        }

        val incoming = state.playbackState
        if (incoming != null && incoming.roomId.isNotBlank() && incoming.roomId != roomId) {
            deferredEntry = null
            return
        }

        if (pending.requireContentMatch &&
            pending.contentId.isNotBlank() &&
            telemetry.activeContentId.isNotBlank()
        ) {
            val matchesPending = telemetry.activeContentId == pending.contentId ||
                (pending.alternateContentId.isNotBlank() && telemetry.activeContentId == pending.alternateContentId) ||
                (telemetry.alternateContentId.isNotBlank() && telemetry.alternateContentId == pending.contentId)
            val matchesLatestIncoming = incoming != null &&
                WatchPartySyncEngine.isSameContent(incoming, telemetry)
            if (!matchesPending && !matchesLatestIncoming) {
                return
            }
        }

        deferredEntry = null

        val refreshedDecision = refreshDeferredDecision(pending.decision, incoming, state, telemetry)
        applySyncDecision(
            roomId = roomId,
            incoming = incoming,
            target = target,
            telemetry = telemetry,
            decision = refreshedDecision,
            allowDuplicateContentReport = false
        )
    }

    private fun maybeCorrectHostRoomContentTypeOnReady(
        state: WatchPartyUiState,
        roomId: String
    ) {
        if (state.hostPremiumExpired || isSuppressingLocalEvents()) return
        val hostChannel = activeHostChannel ?: return
        val target = playerTarget ?: return
        if (!target.isMediaReadyForSeek()) return

        val telemetry = target.readTelemetry()
        if (!telemetry.isReady || !telemetry.isTimelineReady) return
        if (!telemetryMatchesChannel(hostChannel, telemetry)) return

        val verifiedType = WatchPartyContentDescriptor.resolveEffectiveContentType(
            channel = hostChannel,
            telemetry = telemetry
        )
        val roomContentType = state.playbackState?.contentType
            ?: state.room?.parsedContentType
            ?: return
        if (verifiedType == roomContentType) return

        // Ensure the room currently refers to this same channel (not a different queued channel).
        val roomContentId = state.playbackState?.contentId?.ifBlank { state.room?.contentId }
            ?: state.room?.contentId.orEmpty()
        val expectedAlternateId = WatchPartyContentDescriptor.alternateContentIdFor(hostChannel, verifiedType)
        val expectedVerifiedDesc = WatchPartyContentDescriptor.fromChannel(hostChannel, verifiedType)
        if (roomContentId.isNotBlank() &&
            roomContentId != expectedAlternateId &&
            roomContentId != expectedVerifiedDesc.contentId
        ) {
            return
        }

        val correctionKey = "$roomId:${channelKeyFor(hostChannel)}:${verifiedType.wireValue}"
        if (lastCorrectedContentKey == correctionKey) return
        lastCorrectedContentKey = correctionKey

        lastSubmittedHostContentId = expectedVerifiedDesc.contentId
        coalescer.submit(
            WatchPartyPendingHostCommand(
                roomId = roomId,
                action = WatchPartyPlaybackAction.CONTENT_CHANGE,
                playbackPositionMs = telemetry.positionMs.coerceAtLeast(0L),
                isPlaying = telemetry.isPlaying,
                playbackSpeed = WatchPartySyncEngine.clampPlaybackSpeed(telemetry.playbackSpeed),
                liveOffsetMs = if (verifiedType == WatchPartyContentType.LIVE_TV) {
                    telemetry.liveOffsetMs.coerceAtLeast(0L)
                } else {
                    0L
                },
                content = expectedVerifiedDesc,
                sourceContentId = expectedVerifiedDesc.contentId
            )
        )
    }

    private fun refreshDeferredDecision(
        pending: WatchPartySyncDecision,
        incoming: WatchPartyPlaybackState?,
        state: WatchPartyUiState,
        telemetry: WatchPartyPlayerTelemetry
    ): WatchPartySyncDecision {
        if (incoming == null) return pending
        val effectiveSeq = maxOf(pending.sequence, incoming.commandSequence)
        val baseSpeed = WatchPartySyncEngine.clampPlaybackSpeed(incoming.playbackSpeed)

        // If the now-ready media is verified VOD, ALWAYS align using projected VOD position
        // (even if a legacy/misclassified room originally deferred SyncLiveEdge!).
        if (WatchPartySyncEngine.isTelemetryVerifiedVod(telemetry)) {
            val projected = WatchPartySyncEngine.computeProjectedVodPositionMs(
                state = incoming,
                serverTimeOffsetMs = state.serverTimeOffsetMs,
                nowClientMs = clockMs(),
                mediaDurationMs = telemetry.durationMs
            )
            return WatchPartySyncDecision.HardSeek(
                sequence = effectiveSeq,
                targetPositionMs = projected,
                shouldPlay = incoming.isPlaying,
                playbackSpeed = baseSpeed,
                driftMs = projected - telemetry.positionMs,
                reason = "ready_vod_align"
            )
        }

        if (pending is WatchPartySyncDecision.HardSeek &&
            incoming.contentType == WatchPartyContentType.VOD &&
            !WatchPartySyncEngine.isTelemetryVerifiedLive(telemetry)
        ) {
            val projected = WatchPartySyncEngine.computeProjectedVodPositionMs(
                state = incoming,
                serverTimeOffsetMs = state.serverTimeOffsetMs,
                nowClientMs = clockMs(),
                mediaDurationMs = telemetry.durationMs
            )
            return pending.copy(
                sequence = effectiveSeq,
                targetPositionMs = projected,
                shouldPlay = incoming.isPlaying,
                playbackSpeed = baseSpeed
            )
        }

        if (pending is WatchPartySyncDecision.SyncLiveEdge) {
            if (!telemetry.isDvrSupported && !incoming.isPlaying) {
                return WatchPartySyncDecision.ApplyState(
                    sequence = effectiveSeq,
                    shouldPlay = false,
                    playbackSpeed = 1.0f,
                    targetPositionMs = null
                )
            }
            val targetLiveOffset = if (telemetry.isDvrSupported) {
                incoming.liveOffset.coerceAtLeast(0L)
            } else {
                0L
            }
            return pending.copy(
                sequence = effectiveSeq,
                shouldPlay = incoming.isPlaying,
                supportsDvr = telemetry.isDvrSupported,
                targetLiveOffsetMs = targetLiveOffset,
                useLiveEdge = incoming.isPlaying && (!telemetry.isDvrSupported ||
                    targetLiveOffset <= WatchPartySyncEngine.LIVE_DRIFT_SEEK_THRESHOLD_MS)
            )
        }

        return pending
    }

    private fun applySyncDecision(
        roomId: String,
        incoming: WatchPartyPlaybackState?,
        target: WatchPartyPlayerTarget,
        telemetry: WatchPartyPlayerTelemetry,
        decision: WatchPartySyncDecision,
        allowDuplicateContentReport: Boolean
    ) {
        when (decision) {
            is WatchPartySyncDecision.IgnoreStale -> return

            is WatchPartySyncDecision.NoOp -> {
                if (temporarySpeedActive || abs(target.getCurrentPlaybackSpeed() - decision.resetSpeedTo) > 0.01f) {
                    runWithFeedbackSuppression {
                        target.setPlaybackSpeed(decision.resetSpeedTo)
                    }
                    temporarySpeedActive = false
                }
                onConsumeDecision(decision.sequence)
            }

            is WatchPartySyncDecision.ApplyState -> {
                if (decision.targetPositionMs != null && !target.isMediaReadyForSeek()) {
                    deferDecision(
                        roomId = roomId,
                        decision = decision,
                        contentId = incoming?.contentId ?: telemetry.activeContentId,
                        alternateContentId = telemetry.alternateContentId,
                        targetChannelKey = telemetry.activeChannelKey,
                        minMediaGeneration = 0L,
                        requireContentMatch = false
                    )
                    return
                }
                runWithFeedbackSuppression {
                    target.setPlaybackSpeed(decision.playbackSpeed)
                    decision.targetPositionMs?.let { target.seekTo(it) }
                    if (decision.shouldPlay) target.play() else target.pause()
                }
                if (decision.targetPositionMs != null) {
                    lastPeriodicSeekAtMs = clockMs()
                }
                temporarySpeedActive = false
                onConsumeDecision(decision.sequence)
            }

            is WatchPartySyncDecision.AdjustSpeed -> {
                runWithFeedbackSuppression {
                    target.setPlaybackSpeed(decision.adjustedSpeed)
                    if (decision.shouldPlay) target.play() else target.pause()
                }
                temporarySpeedActive = true
                onConsumeDecision(decision.sequence)
            }

            is WatchPartySyncDecision.HardSeek -> {
                if (!target.isMediaReadyForSeek()) {
                    deferDecision(
                        roomId = roomId,
                        decision = decision,
                        contentId = incoming?.contentId ?: telemetry.activeContentId,
                        alternateContentId = telemetry.alternateContentId,
                        targetChannelKey = telemetry.activeChannelKey,
                        minMediaGeneration = 0L,
                        requireContentMatch = false
                    )
                    return
                }
                runWithFeedbackSuppression {
                    target.setPlaybackSpeed(decision.playbackSpeed)
                    target.seekTo(decision.targetPositionMs)
                    if (decision.shouldPlay) target.play() else target.pause()
                }
                lastPeriodicSeekAtMs = clockMs()
                temporarySpeedActive = false
                onConsumeDecision(decision.sequence)
            }

            is WatchPartySyncDecision.SyncLiveEdge -> {
                if (!target.isMediaReadyForSeek()) {
                    deferDecision(
                        roomId = roomId,
                        decision = decision,
                        contentId = incoming?.contentId ?: telemetry.activeContentId,
                        alternateContentId = telemetry.alternateContentId,
                        targetChannelKey = telemetry.activeChannelKey,
                        minMediaGeneration = 0L,
                        requireContentMatch = false
                    )
                    return
                }
                // HARD SAFETY GUARD: NEVER execute seekToLiveEdge() on verified VOD media!
                if (WatchPartySyncEngine.isTelemetryVerifiedVod(telemetry)) {
                    val state = stateProvider()
                    val baseSpeed = WatchPartySyncEngine.clampPlaybackSpeed(incoming?.playbackSpeed ?: 1.0f)
                    val projected = if (incoming != null) {
                        WatchPartySyncEngine.computeProjectedVodPositionMs(
                            state = incoming,
                            serverTimeOffsetMs = state.serverTimeOffsetMs,
                            nowClientMs = clockMs(),
                            mediaDurationMs = telemetry.durationMs
                        )
                    } else {
                        null
                    }
                    runWithFeedbackSuppression {
                        target.setPlaybackSpeed(baseSpeed)
                        if (projected != null && abs(projected - telemetry.positionMs) > WatchPartySyncEngine.DEADBAND_MS) {
                            target.seekTo(projected)
                            lastPeriodicSeekAtMs = clockMs()
                        }
                        if (decision.shouldPlay) target.play() else target.pause()
                    }
                    temporarySpeedActive = false
                    onConsumeDecision(decision.sequence)
                    return
                }

                runWithFeedbackSuppression {
                    target.setPlaybackSpeed(1.0f)
                    if (!decision.supportsDvr) {
                        // Honest non-DVR Live TV: NEVER fabricate seekTo(pos) and NEVER jump to live edge on PAUSE
                        if (decision.shouldPlay && decision.useLiveEdge) {
                            target.seekToLiveEdge()
                        }
                    } else if (decision.shouldPlay && decision.useLiveEdge) {
                        target.seekToLiveEdge()
                    } else if (decision.targetLiveOffsetMs > WatchPartySyncEngine.LIVE_DRIFT_SEEK_THRESHOLD_MS) {
                        val liveEdgePositionMs = (telemetry.positionMs + telemetry.liveOffsetMs)
                            .coerceAtLeast(0L)
                        val dvrTargetMs = (liveEdgePositionMs - decision.targetLiveOffsetMs)
                            .coerceAtLeast(0L)
                        target.seekTo(dvrTargetMs)
                    }
                    if (decision.shouldPlay) target.play() else target.pause()
                }
                temporarySpeedActive = false
                onConsumeDecision(decision.sequence)
            }

            is WatchPartySyncDecision.ContentChanged -> {
                handleContentChangedDecision(
                    roomId = roomId,
                    incoming = incoming,
                    decision = decision,
                    allowDuplicateReport = allowDuplicateContentReport
                )
            }
        }
    }

    private fun handleContentChangedDecision(
        roomId: String,
        incoming: WatchPartyPlaybackState?,
        decision: WatchPartySyncDecision.ContentChanged,
        allowDuplicateReport: Boolean
    ) {
        val contentKey = "$roomId:${decision.descriptor.contentId}"
        val matchResult = WatchPartyLocalContentMatcher.match(
            descriptor = decision.descriptor,
            localChannels = localChannelsProvider()
        )
        when (matchResult) {
            is WatchPartyContentMatchResult.Matched -> {
                lastReportedContentKey = contentKey
                val matchedChannel = matchResult.channel
                val matchedInferredType = WatchPartyContentDescriptor.inferContentType(matchedChannel)
                val expectVodAfterLoad = decision.descriptor.contentType == WatchPartyContentType.VOD ||
                    matchedInferredType == WatchPartyContentType.VOD
                val postLoadDecision: WatchPartySyncDecision =
                    if (expectVodAfterLoad) {
                        WatchPartySyncDecision.HardSeek(
                            sequence = decision.sequence,
                            targetPositionMs = decision.targetPositionMs,
                            shouldPlay = decision.shouldPlay,
                            playbackSpeed = decision.playbackSpeed,
                            driftMs = 0L,
                            reason = "content_change_align"
                        )
                    } else {
                        WatchPartySyncDecision.SyncLiveEdge(
                            sequence = decision.sequence,
                            shouldPlay = decision.shouldPlay,
                            targetLiveOffsetMs = decision.liveOffsetMs,
                            useLiveEdge = decision.shouldPlay &&
                                decision.liveOffsetMs <= WatchPartySyncEngine.LIVE_DRIFT_SEEK_THRESHOLD_MS,
                            supportsDvr = false
                        )
                    }
                val currentGen = playerTarget?.readTelemetry()?.mediaGeneration ?: 0L
                val minNextGen = if (currentGen > 0L) currentGen + 1L else 0L
                val altId = WatchPartyContentDescriptor.alternateContentIdFor(
                    channel = matchedChannel,
                    primaryType = decision.descriptor.contentType
                )
                deferDecision(
                    roomId = roomId,
                    decision = postLoadDecision,
                    contentId = decision.descriptor.contentId,
                    alternateContentId = altId,
                    targetChannelKey = channelKeyFor(matchedChannel),
                    minMediaGeneration = minNextGen,
                    requireContentMatch = true
                )
                runWithFeedbackSuppression {
                    onOpenLocalChannel(
                        matchedChannel,
                        decision.targetPositionMs,
                        decision.shouldPlay
                    )
                }
                if (incoming != null) {
                    onConsumeDecision(decision.sequence)
                }
            }

            is WatchPartyContentMatchResult.Ambiguous -> {
                if (allowDuplicateReport || lastReportedContentKey != contentKey) {
                    lastReportedContentKey = contentKey
                    onReportAmbiguousContent(decision.descriptor.title.ifBlank { "Seçili Yayın" })
                }
                onConsumeDecision(decision.sequence)
            }

            WatchPartyContentMatchResult.NotFound -> {
                if (allowDuplicateReport || lastReportedContentKey != contentKey) {
                    lastReportedContentKey = contentKey
                    onReportContentUnavailable(decision.descriptor.title.ifBlank { "Seçili Yayın" })
                }
                onConsumeDecision(decision.sequence)
            }
        }
    }

    private fun deferDecision(
        roomId: String,
        decision: WatchPartySyncDecision,
        contentId: String,
        alternateContentId: String,
        targetChannelKey: String,
        minMediaGeneration: Long,
        requireContentMatch: Boolean
    ) {
        deferredEntry = DeferredSyncEntry(
            roomId = roomId,
            contentId = contentId,
            alternateContentId = alternateContentId,
            targetChannelKey = targetChannelKey,
            commandSequence = decision.sequence,
            minMediaGeneration = minMediaGeneration,
            requireContentMatch = requireContentMatch,
            decision = decision
        )
    }

    private fun canRunPeriodicHardSeek(nowMs: Long): Boolean {
        return lastPeriodicSeekAtMs == 0L || (nowMs - lastPeriodicSeekAtMs) >= PERIODIC_HARD_SEEK_COOLDOWN_MS
    }

    private fun channelKeyFor(channel: Channel): String {
        return if (channel.id > 0L) {
            "ch:${channel.id}"
        } else {
            "meta:${channel.tvgId?.trim().orEmpty()}:${WatchPartyContentDescriptor.normalizeTitle(channel.name)}"
        }
    }

    private fun telemetryMatchesChannel(
        channel: Channel,
        telemetry: WatchPartyPlayerTelemetry
    ): Boolean {
        if (telemetry.activeChannelKey.isNotBlank()) {
            return telemetry.activeChannelKey == channelKeyFor(channel)
        }
        if (telemetry.activeContentId.isNotBlank()) {
            val vodDesc = WatchPartyContentDescriptor.fromChannel(channel, WatchPartyContentType.VOD)
            val liveDesc = WatchPartyContentDescriptor.fromChannel(channel, WatchPartyContentType.LIVE_TV)
            return telemetry.activeContentId == vodDesc.contentId ||
                telemetry.activeContentId == liveDesc.contentId ||
                (telemetry.alternateContentId.isNotBlank() &&
                    (telemetry.alternateContentId == vodDesc.contentId ||
                        telemetry.alternateContentId == liveDesc.contentId))
        }
        return true
    }

    private inline fun runWithFeedbackSuppression(block: () -> Unit) {
        isApplyingRemoteDecision = true
        try {
            block()
        } finally {
            suppressLocalEventsUntilMs = clockMs() + suppressionWindowMs
            isApplyingRemoteDecision = false
        }
    }

    companion object {
        const val DEFAULT_SUPPRESSION_WINDOW_MS = 600L
        const val PERIODIC_HARD_SEEK_COOLDOWN_MS = 2_500L
    }
}

/**
 * Runtime facade held in `MainActivity` connecting [WatchPartyViewModel], the single `VideoPlayer`,
 * and `WatchPartyDialog` without creating extra ExoPlayer instances or duplicate listeners.
 */
class WatchPartyExoPlayerBridge(
    private val watchPartyViewModel: WatchPartyViewModel,
    scope: CoroutineScope,
    localChannelsProvider: () -> List<Channel>,
    onOpenLocalChannel: (Channel, Long, Boolean) -> Unit
) {
    val coordinator = WatchPartyPlayerCoordinator(
        scope = scope,
        stateProvider = { watchPartyViewModel.uiState.value },
        localChannelsProvider = localChannelsProvider,
        onSendHostCommand = { cmd ->
            watchPartyViewModel.sendHostPlaybackCommand(
                action = cmd.action,
                playbackPositionMs = cmd.playbackPositionMs,
                isPlaying = cmd.isPlaying,
                playbackSpeed = cmd.playbackSpeed,
                liveOffsetMs = cmd.liveOffsetMs,
                content = cmd.content,
                sourceContentId = cmd.sourceContentId
            )
        },
        onEvaluateTelemetry = { telemetry, nowMs ->
            watchPartyViewModel.evaluatePlayerTelemetry(telemetry, nowMs)
        },
        onConsumeDecision = { seq ->
            watchPartyViewModel.consumeSyncDecision(seq)
        },
        onOpenLocalChannel = onOpenLocalChannel,
        onReportContentUnavailable = { title ->
            watchPartyViewModel.reportContentUnavailable(title)
        },
        onReportAmbiguousContent = { title ->
            watchPartyViewModel.reportAmbiguousContent(title)
        },
        onReportGuestControlBlocked = {
            watchPartyViewModel.reportGuestControlBlocked()
        }
    )

    fun attachPlayerTarget(target: WatchPartyPlayerTarget) = coordinator.attachPlayerTarget(target)

    fun detachPlayerTarget(target: WatchPartyPlayerTarget) = coordinator.detachPlayerTarget(target)

    fun isGuestInActiveRoom(): Boolean = coordinator.shouldBlockGuestPlaybackControl()

    fun handleGuestControlAttempt(): Boolean = coordinator.handleGuestControlAttempt()

    fun isSuppressingLocalEvents(): Boolean = coordinator.isSuppressingLocalEvents()

    fun resolveHostCreateRoomParams(channel: Channel): WatchPartyHostCreateRoomParams =
        coordinator.resolveHostCreateRoomParams(channel)

    fun captureHostInitialTelemetry(channel: Channel): WatchPartyPlayerTelemetry =
        coordinator.captureHostInitialTelemetry(channel)

    fun onHostPlayerAction(
        action: WatchPartyPlaybackAction,
        overridePositionMs: Long? = null,
        overrideIsPlaying: Boolean? = null,
        overrideLiveOffsetMs: Long? = null,
        overrideSpeed: Float? = null,
        content: WatchPartyContentDescriptor? = null
    ) = coordinator.onHostPlayerAction(
        action = action,
        overridePositionMs = overridePositionMs,
        overrideIsPlaying = overrideIsPlaying,
        overrideLiveOffsetMs = overrideLiveOffsetMs,
        overrideSpeed = overrideSpeed,
        content = content
    )

    fun onHostDialogPlaybackAction(action: WatchPartyPlaybackAction, shouldPlay: Boolean) =
        coordinator.onHostDialogPlaybackAction(action, shouldPlay)

    fun onHostChannelChanged(channel: Channel) = coordinator.onHostChannelChanged(channel)

    fun onActiveRoomChanged(roomId: String?) = coordinator.onActiveRoomChanged(roomId)

    fun onPlaybackStateUpdated() = coordinator.onPlaybackStateUpdated()

    fun onPeriodicGuestTelemetryTick() = coordinator.onPeriodicGuestTelemetryTick()

    fun onPlayerReady() = coordinator.onMediaReady()

    fun dispose() = coordinator.dispose()
}
