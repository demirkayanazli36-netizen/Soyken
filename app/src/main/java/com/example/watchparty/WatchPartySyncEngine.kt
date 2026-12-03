package com.example.watchparty

import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Pure deterministic synchronization decision returned by [WatchPartySyncEngine].
 * Executed by the ExoPlayer adapter in Stage 4 without coupling sync math to Media3.
 */
sealed class WatchPartySyncDecision {
    abstract val sequence: Long

    data class IgnoreStale(
        override val sequence: Long,
        val lastAppliedSequence: Long
    ) : WatchPartySyncDecision()

    data class NoOp(
        override val sequence: Long,
        val driftMs: Long,
        val resetSpeedTo: Float = 1.0f
    ) : WatchPartySyncDecision()

    data class ContentChanged(
        override val sequence: Long,
        val descriptor: WatchPartyContentDescriptor,
        val targetPositionMs: Long,
        val shouldPlay: Boolean,
        val playbackSpeed: Float,
        val liveOffsetMs: Long
    ) : WatchPartySyncDecision()

    data class ApplyState(
        override val sequence: Long,
        val shouldPlay: Boolean,
        val playbackSpeed: Float,
        val targetPositionMs: Long? = null
    ) : WatchPartySyncDecision()

    data class AdjustSpeed(
        override val sequence: Long,
        val shouldPlay: Boolean,
        val adjustedSpeed: Float,
        val driftMs: Long
    ) : WatchPartySyncDecision()

    data class HardSeek(
        override val sequence: Long,
        val targetPositionMs: Long,
        val shouldPlay: Boolean,
        val playbackSpeed: Float,
        val driftMs: Long,
        val reason: String
    ) : WatchPartySyncDecision()

    data class SyncLiveEdge(
        override val sequence: Long,
        val shouldPlay: Boolean,
        val targetLiveOffsetMs: Long,
        val useLiveEdge: Boolean,
        val supportsDvr: Boolean
    ) : WatchPartySyncDecision()
}

/**
 * Deterministic synchronization engine for Soyken Play Watch Party.
 *
 * Guarantees:
 * - Strict monotonic `commandSequence` ordering (rejects duplicate/out-of-order commands).
 * - Server-clock-compensated VOD position projection using Firebase `.info/serverTimeOffset`.
 * - Smooth drift correction (0.95x–1.05x playback speed nudge) for moderate drift (`350ms..1800ms`)
 *   and hard seek only for large drift (`> 1800ms`), explicit `SEEK`, or reconnect `forceResync`.
 * - Honest Live TV handling: respects DVR availability and never fabricates seek/pause offsets
 *   on non-DVR live streams.
 */
object WatchPartySyncEngine {

    const val DEADBAND_MS = 350L
    const val HARD_SEEK_THRESHOLD_MS = 1_800L
    const val SPEED_CATCH_UP_MULTIPLIER = 1.05f
    const val SPEED_SLOW_DOWN_MULTIPLIER = 0.95f
    const val MIN_PLAYBACK_SPEED = 0.5f
    const val MAX_PLAYBACK_SPEED = 2.0f
    const val LIVE_DRIFT_SEEK_THRESHOLD_MS = 2_500L
    const val MAX_CLOCK_SKEW_CLAMP_MS = 60_000L
    const val MAX_PROJECTION_ELAPSED_MS = 6L * 60L * 60L * 1_000L

    fun clampPlaybackSpeed(speed: Float): Float {
        if (!speed.isFinite() || speed <= 0f) return 1.0f
        return speed.coerceIn(MIN_PLAYBACK_SPEED, MAX_PLAYBACK_SPEED)
    }

    /**
     * Computes the server-time-compensated target VOD playback position in milliseconds.
     */
    fun computeProjectedVodPositionMs(
        state: WatchPartyPlaybackState,
        serverTimeOffsetMs: Long,
        nowClientMs: Long,
        mediaDurationMs: Long = 0L
    ): Long {
        val basePos = state.playbackPosition.coerceAtLeast(0L)
        val speed = clampPlaybackSpeed(state.playbackSpeed)
        val projected = if (!state.isPlaying || state.serverTimestamp <= 0L) {
            basePos
        } else {
            val clampedOffset = serverTimeOffsetMs.coerceIn(
                -MAX_CLOCK_SKEW_CLAMP_MS,
                MAX_CLOCK_SKEW_CLAMP_MS
            )
            val estimatedServerNow = nowClientMs + clampedOffset
            val elapsedMs = (estimatedServerNow - state.serverTimestamp)
                .coerceIn(0L, MAX_PROJECTION_ELAPSED_MS)
            basePos + (elapsedMs * speed).roundToLong()
        }
        return if (mediaDurationMs > 0L) {
            projected.coerceIn(0L, mediaDurationMs)
        } else {
            projected.coerceAtLeast(0L)
        }
    }

    /**
     * Returns `true` ONLY when ExoPlayer is ready with a loaded non-live finite timeline.
     * Supports short VOD clips (no 15-second minimum duration threshold).
     */
    fun isTelemetryVerifiedVod(telemetry: WatchPartyPlayerTelemetry): Boolean {
        return telemetry.isReady &&
            telemetry.isTimelineReady &&
            !telemetry.isLive &&
            telemetry.durationMs > 0L
    }

    /**
     * Returns `true` ONLY when ExoPlayer is ready with a loaded live timeline
     * (including DVR-capable live streams even if `durationMs > 0` or `positionMs > 0`).
     */
    fun isTelemetryVerifiedLive(telemetry: WatchPartyPlayerTelemetry): Boolean {
        return telemetry.isReady &&
            telemetry.isTimelineReady &&
            telemetry.isLive
    }

    /**
     * Returns `true` when [telemetry] is already playing the same content as [incoming],
     * including safe `wp_live_tv_*` <-> `wp_vod_*` transitions for the exact same item
     * without equating unrelated items that happen to share a title.
     */
    fun isSameContent(
        incoming: WatchPartyPlaybackState,
        telemetry: WatchPartyPlayerTelemetry
    ): Boolean {
        if (incoming.contentId.isBlank() || telemetry.activeContentId.isBlank()) return false
        if (incoming.contentId == telemetry.activeContentId) return true
        if (telemetry.alternateContentId.isNotBlank() &&
            incoming.contentId == telemetry.alternateContentId
        ) {
            return WatchPartyContentDescriptor.areCrossTypeMetadataCompatible(
                incomingTvgId = incoming.tvgId,
                incomingCategoryHint = incoming.categoryHint,
                localTvgId = telemetry.activeTvgId,
                localCategoryHint = telemetry.activeCategoryHint
            )
        }
        return false
    }

    fun evaluate(
        incoming: WatchPartyPlaybackState,
        telemetry: WatchPartyPlayerTelemetry,
        lastAppliedSequence: Long,
        serverTimeOffsetMs: Long,
        forceResync: Boolean = false,
        nowClientMs: Long = System.currentTimeMillis()
    ): WatchPartySyncDecision {
        // 1. Reject stale or duplicate commands unless this is an explicit reconnect/manual resync
        if (!forceResync && incoming.commandSequence > 0L && incoming.commandSequence <= lastAppliedSequence) {
            return WatchPartySyncDecision.IgnoreStale(
                sequence = incoming.commandSequence,
                lastAppliedSequence = lastAppliedSequence
            )
        }

        val targetSpeed = clampPlaybackSpeed(incoming.playbackSpeed)

        // 2. Detect genuine content change (either explicit CONTENT_CHANGE to another item or
        // mismatched activeContentId). If the local player already has the same content loaded
        // (including a safe wp_live_tv_* <-> wp_vod_* type correction for the exact same media),
        // fall through to position/state sync instead of redundantly reloading media.
        val alreadyOnTargetContent = isSameContent(incoming, telemetry)
        val contentChanged = (incoming.action == WatchPartyPlaybackAction.CONTENT_CHANGE &&
            !alreadyOnTargetContent) ||
            (incoming.contentId.isNotBlank() &&
                telemetry.activeContentId.isNotBlank() &&
                !alreadyOnTargetContent)

        if (contentChanged) {
            val targetPos = if (incoming.contentType == WatchPartyContentType.VOD) {
                computeProjectedVodPositionMs(incoming, serverTimeOffsetMs, nowClientMs, 0L)
            } else {
                incoming.playbackPosition.coerceAtLeast(0L)
            }
            return WatchPartySyncDecision.ContentChanged(
                sequence = incoming.commandSequence,
                descriptor = incoming.toContentDescriptor(),
                targetPositionMs = targetPos,
                shouldPlay = incoming.isPlaying,
                playbackSpeed = targetSpeed,
                liveOffsetMs = incoming.liveOffset.coerceAtLeast(0L)
            )
        }

        // 3. Separate VOD vs Live TV sync using verified ready ExoPlayer timeline first.
        // - Verified ready VOD ALWAYS runs VOD sync (even for legacy/misclassified LIVE_TV rooms),
        //   preventing SyncLiveEdge / seekToDefaultPosition() rewind-to-start bugs.
        // - Verified ready Live TV ALWAYS runs Live TV sync (preserving DVR Live TV even on SEEK).
        // - Unready player NEVER hijacks a VOD room into Live TV sync due to temporary isLive=true.
        val telemetryVerifiedVod = isTelemetryVerifiedVod(telemetry)
        val telemetryVerifiedLive = isTelemetryVerifiedLive(telemetry)
        val shouldUseVodSync = when {
            telemetryVerifiedVod -> true
            telemetryVerifiedLive -> false
            incoming.contentType == WatchPartyContentType.VOD -> true
            else -> false
        }

        if (!shouldUseVodSync) {
            return evaluateLiveTv(
                incoming = incoming,
                telemetry = telemetry,
                forceResync = forceResync
            )
        }

        // 4. VOD synchronization (projected position + speed nudge + hard seek)
        val projectedMs = computeProjectedVodPositionMs(
            state = incoming,
            serverTimeOffsetMs = serverTimeOffsetMs,
            nowClientMs = nowClientMs,
            mediaDurationMs = telemetry.durationMs
        )
        val driftMs = projectedMs - telemetry.positionMs
        val absDriftMs = abs(driftMs)

        if (forceResync) {
            return WatchPartySyncDecision.HardSeek(
                sequence = incoming.commandSequence,
                targetPositionMs = projectedMs,
                shouldPlay = incoming.isPlaying,
                playbackSpeed = targetSpeed,
                driftMs = driftMs,
                reason = "reconnect_resync"
            )
        }

        if (incoming.action == WatchPartyPlaybackAction.SEEK) {
            return WatchPartySyncDecision.HardSeek(
                sequence = incoming.commandSequence,
                targetPositionMs = projectedMs,
                shouldPlay = incoming.isPlaying,
                playbackSpeed = targetSpeed,
                driftMs = driftMs,
                reason = "host_seek"
            )
        }

        if (!incoming.isPlaying) {
            return if (absDriftMs > DEADBAND_MS) {
                WatchPartySyncDecision.HardSeek(
                    sequence = incoming.commandSequence,
                    targetPositionMs = projectedMs,
                    shouldPlay = false,
                    playbackSpeed = targetSpeed,
                    driftMs = driftMs,
                    reason = "host_pause_align"
                )
            } else {
                WatchPartySyncDecision.ApplyState(
                    sequence = incoming.commandSequence,
                    shouldPlay = false,
                    playbackSpeed = targetSpeed,
                    targetPositionMs = null
                )
            }
        }

        if (absDriftMs > HARD_SEEK_THRESHOLD_MS) {
            return WatchPartySyncDecision.HardSeek(
                sequence = incoming.commandSequence,
                targetPositionMs = projectedMs,
                shouldPlay = true,
                playbackSpeed = targetSpeed,
                driftMs = driftMs,
                reason = "large_drift"
            )
        }

        if (absDriftMs > DEADBAND_MS) {
            val multiplier = if (driftMs > 0L) {
                SPEED_CATCH_UP_MULTIPLIER
            } else {
                SPEED_SLOW_DOWN_MULTIPLIER
            }
            val nudgedSpeed = clampPlaybackSpeed(targetSpeed * multiplier)
            return WatchPartySyncDecision.AdjustSpeed(
                sequence = incoming.commandSequence,
                shouldPlay = true,
                adjustedSpeed = nudgedSpeed,
                driftMs = driftMs
            )
        }

        val playStateDiffers = telemetry.isPlaying != incoming.isPlaying
        val speedDiffers = abs(telemetry.playbackSpeed - targetSpeed) > 0.01f
        return if (playStateDiffers || speedDiffers) {
            WatchPartySyncDecision.ApplyState(
                sequence = incoming.commandSequence,
                shouldPlay = incoming.isPlaying,
                playbackSpeed = targetSpeed,
                targetPositionMs = null
            )
        } else {
            WatchPartySyncDecision.NoOp(
                sequence = incoming.commandSequence,
                driftMs = driftMs,
                resetSpeedTo = targetSpeed
            )
        }
    }

    private fun evaluateLiveTv(
        incoming: WatchPartyPlaybackState,
        telemetry: WatchPartyPlayerTelemetry,
        forceResync: Boolean
    ): WatchPartySyncDecision {
        val targetOffsetMs = incoming.liveOffset.coerceAtLeast(0L)

        // Without DVR support, respect PAUSE without jumping to live edge, and align to live edge
        // only when actively playing / resuming / resyncing.
        if (!telemetry.isDvrSupported) {
            if (!incoming.isPlaying) {
                return WatchPartySyncDecision.ApplyState(
                    sequence = incoming.commandSequence,
                    shouldPlay = false,
                    playbackSpeed = 1.0f,
                    targetPositionMs = null
                )
            }
            val needsLiveEdgeJump = forceResync ||
                !telemetry.isPlaying ||
                incoming.action == WatchPartyPlaybackAction.RESUME
            return WatchPartySyncDecision.SyncLiveEdge(
                sequence = incoming.commandSequence,
                shouldPlay = true,
                targetLiveOffsetMs = 0L,
                useLiveEdge = needsLiveEdgeJump || targetOffsetMs <= LIVE_DRIFT_SEEK_THRESHOLD_MS,
                supportsDvr = false
            )
        }

        // With DVR support, align within the DVR offset window when drift exceeds threshold.
        val liveDriftMs = abs(targetOffsetMs - telemetry.liveOffsetMs.coerceAtLeast(0L))
        val shouldJump = forceResync ||
            incoming.action == WatchPartyPlaybackAction.SEEK ||
            liveDriftMs > LIVE_DRIFT_SEEK_THRESHOLD_MS

        if (shouldJump) {
            val useLiveEdge = incoming.isPlaying && targetOffsetMs <= LIVE_DRIFT_SEEK_THRESHOLD_MS
            if (!incoming.isPlaying && targetOffsetMs <= LIVE_DRIFT_SEEK_THRESHOLD_MS && !forceResync) {
                return WatchPartySyncDecision.ApplyState(
                    sequence = incoming.commandSequence,
                    shouldPlay = false,
                    playbackSpeed = 1.0f,
                    targetPositionMs = null
                )
            }
            return WatchPartySyncDecision.SyncLiveEdge(
                sequence = incoming.commandSequence,
                shouldPlay = incoming.isPlaying,
                targetLiveOffsetMs = targetOffsetMs,
                useLiveEdge = useLiveEdge,
                supportsDvr = true
            )
        }

        return if (telemetry.isPlaying != incoming.isPlaying) {
            WatchPartySyncDecision.ApplyState(
                sequence = incoming.commandSequence,
                shouldPlay = incoming.isPlaying,
                playbackSpeed = 1.0f,
                targetPositionMs = null
            )
        } else {
            WatchPartySyncDecision.NoOp(
                sequence = incoming.commandSequence,
                driftMs = liveDriftMs,
                resetSpeedTo = 1.0f
            )
        }
    }
}
