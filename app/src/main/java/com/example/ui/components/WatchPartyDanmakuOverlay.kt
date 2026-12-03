package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.SoykenGold
import com.example.watchparty.ActiveDanmakuSlot
import com.example.watchparty.DanmakuPosition
import com.example.watchparty.WatchPartyChatPreferences
import com.example.watchparty.WatchPartyDanmakuItem
import com.example.watchparty.WatchPartyDanmakuScheduler

/**
 * High-performance Compose Danmaku (bullet-chat) overlay for Watch Party video playback.
 *
 * Performance & Safety invariants:
 * - Zero Firebase queries on animation frames (pure in-memory scheduler).
 * - Animates via GPU-composited `graphicsLayer { translationX = ... }` with zero layout passes per frame.
 * - Idle loop stops completely when no messages are active or queued (zero idle CPU).
 * - Max 3 non-overlapping horizontal lanes managed by [WatchPartyDanmakuScheduler].
 * - Continues animating smoothly even when ExoPlayer is paused (uses Compose frame clock).
 * - Strictly hidden in PiP, Mini-Player, when Danmaku is disabled, or while Chat Panel is open.
 * - Respects player controls, bottom subtitle/timeline safe area, and Android TV overscan margins.
 */
@Composable
fun WatchPartyDanmakuOverlay(
    roomId: String?,
    queuedItems: List<WatchPartyDanmakuItem>,
    preferences: WatchPartyChatPreferences,
    areControlsVisible: Boolean,
    isChatPanelOpen: Boolean,
    isInPipMode: Boolean,
    isMiniPlayer: Boolean,
    isTvDevice: Boolean,
    onConsumeQueuedItems: (Set<String>) -> Unit,
    modifier: Modifier = Modifier
) {
    val isVisible = !roomId.isNullOrBlank() &&
        preferences.danmakuEnabled &&
        !isChatPanelOpen &&
        !isInPipMode &&
        !isMiniPlayer

    val scheduler = remember { WatchPartyDanmakuScheduler() }
    var activeSlots by remember { mutableStateOf<List<ActiveDanmakuSlot>>(emptyList()) }
    var frameClockMs by remember { mutableLongStateOf(0L) }
    var isTickerNeeded by remember { mutableStateOf(false) }

    val latestDurationMs by rememberUpdatedState(preferences.speed.durationMs)
    val latestOnConsume by rememberUpdatedState(onConsumeQueuedItems)

    // Clear all active & pending animations immediately on room switch, leave, disable, PiP, or panel open.
    LaunchedEffect(roomId, isVisible) {
        if (!isVisible) {
            scheduler.clear()
            activeSlots = emptyList()
            isTickerNeeded = false
        }
    }

    // Reset scheduler when roomId changes even if still visible
    LaunchedEffect(roomId) {
        scheduler.clear()
        activeSlots = emptyList()
        isTickerNeeded = false
    }

    // Ingest newly arrived messages from ViewModel's bounded queue and mark consumed immediately.
    LaunchedEffect(queuedItems, isVisible, roomId) {
        if (!isVisible || queuedItems.isEmpty()) return@LaunchedEffect
        val filteredForRoom = queuedItems.filter { it.roomId.isBlank() || it.roomId == roomId }
        if (filteredForRoom.isNotEmpty()) {
            val acceptedIds = scheduler.enqueueAll(filteredForRoom)
            if (acceptedIds.isNotEmpty()) {
                latestOnConsume(acceptedIds)
            }
            if (scheduler.hasWork()) {
                isTickerNeeded = true
            }
        }
    }

    // Single frame-synchronized animation driver — active ONLY while messages are in flight or queued.
    LaunchedEffect(isVisible, isTickerNeeded) {
        if (!isVisible || !isTickerNeeded) return@LaunchedEffect
        while (scheduler.hasWork()) {
            val nowMs = withFrameNanos { frameNanos -> frameNanos / 1_000_000L }
            val slotsChanged = scheduler.step(nowMs = nowMs, durationMs = latestDurationMs)
            frameClockMs = nowMs
            if (slotsChanged) {
                activeSlots = scheduler.activeSnapshot()
            }
        }
        activeSlots = emptyList()
        isTickerNeeded = false
    }

    if (!isVisible || activeSlots.isEmpty()) return

    val density = LocalDensity.current
    val opacity = preferences.clampedOpacity
    val laneHeightDp: Dp = when (preferences.textSize) {
        com.example.watchparty.DanmakuTextSize.SMALL -> 32.dp
        com.example.watchparty.DanmakuTextSize.NORMAL -> 36.dp
        com.example.watchparty.DanmakuTextSize.LARGE -> 42.dp
    }
    val laneGapDp = 6.dp
    val totalTrackHeight = (laneHeightDp * WatchPartyDanmakuScheduler.MAX_DANMAKU_LANES) +
        (laneGapDp * (WatchPartyDanmakuScheduler.MAX_DANMAKU_LANES - 1))

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .clipToBounds()
            .testTag("watch_party_danmaku_overlay")
    ) {
        val containerWidthPx = with(density) { maxWidth.toPx() }
        val tvHorizontalSafe = if (isTvDevice) 24.dp else 0.dp
        val tvTopSafe = if (isTvDevice) 18.dp else 8.dp
        val compactPlayer = maxHeight < 260.dp

        val topBandPadding = when {
            areControlsVisible && compactPlayer -> 48.dp
            areControlsVisible -> 62.dp
            else -> tvTopSafe
        }

        val bandAlignment = when (preferences.position) {
            DanmakuPosition.TOP -> Alignment.TopCenter
            DanmakuPosition.CENTER -> Alignment.Center
        }

        // Keep center band safely above bottom subtitle & timeline region (~bottom 32%)
        val bandModifier = when (preferences.position) {
            DanmakuPosition.TOP -> Modifier
                .align(bandAlignment)
                .fillMaxWidth()
                .padding(top = topBandPadding, start = tvHorizontalSafe, end = tvHorizontalSafe)
                .height(totalTrackHeight)
            DanmakuPosition.CENTER -> Modifier
                .align(bandAlignment)
                .fillMaxWidth()
                .padding(
                    start = tvHorizontalSafe,
                    end = tvHorizontalSafe,
                    bottom = if (compactPlayer) 26.dp else 52.dp
                )
                .height(totalTrackHeight)
        }

        Box(
            modifier = bandModifier.clipToBounds()
        ) {
            for (slot in activeSlots) {
                key(slot.item.id) {
                    val laneOffsetY = (laneHeightDp + laneGapDp) * slot.lane
                    val estimatedWidthPx = with(density) {
                        val approxChars = slot.item.senderName.length + slot.item.displayText.length + 6
                        (approxChars * (preferences.textSize.messageSp * 0.62f) + 44f).dp.toPx()
                    }

                    DanmakuCapsule(
                        item = slot.item,
                        textSize = preferences.textSize,
                        opacity = opacity,
                        modifier = Modifier
                            .offset(y = laneOffsetY)
                            .onSizeChanged { measured ->
                                if (measured.width > 0) {
                                    scheduler.updateMeasuredWidth(slot.item.id, measured.width.toFloat())
                                }
                            }
                            .graphicsLayer {
                                translationX = slot.translationXAt(
                                    nowMs = frameClockMs,
                                    containerWidthPx = containerWidthPx,
                                    estimatedPillWidthPx = estimatedWidthPx
                                )
                                alpha = opacity
                            }
                    )
                }
            }
        }
    }
}

@Composable
private fun DanmakuCapsule(
    item: WatchPartyDanmakuItem,
    textSize: com.example.watchparty.DanmakuTextSize,
    opacity: Float,
    modifier: Modifier = Modifier
) {
    val bgColor = if (item.isHost) {
        Color(0xFF281F09).copy(alpha = (0.86f * opacity).coerceIn(0.32f, 0.92f))
    } else {
        Color(0xFF0E1018).copy(alpha = (0.76f * opacity).coerceIn(0.28f, 0.86f))
    }
    val borderColor = if (item.isHost) {
        SoykenGold.copy(alpha = 0.85f)
    } else {
        Color.White.copy(alpha = 0.16f)
    }

    Surface(
        modifier = modifier.testTag("watch_party_danmaku_pill"),
        shape = RoundedCornerShape(18.dp),
        color = bgColor,
        border = BorderStroke(if (item.isHost) 1.2.dp else 0.8.dp, borderColor),
        tonalElevation = 0.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Start
        ) {
            if (item.isHost) {
                Box(
                    modifier = Modifier
                        .size(16.dp)
                        .clip(CircleShape)
                        .background(SoykenGold.copy(alpha = 0.22f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Star,
                        contentDescription = null,
                        tint = SoykenGold,
                        modifier = Modifier.size(11.dp)
                    )
                }
                Spacer(modifier = Modifier.width(5.dp))
            }

            Text(
                text = "${item.senderName}:",
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = textSize.senderSp.sp,
                    fontWeight = FontWeight.ExtraBold
                ),
                color = if (item.isHost) SoykenGold else Color(0xFFA9C4FF),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )

            Spacer(modifier = Modifier.width(6.dp))

            Text(
                text = item.displayText,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontSize = textSize.messageSp.sp,
                    fontWeight = if (item.isHost) FontWeight.SemiBold else FontWeight.Medium
                ),
                color = if (item.isHost) Color(0xFFFFF8E1) else Color(0xFFF5F5F7),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}
