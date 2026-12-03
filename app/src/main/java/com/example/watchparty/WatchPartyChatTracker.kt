package com.example.watchparty

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class WatchPartyDanmakuItem(
    val id: String,
    val roomId: String,
    val senderUid: String,
    val senderName: String,
    val displayText: String,
    val isHost: Boolean,
    val createdAtMillis: Long
)

object WatchPartyDanmakuFormatter {
    const val MAX_OVERLAY_TEXT_CHARS = 88
    const val MAX_OVERLAY_SENDER_CHARS = 22
    private val WHITESPACE_COLLAPSE_REGEX = Regex("""\s+""")

    /**
     * Produces a single-line, safely truncated overlay snippet for Danmaku display
     * while preserving full text inside the Watch Party chat panel.
     */
    fun truncateForOverlay(rawText: String, maxChars: Int = MAX_OVERLAY_TEXT_CHARS): String {
        val collapsed = rawText
            .replace("\r\n", " ")
            .replace('\n', ' ')
            .replace('\r', ' ')
            .replace(WHITESPACE_COLLAPSE_REGEX, " ")
            .trim()
        if (collapsed.isEmpty()) return ""
        val safeLimit = maxChars.coerceAtLeast(8)
        if (collapsed.length <= safeLimit) return collapsed
        val cutIndex = findSafeCodePointBoundary(collapsed, safeLimit - 1)
        return collapsed.substring(0, cutIndex).trimEnd() + "…"
    }

    fun truncateSenderName(rawName: String, maxChars: Int = MAX_OVERLAY_SENDER_CHARS): String {
        val clean = rawName.replace(WHITESPACE_COLLAPSE_REGEX, " ").trim()
        if (clean.isEmpty()) return "İzleyici"
        if (clean.length <= maxChars) return clean
        val cutIndex = findSafeCodePointBoundary(clean, maxChars - 1)
        return clean.substring(0, cutIndex).trimEnd() + "…"
    }

    fun formatTimestampHHmm(epochMillis: Long): String {
        if (epochMillis <= 0L) return ""
        return runCatching {
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epochMillis))
        }.getOrDefault("")
    }

    private fun findSafeCodePointBoundary(text: String, targetEnd: Int): Int {
        val bounded = targetEnd.coerceIn(0, text.length)
        return if (bounded > 0 && bounded < text.length && Character.isHighSurrogate(text[bounded - 1])) {
            bounded - 1
        } else {
            bounded
        }
    }
}

data class WatchPartyChatSnapshotOutcome(
    val deduplicatedMessages: List<WatchPartyChatMessage>,
    val unreadCount: Int,
    val danmakuQueue: List<WatchPartyDanmakuItem>,
    val newlyEnqueuedDanmaku: List<WatchPartyDanmakuItem>
)

/**
 * Pure, deterministic state tracker for Watch Party chat deduplication, unread badges,
 * initial-history suppression, reconnect deduplication, and bounded Danmaku queuing.
 *
 * Architectural invariants:
 * - Consumes messages exclusively from the existing single Firestore listener in
 *   [WatchPartySessionController] (never opens a second Firebase listener).
 * - Deduplicates strictly by `messageId` (with deterministic fallback key if blank).
 * - Suppresses ALL messages present in the initial room snapshot from unread & Danmaku.
 * - Preserves seen `messageId`s across transient reconnects for the same `(roomId, uid)` so
 *   re-emitted historical snapshots never replay old messages.
 * - Filters out messages not belonging to the active `roomId`.
 * - Suppresses own messages from unread count and default Danmaku overlay.
 * - Suppresses duplicate Danmaku & unread increments while the chat panel or dialog is open.
 * - Bounds the Danmaku animation queue to [MAX_DANMAKU_QUEUE_SIZE] to prevent memory growth.
 */
class WatchPartyChatTracker(
    private val maxQueueSize: Int = MAX_DANMAKU_QUEUE_SIZE,
    private val maxSeenIds: Int = MAX_SEEN_IDS
) {
    private var boundRoomId: String? = null
    private var boundUserUid: String? = null
    private var hasReceivedInitialSnapshot: Boolean = false
    private val seenMessageIds = LinkedHashSet<String>()
    private var unreadCount: Int = 0
    private val pendingDanmaku = ArrayDeque<WatchPartyDanmakuItem>()

    fun bindRoom(roomId: String, currentUid: String?) {
        if (boundRoomId == roomId && boundUserUid == currentUid) {
            return
        }
        reset()
        boundRoomId = roomId
        boundUserUid = currentUid
    }

    fun reset() {
        boundRoomId = null
        boundUserUid = null
        hasReceivedInitialSnapshot = false
        seenMessageIds.clear()
        unreadCount = 0
        pendingDanmaku.clear()
    }

    fun markAllReadAndClearDanmaku() {
        unreadCount = 0
        pendingDanmaku.clear()
    }

    fun clearDanmakuQueue() {
        pendingDanmaku.clear()
    }

    fun currentUnreadCount(): Int = unreadCount

    fun currentDanmakuQueue(): List<WatchPartyDanmakuItem> = pendingDanmaku.toList()

    fun consumeDanmaku(ids: Set<String>): List<WatchPartyDanmakuItem> {
        if (ids.isEmpty()) return pendingDanmaku.toList()
        val iterator = pendingDanmaku.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().id in ids) {
                iterator.remove()
            }
        }
        return pendingDanmaku.toList()
    }

    fun onMessagesSnapshot(
        roomId: String,
        hostUid: String?,
        rawMessages: List<WatchPartyChatMessage>,
        currentUid: String?,
        isChatUiOpen: Boolean,
        isDanmakuEnabled: Boolean,
        isInPipMode: Boolean
    ): WatchPartyChatSnapshotOutcome {
        if (roomId.isBlank()) {
            return WatchPartyChatSnapshotOutcome(
                deduplicatedMessages = emptyList(),
                unreadCount = 0,
                danmakuQueue = emptyList(),
                newlyEnqueuedDanmaku = emptyList()
            )
        }

        if (boundRoomId != roomId || boundUserUid != currentUid) {
            bindRoom(roomId = roomId, currentUid = currentUid)
        }

        // Strict active-room filter + messageId deduplication preserving chronological order.
        val deduped = ArrayList<WatchPartyChatMessage>(rawMessages.size)
        val snapshotKeys = HashSet<String>(rawMessages.size)
        for (msg in rawMessages) {
            if (msg.roomId.isNotBlank() && msg.roomId != roomId) continue
            val key = canonicalMessageKey(msg, roomId)
            if (snapshotKeys.add(key)) {
                deduped.add(msg)
            }
        }

        if (!hasReceivedInitialSnapshot) {
            hasReceivedInitialSnapshot = true
            for (msg in deduped) {
                rememberSeenKey(canonicalMessageKey(msg, roomId))
            }
            return WatchPartyChatSnapshotOutcome(
                deduplicatedMessages = deduped,
                unreadCount = unreadCount,
                danmakuQueue = pendingDanmaku.toList(),
                newlyEnqueuedDanmaku = emptyList()
            )
        }

        val newlyEnqueued = mutableListOf<WatchPartyDanmakuItem>()
        for (msg in deduped) {
            val key = canonicalMessageKey(msg, roomId)
            if (!seenMessageIds.contains(key)) {
                rememberSeenKey(key)

                val isOwnMessage = !currentUid.isNullOrBlank() && msg.senderUid == currentUid
                if (isOwnMessage) {
                    continue
                }

                if (!isChatUiOpen) {
                    unreadCount = (unreadCount + 1).coerceAtMost(MAX_UNREAD_COUNT)
                }

                val shouldShowDanmaku = isDanmakuEnabled && !isChatUiOpen && !isInPipMode
                if (shouldShowDanmaku) {
                    val overlayText = WatchPartyDanmakuFormatter.truncateForOverlay(msg.text)
                    if (overlayText.isNotEmpty()) {
                        val isHostSender = msg.senderRole.equals(WatchPartyRole.HOST.wireValue, ignoreCase = true) ||
                            (!hostUid.isNullOrBlank() && msg.senderUid == hostUid)
                        val item = WatchPartyDanmakuItem(
                            id = key,
                            roomId = roomId,
                            senderUid = msg.senderUid,
                            senderName = WatchPartyDanmakuFormatter.truncateSenderName(msg.senderName),
                            displayText = overlayText,
                            isHost = isHostSender,
                            createdAtMillis = msg.createdAtMillis
                        )
                        enqueueBounded(item)
                        newlyEnqueued.add(item)
                    }
                }
            }
        }

        if (isChatUiOpen) {
            unreadCount = 0
            pendingDanmaku.clear()
        } else if (!isDanmakuEnabled || isInPipMode) {
            pendingDanmaku.clear()
        }

        return WatchPartyChatSnapshotOutcome(
            deduplicatedMessages = deduped,
            unreadCount = unreadCount,
            danmakuQueue = pendingDanmaku.toList(),
            newlyEnqueuedDanmaku = newlyEnqueued
        )
    }

    private fun enqueueBounded(item: WatchPartyDanmakuItem) {
        if (pendingDanmaku.any { it.id == item.id }) return
        while (pendingDanmaku.size >= maxQueueSize) {
            // Prefer keeping host messages when shedding load under burst traffic
            val firstNonHostIdx = pendingDanmaku.indexOfFirst { !it.isHost }
            if (firstNonHostIdx >= 0) {
                pendingDanmaku.removeAt(firstNonHostIdx)
            } else {
                pendingDanmaku.removeFirst()
            }
        }
        pendingDanmaku.addLast(item)
    }

    private fun rememberSeenKey(key: String) {
        if (seenMessageIds.add(key)) {
            while (seenMessageIds.size > maxSeenIds) {
                val oldest = seenMessageIds.iterator().next()
                seenMessageIds.remove(oldest)
            }
        }
    }

    companion object {
        const val MAX_DANMAKU_QUEUE_SIZE = 24
        const val MAX_SEEN_IDS = 500
        const val MAX_UNREAD_COUNT = 999

        fun canonicalMessageKey(msg: WatchPartyChatMessage, fallbackRoomId: String): String {
            val cleanId = msg.id.trim()
            if (cleanId.isNotEmpty()) return cleanId
            val effectiveRoom = msg.roomId.ifBlank { fallbackRoomId }
            return "fallback:$effectiveRoom:${msg.senderUid}:${msg.createdAtMillis}:${msg.text.hashCode()}"
        }
    }
}

/**
 * Active on-screen Danmaku animation entry assigned to a collision-free horizontal lane (`0..2`).
 */
data class ActiveDanmakuSlot(
    val item: WatchPartyDanmakuItem,
    val lane: Int,
    val startTimeMs: Long,
    val durationMs: Long,
    val measuredWidthPx: Float = 0f
) {
    fun progressAt(nowMs: Long): Float {
        if (durationMs <= 0L) return 1f
        return ((nowMs - startTimeMs).toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
    }

    fun isFinishedAt(nowMs: Long): Boolean = nowMs - startTimeMs >= durationMs

    fun translationXAt(nowMs: Long, containerWidthPx: Float, estimatedPillWidthPx: Float): Float {
        val pillWidth = if (measuredWidthPx > 0f) measuredWidthPx else estimatedPillWidthPx
        val totalDistance = containerWidthPx + pillWidth
        val progress = progressAt(nowMs)
        return containerWidthPx - (totalDistance * progress)
    }
}

/**
 * Pure 3-lane non-overlapping Danmaku scheduler.
 *
 * Guarantees:
 * - At most [maxLanes] (default 3) simultaneous Danmaku rows on screen.
 * - At most 1 active message per lane at a time (or strictly non-overlapping spacing),
 *   so messages NEVER collide vertically or horizontally even under burst traffic.
 * - Works identically whether video playback is playing or paused because it advances
 *   strictly on monotonic frame time (`nowMs`).
 */
class WatchPartyDanmakuScheduler(
    val maxLanes: Int = MAX_DANMAKU_LANES,
    val maxPendingQueueSize: Int = WatchPartyChatTracker.MAX_DANMAKU_QUEUE_SIZE
) {
    private val activeSlots = mutableListOf<ActiveDanmakuSlot>()
    private val pendingQueue = ArrayDeque<WatchPartyDanmakuItem>()
    private val knownItemIds = LinkedHashSet<String>()

    fun activeSnapshot(): List<ActiveDanmakuSlot> = activeSlots.toList()

    fun pendingCount(): Int = pendingQueue.size

    fun hasWork(): Boolean = activeSlots.isNotEmpty() || pendingQueue.isNotEmpty()

    fun clear() {
        activeSlots.clear()
        pendingQueue.clear()
        knownItemIds.clear()
    }

    fun enqueueAll(items: List<WatchPartyDanmakuItem>): Set<String> {
        val accepted = LinkedHashSet<String>()
        for (item in items) {
            if (knownItemIds.add(item.id)) {
                while (pendingQueue.size >= maxPendingQueueSize) {
                    val nonHostIdx = pendingQueue.indexOfFirst { !it.isHost }
                    if (nonHostIdx >= 0) {
                        pendingQueue.removeAt(nonHostIdx)
                    } else {
                        pendingQueue.removeFirst()
                    }
                }
                pendingQueue.addLast(item)
                accepted.add(item.id)
                if (knownItemIds.size > 400) {
                    val oldest = knownItemIds.iterator().next()
                    knownItemIds.remove(oldest)
                }
            }
        }
        return accepted
    }

    fun updateMeasuredWidth(itemId: String, widthPx: Float) {
        if (widthPx <= 0f) return
        val idx = activeSlots.indexOfFirst { it.item.id == itemId }
        if (idx >= 0 && activeSlots[idx].measuredWidthPx != widthPx) {
            activeSlots[idx] = activeSlots[idx].copy(measuredWidthPx = widthPx)
        }
    }

    /**
     * Advances animation state to [nowMs], pruning completed items and dispatching queued items
     * into free lanes without overlap.
     *
     * Returns `true` if the active slot list changed (item added or removed).
     */
    fun step(nowMs: Long, durationMs: Long): Boolean {
        var changed = false
        val iterator = activeSlots.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().isFinishedAt(nowMs)) {
                iterator.remove()
                changed = true
            }
        }

        while (pendingQueue.isNotEmpty() && activeSlots.size < maxLanes) {
            val occupiedLanes = activeSlots.map { it.lane }.toSet()
            val freeLane = (0 until maxLanes).firstOrNull { it !in occupiedLanes } ?: break
            val next = pendingQueue.removeFirst()
            activeSlots.add(
                ActiveDanmakuSlot(
                    item = next,
                    lane = freeLane,
                    startTimeMs = nowMs,
                    durationMs = durationMs.coerceAtLeast(1_500L)
                )
            )
            changed = true
        }
        return changed
    }

    companion object {
        const val MAX_DANMAKU_LANES = 3
    }
}
