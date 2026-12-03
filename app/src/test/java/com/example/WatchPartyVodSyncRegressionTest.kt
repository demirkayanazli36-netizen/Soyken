package com.example

import com.example.data.model.Channel
import com.example.watchparty.WatchPartyAuthUser
import com.example.watchparty.WatchPartyContentDescriptor
import com.example.watchparty.WatchPartyContentMatchResult
import com.example.watchparty.WatchPartyContentType
import com.example.watchparty.WatchPartyLocalContentMatcher
import com.example.watchparty.WatchPartyPendingHostCommand
import com.example.watchparty.WatchPartyPlaybackAction
import com.example.watchparty.WatchPartyPlaybackState
import com.example.watchparty.WatchPartyPlayerCoordinator
import com.example.watchparty.WatchPartyPlayerTarget
import com.example.watchparty.WatchPartyPlayerTelemetry
import com.example.watchparty.WatchPartyRoom
import com.example.watchparty.WatchPartyRoomStatus
import com.example.watchparty.WatchPartySyncDecision
import com.example.watchparty.WatchPartySyncEngine
import com.example.watchparty.WatchPartyUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WatchPartyVodSyncRegressionTest {

    // -------------------------------------------------------------------------
    // 1. Turkish & Unicode VOD Category Classification
    // -------------------------------------------------------------------------

    @Test
    fun classification_handlesTurkishDottedIAndCombiningUnicodeMarks() {
        val turkishCategories = listOf(
            "YABANCI FİLMLER",
            "F\u0049\u0307LMLER", // Decomposed ASCII I + combining dot above
            "YERLİ DİZİLER",
            "SİNEMA ARŞİVİ",
            "D\u0049\u0307Z\u0049\u0307LER 2026",
            "IŞIK FİLM KOLEKSİYONU",
            "Türkçe Dublaj Filmler"
        )
        turkishCategories.forEachIndexed { idx, category ->
            val ch = Channel(
                id = 100L + idx,
                playlistId = 1L,
                name = "Örnek İçerik $idx",
                streamUrl = "https://cdn.example.com/stream/$idx",
                category = category
            )
            assertEquals(
                "Category '$category' must classify as VOD",
                WatchPartyContentType.VOD,
                WatchPartyContentDescriptor.inferContentType(ch)
            )
        }

        // Normal live TV category with Turkish İ/I must stay LIVE_TV
        val liveNews = Channel(
            id = 199L,
            playlistId = 1L,
            name = "HABER İSTANBUL",
            streamUrl = "https://cdn.example.com/live/haber.ts",
            category = "HABER KANALLARI"
        )
        assertEquals(WatchPartyContentType.LIVE_TV, WatchPartyContentDescriptor.inferContentType(liveNews))
    }

    // -------------------------------------------------------------------------
    // 2. URL Cleaning (|Headers, #Fragments, ?Queries) & 3. HLS/DASH/MP4/MKV/Extensionless VOD
    // -------------------------------------------------------------------------

    @Test
    fun classification_stripsHeadersQueryAndFragmentAndSupportsAllVodFormats() {
        val vodUrls = listOf(
            "https://cdn.example.com/files/movie.mp4?token=abc&exp=999|User-Agent=ExoPlayer&Referer=https://x",
            "https://cdn.example.com/files/archive.MKV#t=120|User-Agent=VLC",
            "https://cdn.example.com/vod/4421/master.m3u8?sig=xyz|User-Agent=Exo",
            "https://cdn.example.com/movies/9812/manifest.mpd?hd=1#start",
            "https://iptv.example.com/movie/user/pass/55123|User-Agent=Smarters",
            "https://iptv.example.com/series/user/pass/77890?format=hls",
            "https://cdn.example.com/episode/ep04|Referer=https://site"
        )
        vodUrls.forEachIndexed { idx, url ->
            val ch = Channel(
                id = 200L + idx,
                playlistId = 1L,
                name = "İçerik $idx",
                streamUrl = url,
                category = "Genel"
            )
            assertEquals(
                "URL '$url' must classify as VOD",
                WatchPartyContentType.VOD,
                WatchPartyContentDescriptor.inferContentType(ch)
            )
        }

        // Explicit live endpoint with header suffix must remain LIVE_TV even in a Sinema channel group
        val liveMovieChannel = Channel(
            id = 250L,
            playlistId = 1L,
            name = "Sinema TV HD",
            streamUrl = "https://iptv.example.com/live/u/p/991.ts?token=1|User-Agent=VLC",
            category = "SİNEMA KANALLARI"
        )
        assertEquals(
            WatchPartyContentType.LIVE_TV,
            WatchPartyContentDescriptor.inferContentType(liveMovieChannel)
        )

        // Extensionless VOD with unknown category resolves to VOD once ExoPlayer timeline is verified ready
        val extensionlessVod = Channel(
            id = 251L,
            playlistId = 1L,
            name = "Oppenheimer",
            streamUrl = "https://cdn.example.com/play/99887766?sig=1|User-Agent=Exo",
            category = "Özel Liste"
        )
        val readyVodTelemetry = WatchPartyPlayerTelemetry(
            positionMs = 15_000L,
            durationMs = 10_800_000L,
            isPlaying = true,
            isLive = false,
            isReady = true,
            isTimelineReady = true
        )
        assertEquals(
            WatchPartyContentType.VOD,
            WatchPartyContentDescriptor.resolveEffectiveContentType(extensionlessVod, readyVodTelemetry)
        )
    }

    // -------------------------------------------------------------------------
    // 4. Short VOD (< 15 seconds) Supported Without 15s Threshold
    // -------------------------------------------------------------------------

    @Test
    fun classificationAndSync_supportShortVodUnder15Seconds() {
        val shortClip = Channel(
            id = 301L,
            playlistId = 1L,
            name = "Kısa Fragman",
            streamUrl = "https://cdn.example.com/play/trailer",
            category = "Özel"
        )
        val shortReadyTelemetry = WatchPartyPlayerTelemetry(
            positionMs = 2_000L,
            durationMs = 8_000L, // < 15s!
            isPlaying = true,
            isLive = false,
            isReady = true,
            isTimelineReady = true,
            activeContentId = WatchPartyContentDescriptor.fromChannel(shortClip, WatchPartyContentType.VOD).contentId
        )

        assertTrue(WatchPartySyncEngine.isTelemetryVerifiedVod(shortReadyTelemetry))
        assertEquals(
            WatchPartyContentType.VOD,
            WatchPartyContentDescriptor.resolveEffectiveContentType(shortClip, shortReadyTelemetry)
        )

        val state = WatchPartyPlaybackState(
            roomId = "room_short",
            contentId = shortReadyTelemetry.activeContentId,
            contentType = WatchPartyContentType.VOD,
            playbackPosition = 6_000L,
            isPlaying = true,
            playbackSpeed = 1.0f,
            serverTimestamp = 10_000L,
            commandSequence = 2L,
            action = WatchPartyPlaybackAction.SEEK
        )
        val decision = WatchPartySyncEngine.evaluate(
            incoming = state,
            telemetry = shortReadyTelemetry,
            lastAppliedSequence = 1L,
            serverTimeOffsetMs = 0L,
            nowClientMs = 10_000L
        )
        assertTrue(decision is WatchPartySyncDecision.HardSeek)
        assertEquals(6_000L, (decision as WatchPartySyncDecision.HardSeek).targetPositionMs)
    }

    // -------------------------------------------------------------------------
    // 5. Unready Player Never Forced LIVE_TV & Never Leaks Old-Media Telemetry
    // -------------------------------------------------------------------------

    @Test
    fun roomCreation_unreadyPlayerDoesNotForceLiveTvAndNeverLeaksOldChannelTelemetry() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val oldLiveChannel = Channel(
                id = 10L,
                playlistId = 1L,
                name = "TRT 1",
                streamUrl = "https://iptv.example.com/live/u/p/10.ts",
                category = "Ulusal"
            )
            val newVodChannel = Channel(
                id = 20L,
                playlistId = 1L,
                name = "Dune Part Two",
                streamUrl = "https://iptv.example.com/play/999",
                category = "YABANCI FİLMLER"
            )

            // Player currently has OLD channel loaded at 450_000ms
            val staleTarget = RegressionPlayerTarget(
                positionMs = 450_000L,
                durationMs = 0L,
                isPlaying = true,
                isLive = true,
                isReady = true,
                isTimelineReady = true,
                mediaGeneration = 1L,
                activeChannelKey = "ch:10",
                activeContentId = WatchPartyContentDescriptor.fromChannel(oldLiveChannel, WatchPartyContentType.LIVE_TV).contentId
            )

            val coordinator = makeCoordinator(
                scope = scope,
                stateFlow = MutableStateFlow(WatchPartyUiState()),
                channels = listOf(oldLiveChannel, newVodChannel)
            )
            coordinator.attachPlayerTarget(staleTarget)

            // Creating room for newVodChannel while player still holds oldLiveChannel:
            val paramsFromStale = coordinator.resolveHostCreateRoomParams(newVodChannel)
            assertEquals(WatchPartyContentType.VOD, paramsFromStale.descriptor.contentType)
            assertEquals(0L, paramsFromStale.telemetry.positionMs)
            assertFalse(paramsFromStale.telemetry.isLive)
            assertFalse(paramsFromStale.telemetry.isReady)

            // Unready player on newVodChannel with temporary isLive=true must ALSO stay VOD & pos=0
            staleTarget.activeChannelKey = "ch:20"
            staleTarget.activeContentId = WatchPartyContentDescriptor.fromChannel(newVodChannel, WatchPartyContentType.VOD).contentId
            staleTarget.isReady = false
            staleTarget.isTimelineReady = false
            staleTarget.isLive = true
            staleTarget.positionMs = 99_000L

            val paramsFromUnready = coordinator.resolveHostCreateRoomParams(newVodChannel)
            assertEquals(WatchPartyContentType.VOD, paramsFromUnready.descriptor.contentType)
            assertEquals(0L, paramsFromUnready.telemetry.positionMs)
            assertFalse(paramsFromUnready.telemetry.isLive)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 6. Room Creation Uses Real ExoPlayer Telemetry (contentType, pos, speed, playWhenReady)
    // -------------------------------------------------------------------------

    @Test
    fun roomCreation_usesVerifiedExoPlayerTelemetryOverStaticFallback() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val hlsVodInGenericCategory = Channel(
                id = 40L,
                playlistId = 1L,
                name = "Inception",
                streamUrl = "https://cdn.example.com/stream/884422/index.m3u8?token=xyz",
                category = "Özel Arşiv"
            )
            val readyTarget = RegressionPlayerTarget(
                positionMs = 754_000L,
                durationMs = 8_880_000L,
                isPlaying = false,
                isLive = false,
                isReady = true,
                isTimelineReady = true,
                currentSpeed = 1.25f,
                mediaGeneration = 1L,
                activeChannelKey = "ch:40",
                activeContentId = WatchPartyContentDescriptor.fromChannel(hlsVodInGenericCategory, WatchPartyContentType.VOD).contentId
            )

            val coordinator = makeCoordinator(
                scope = scope,
                stateFlow = MutableStateFlow(WatchPartyUiState()),
                channels = listOf(hlsVodInGenericCategory)
            )
            coordinator.attachPlayerTarget(readyTarget)

            val params = coordinator.resolveHostCreateRoomParams(hlsVodInGenericCategory)
            assertEquals(WatchPartyContentType.VOD, params.descriptor.contentType)
            assertTrue(params.descriptor.contentId.startsWith("wp_vod_"))
            assertEquals(754_000L, params.telemetry.positionMs)
            assertFalse(params.telemetry.isPlaying)
            assertEquals(1.25f, params.telemetry.playbackSpeed, 0.001f)
            assertEquals(0L, params.telemetry.liveOffsetMs)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 7. Single-Shot Host ContentType Correction On Ready (No Infinite Loop)
    // -------------------------------------------------------------------------

    @Test
    fun hostOnMediaReady_sendsAtMostOneCorrectingContentChangeAndNeverLoops() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val extensionlessVod = Channel(
                id = 55L,
                playlistId = 1L,
                name = "The Prestige",
                streamUrl = "https://cdn.example.com/play/55001",
                category = "Favoriler"
            )
            val initialWrongLiveDesc = WatchPartyContentDescriptor.fromChannel(
                extensionlessVod,
                WatchPartyContentType.LIVE_TV
            )
            val sent = mutableListOf<WatchPartyPendingHostCommand>()
            val stateFlow = MutableStateFlow(
                makeRoomState(
                    roomId = "room_fix",
                    isHost = true,
                    descriptor = initialWrongLiveDesc,
                    playbackPosition = 0L,
                    isPlaying = true,
                    commandSequence = 1L
                )
            )
            val target = RegressionPlayerTarget(
                positionMs = 0L,
                durationMs = 0L,
                isPlaying = true,
                isLive = true,
                isReady = false,
                isTimelineReady = false,
                mediaGeneration = 0L,
                activeChannelKey = "ch:55",
                activeContentId = initialWrongLiveDesc.contentId
            )
            val coordinator = makeCoordinator(
                scope = scope,
                stateFlow = stateFlow,
                channels = listOf(extensionlessVod),
                onSendHostCommand = { sent += it }
            )
            coordinator.attachPlayerTarget(target)
            // Room was created while unready
            val initialParams = coordinator.resolveHostCreateRoomParams(extensionlessVod)
            assertEquals(WatchPartyContentType.LIVE_TV, initialParams.descriptor.contentType)

            // Player finishes loading and discovers finite VOD timeline!
            val verifiedVodDesc = WatchPartyContentDescriptor.fromChannel(extensionlessVod, WatchPartyContentType.VOD)
            target.isReady = true
            target.isTimelineReady = true
            target.isLive = false
            target.durationMs = 7_800_000L
            target.positionMs = 12_500L
            target.mediaGeneration = 1L
            target.activeContentId = verifiedVodDesc.contentId
            target.alternateContentId = initialWrongLiveDesc.contentId

            coordinator.onMediaReady()
            advanceTimeBy(400L)
            assertEquals(1, sent.size)
            assertEquals(WatchPartyPlaybackAction.CONTENT_CHANGE, sent.single().action)
            assertEquals(WatchPartyContentType.VOD, sent.single().content?.contentType)
            assertEquals(12_500L, sent.single().playbackPositionMs)

            // Repeated onMediaReady() callbacks MUST NOT send a second CONTENT_CHANGE!
            coordinator.onMediaReady()
            coordinator.onMediaReady()
            advanceTimeBy(500L)
            assertEquals(1, sent.size)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 8. wp_vod <-> wp_live_tv Compatibility Without Equating Different Items With Same Title
    // -------------------------------------------------------------------------

    @Test
    fun contentIdCompatibility_matchesSameItemAcrossTypesButRejectsDifferentItemsWithSameTitle() {
        val movieMatrix = Channel(
            id = 61L,
            playlistId = 1L,
            name = "Matrix",
            streamUrl = "https://cdn.example.com/movie/matrix.mp4",
            category = "Yabancı Filmler",
            tvgId = "vod.matrix.1999"
        )
        val liveChannelMatrix = Channel(
            id = 62L,
            playlistId = 1L,
            name = "Matrix",
            streamUrl = "https://cdn.example.com/live/matrix.ts",
            category = "Ulusal TV",
            tvgId = "tv.matrix.ch"
        )

        // Deterministic format unchanged
        val vodDesc = WatchPartyContentDescriptor.fromChannel(movieMatrix, WatchPartyContentType.VOD)
        val misclassifiedMovieDesc = WatchPartyContentDescriptor.fromChannel(movieMatrix, WatchPartyContentType.LIVE_TV)
        assertTrue(vodDesc.contentId.startsWith("wp_vod_"))
        assertTrue(misclassifiedMovieDesc.contentId.startsWith("wp_live_tv_"))
        assertNotEquals(vodDesc.contentId, misclassifiedMovieDesc.contentId)

        // Same movie (same tvgId & categoryHint) matches across wp_live_tv <-> wp_vod
        val sameMovieState = WatchPartyPlaybackState(
            roomId = "r1",
            contentId = vodDesc.contentId,
            contentType = WatchPartyContentType.VOD,
            contentTitle = vodDesc.title,
            normalizedTitle = vodDesc.normalizedTitle,
            tvgId = vodDesc.tvgId,
            categoryHint = vodDesc.categoryHint,
            commandSequence = 2L
        )
        val movieTelemetryWithOldId = WatchPartyPlayerTelemetry(
            positionMs = 60_000L,
            durationMs = 8_000_000L,
            isPlaying = true,
            isLive = false,
            activeContentId = misclassifiedMovieDesc.contentId,
            alternateContentId = vodDesc.contentId,
            activeTvgId = movieMatrix.tvgId.orEmpty(),
            activeCategoryHint = movieMatrix.category
        )
        assertTrue(WatchPartySyncEngine.isSameContent(sameMovieState, movieTelemetryWithOldId))

        // Different item sharing the SAME title "Matrix" (different tvgId / categoryHint) MUST NOT be equal!
        val liveMatrixNoTvg = liveChannelMatrix.copy(tvgId = null)
        val movieMatrixNoTvg = movieMatrix.copy(tvgId = null)
        val movieNoTvgVodDesc = WatchPartyContentDescriptor.fromChannel(movieMatrixNoTvg, WatchPartyContentType.VOD)
        val liveNoTvgDesc = WatchPartyContentDescriptor.fromChannel(liveMatrixNoTvg, WatchPartyContentType.LIVE_TV)
        val liveChannelTelemetry = WatchPartyPlayerTelemetry(
            positionMs = 0L,
            durationMs = 0L,
            isPlaying = true,
            isLive = true,
            activeContentId = liveNoTvgDesc.contentId,
            alternateContentId = movieNoTvgVodDesc.contentId,
            activeTvgId = "",
            activeCategoryHint = liveMatrixNoTvg.category // "Ulusal TV" != "Yabancı Filmler"
        )
        val incomingMovieNoTvgState = WatchPartyPlaybackState(
            roomId = "r1",
            contentId = movieNoTvgVodDesc.contentId,
            contentType = WatchPartyContentType.VOD,
            contentTitle = movieNoTvgVodDesc.title,
            normalizedTitle = movieNoTvgVodDesc.normalizedTitle,
            tvgId = "",
            categoryHint = movieMatrixNoTvg.category,
            commandSequence = 3L
        )
        assertFalse(WatchPartySyncEngine.isSameContent(incomingMovieNoTvgState, liveChannelTelemetry))

        // Local matcher matches legacy misclassified movie cleanly via cross-type Tier 1b
        val match = WatchPartyLocalContentMatcher.match(
            descriptor = misclassifiedMovieDesc,
            localChannels = listOf(movieMatrix, liveChannelMatrix)
        )
        assertTrue(match is WatchPartyContentMatchResult.Matched)
        assertEquals(movieMatrix.id, (match as WatchPartyContentMatchResult.Matched).channel.id)
    }

    // -------------------------------------------------------------------------
    // 9, 10, 11. Guest Initial Join, Host Forward/Backward Seek, Host Pause & Resume (ZERO Rewind-to-0!)
    // -------------------------------------------------------------------------

    @Test
    fun vodSync_initialJoinSeekForwardBackwardAndPauseResumeNeverRewindToStart() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val movie = Channel(
                id = 70L,
                playlistId = 1L,
                name = "Interstellar",
                streamUrl = "https://cdn.example.com/vod/interstellar/master.m3u8",
                category = "YABANCI FİLMLER"
            )
            val desc = WatchPartyContentDescriptor.fromChannel(movie, WatchPartyContentType.VOD)
            var nowMs = 10_000_000L
            val serverOffsetMs = 500L

            // Initial join: host is already at 300_000ms, 4s elapsed -> projected = 304_000ms
            val stateFlow = MutableStateFlow(
                makeRoomState(
                    roomId = "room_vod",
                    isHost = false,
                    descriptor = desc,
                    playbackPosition = 300_000L,
                    isPlaying = true,
                    playbackSpeed = 1.0f,
                    serverTimestamp = nowMs + serverOffsetMs - 4_000L,
                    serverTimeOffsetMs = serverOffsetMs,
                    commandSequence = 1L,
                    action = WatchPartyPlaybackAction.PLAY
                )
            )
            val guestTarget = RegressionPlayerTarget(
                positionMs = 0L,
                durationMs = 10_000_000L,
                isPlaying = true,
                isLive = false,
                isReady = true,
                isTimelineReady = true,
                mediaGeneration = 1L,
                activeChannelKey = "ch:70",
                activeContentId = desc.contentId
            )

            var lastAppliedSeq = 0L
            val coordinator = WatchPartyPlayerCoordinator(
                scope = scope,
                stateProvider = { stateFlow.value },
                localChannelsProvider = { listOf(movie) },
                onSendHostCommand = {},
                onEvaluateTelemetry = { telemetry, evalNow ->
                    val s = stateFlow.value
                    val d = WatchPartySyncEngine.evaluate(
                        incoming = s.playbackState!!,
                        telemetry = telemetry,
                        lastAppliedSequence = lastAppliedSeq,
                        serverTimeOffsetMs = s.serverTimeOffsetMs,
                        nowClientMs = evalNow
                    )
                    if (d !is WatchPartySyncDecision.IgnoreStale) {
                        lastAppliedSeq = maxOf(lastAppliedSeq, d.sequence)
                    }
                    d
                },
                onConsumeDecision = {},
                onOpenLocalChannel = { _, _, _ -> },
                onReportContentUnavailable = {},
                onReportAmbiguousContent = {},
                onReportGuestControlBlocked = {},
                clockMs = { nowMs }
            )
            coordinator.attachPlayerTarget(guestTarget)

            // 9. Initial join sync -> 304_000ms (NOT 0!)
            coordinator.onPlaybackStateUpdated()
            assertEquals(304_000L, guestTarget.positionMs)
            assertTrue(guestTarget.isPlaying)
            assertEquals(0, guestTarget.seekToLiveEdgeCalls)
            assertFalse(guestTarget.seekToCalls.contains(0L))

            // 10a. Host seeks forward to 900_000ms
            nowMs += 2_000L
            stateFlow.value = stateFlow.value.copy(
                playbackState = stateFlow.value.playbackState!!.copy(
                    playbackPosition = 900_000L,
                    isPlaying = true,
                    serverTimestamp = nowMs + serverOffsetMs,
                    commandSequence = 2L,
                    action = WatchPartyPlaybackAction.SEEK
                )
            )
            coordinator.onPlaybackStateUpdated()
            assertEquals(900_000L, guestTarget.positionMs)
            assertEquals(0, guestTarget.seekToLiveEdgeCalls)

            // 10b. Host seeks backward to 420_000ms
            nowMs += 2_000L
            stateFlow.value = stateFlow.value.copy(
                playbackState = stateFlow.value.playbackState!!.copy(
                    playbackPosition = 420_000L,
                    isPlaying = true,
                    serverTimestamp = nowMs + serverOffsetMs,
                    commandSequence = 3L,
                    action = WatchPartyPlaybackAction.SEEK
                )
            )
            coordinator.onPlaybackStateUpdated()
            assertEquals(420_000L, guestTarget.positionMs)

            // 11a. Host pauses at 500_000ms
            nowMs += 80_000L
            guestTarget.positionMs = 500_100L
            stateFlow.value = stateFlow.value.copy(
                playbackState = stateFlow.value.playbackState!!.copy(
                    playbackPosition = 500_000L,
                    isPlaying = false,
                    serverTimestamp = nowMs + serverOffsetMs,
                    commandSequence = 4L,
                    action = WatchPartyPlaybackAction.PAUSE
                )
            )
            coordinator.onPlaybackStateUpdated()
            assertFalse(guestTarget.isPlaying)
            assertEquals(500_100L, guestTarget.positionMs) // Stayed at ~500s, NEVER rewound!
            assertEquals(0, guestTarget.seekToLiveEdgeCalls)

            // 11b. 10 seconds pass while paused -> elapsed time MUST NOT be projected while paused!
            nowMs += 10_000L
            assertEquals(
                500_000L,
                WatchPartySyncEngine.computeProjectedVodPositionMs(
                    state = stateFlow.value.playbackState!!,
                    serverTimeOffsetMs = serverOffsetMs,
                    nowClientMs = nowMs,
                    mediaDurationMs = guestTarget.durationMs
                )
            )

            // 11c. Host resumes at 500_000ms -> guest resumes at 500s without rewinding to 0
            stateFlow.value = stateFlow.value.copy(
                playbackState = stateFlow.value.playbackState!!.copy(
                    playbackPosition = 500_000L,
                    isPlaying = true,
                    serverTimestamp = nowMs + serverOffsetMs,
                    commandSequence = 5L,
                    action = WatchPartyPlaybackAction.PLAY
                )
            )
            coordinator.onPlaybackStateUpdated()
            assertTrue(guestTarget.isPlaying)
            assertTrue(guestTarget.positionMs >= 500_000L)
            assertEquals(0, guestTarget.seekToLiveEdgeCalls)
            assertFalse(guestTarget.seekToCalls.contains(0L))
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 12 & 13. Paused VOD Drift Correction, Non-1.0x Speed Projection & Base Speed Return
    // -------------------------------------------------------------------------

    @Test
    fun vodPeriodicTick_correctsPausedDriftAndProjectsNonUnitSpeedAndReturnsToBaseSpeed() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val movie = Channel(80L, 1L, "Arrival", "https://cdn.example.com/arrival.mp4", "Filmler")
            val desc = WatchPartyContentDescriptor.fromChannel(movie, WatchPartyContentType.VOD)
            var nowMs = 5_000_000L

            // 13. Host playing at 1.5x speed from 100_000ms; 10s elapsed -> projected = 115_000ms!
            val stateFlow = MutableStateFlow(
                makeRoomState(
                    roomId = "room_speed",
                    isHost = false,
                    descriptor = desc,
                    playbackPosition = 100_000L,
                    isPlaying = true,
                    playbackSpeed = 1.5f,
                    serverTimestamp = nowMs - 10_000L,
                    commandSequence = 1L
                )
            )
            val guestTarget = RegressionPlayerTarget(
                positionMs = 114_100L, // 900ms behind projected 115_000ms -> speed nudge!
                durationMs = 7_000_000L,
                isPlaying = true,
                isLive = false,
                isReady = true,
                isTimelineReady = true,
                currentSpeed = 1.5f,
                mediaGeneration = 1L,
                activeChannelKey = "ch:80",
                activeContentId = desc.contentId
            )

            val coordinator = makeCoordinator(
                scope = scope,
                stateFlow = stateFlow,
                channels = listOf(movie),
                clockMs = { nowMs }
            )
            coordinator.attachPlayerTarget(guestTarget)

            coordinator.onPeriodicGuestTelemetryTick()
            // 1.5f * 1.05f = 1.575f
            assertEquals(1.575f, guestTarget.currentSpeed, 0.002f)
            assertTrue(coordinator.isTemporarySpeedActive())

            // Advance past suppression window; guest catches up within deadband -> returns to 1.5f (NOT 1.0f!)
            nowMs += 2_000L // projected = 100_000 + 12_000 * 1.5 = 118_000ms
            guestTarget.positionMs = 117_900L
            coordinator.onPeriodicGuestTelemetryTick()
            assertEquals(1.5f, guestTarget.currentSpeed, 0.002f)
            assertFalse(coordinator.isTemporarySpeedActive())

            // 12. Paused VOD with >350ms drift -> periodic tick aligns position AND keeps paused at 1.5f
            nowMs += 3_000L
            stateFlow.value = stateFlow.value.copy(
                playbackState = stateFlow.value.playbackState!!.copy(
                    playbackPosition = 120_000L,
                    isPlaying = false,
                    playbackSpeed = 1.5f,
                    serverTimestamp = nowMs,
                    commandSequence = 2L,
                    action = WatchPartyPlaybackAction.PAUSE
                )
            )
            guestTarget.isPlaying = false
            guestTarget.positionMs = 122_500L // drifted 2.5s ahead while paused
            coordinator.onPeriodicGuestTelemetryTick()
            assertEquals(120_000L, guestTarget.positionMs)
            assertFalse(guestTarget.isPlaying)
            assertEquals(1.5f, guestTarget.currentSpeed, 0.002f)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 14. Legacy Misclassified LIVE_TV Room Playing Verified VOD Never Rewinds to 0
    // -------------------------------------------------------------------------

    @Test
    fun legacyMisclassifiedLiveTvRoom_withVerifiedVodMediaSyncsAsVodAndNeverCallsSeekToLiveEdge() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val movie = Channel(90L, 1L, "Gladiator", "https://cdn.example.com/play/90", "Genel")
            val wrongLiveDesc = WatchPartyContentDescriptor.fromChannel(movie, WatchPartyContentType.LIVE_TV)
            val realVodDesc = WatchPartyContentDescriptor.fromChannel(movie, WatchPartyContentType.VOD)
            var nowMs = 8_000_000L

            val stateFlow = MutableStateFlow(
                makeRoomState(
                    roomId = "room_legacy",
                    isHost = false,
                    descriptor = wrongLiveDesc, // Legacy room says LIVE_TV!
                    playbackPosition = 600_000L,
                    isPlaying = true,
                    serverTimestamp = nowMs - 2_000L,
                    commandSequence = 4L,
                    action = WatchPartyPlaybackAction.PLAY
                )
            )
            val guestTarget = RegressionPlayerTarget(
                positionMs = 590_000L, // 12s behind projected 602_000ms
                durationMs = 9_000_000L,
                isPlaying = true,
                isLive = false, // ExoPlayer verified VOD!
                isReady = true,
                isTimelineReady = true,
                mediaGeneration = 1L,
                activeChannelKey = "ch:90",
                activeContentId = realVodDesc.contentId,
                alternateContentId = wrongLiveDesc.contentId,
                activeCategoryHint = movie.category
            )

            val coordinator = makeCoordinator(
                scope = scope,
                stateFlow = stateFlow,
                channels = listOf(movie),
                clockMs = { nowMs }
            )
            coordinator.attachPlayerTarget(guestTarget)
            coordinator.onPlaybackStateUpdated()

            assertEquals(0, guestTarget.seekToLiveEdgeCalls)
            assertEquals(602_000L, guestTarget.positionMs)
            assertTrue(guestTarget.isPlaying)

            // Even periodic drift tick works on legacy misclassified room when media is verified VOD!
            nowMs += 4_000L // projected = 606_000ms
            guestTarget.positionMs = 600_000L // 6s drift
            coordinator.onPeriodicGuestTelemetryTick()
            assertEquals(606_000L, guestTarget.positionMs)
            assertEquals(0, guestTarget.seekToLiveEdgeCalls)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 15. Unready Player Temporary isLive=true Never Breaks VOD Sync
    // -------------------------------------------------------------------------

    @Test
    fun unreadyPlayerWithTemporaryIsLiveTrue_stillDefersVodHardSeekInsteadOfSyncLiveEdge() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val movie = Channel(95L, 1L, "Tenet", "https://cdn.example.com/vod/tenet.mp4", "Filmler")
            val vodDesc = WatchPartyContentDescriptor.fromChannel(movie, WatchPartyContentType.VOD)
            var nowMs = 9_000_000L

            val stateFlow = MutableStateFlow(
                makeRoomState(
                    roomId = "room_unready",
                    isHost = false,
                    descriptor = vodDesc,
                    playbackPosition = 240_000L,
                    isPlaying = true,
                    serverTimestamp = nowMs,
                    commandSequence = 2L
                )
            )
            val unreadyTarget = RegressionPlayerTarget(
                positionMs = 0L,
                durationMs = 0L,
                isPlaying = false,
                isLive = true, // Temporary unready isLive=true!
                isReady = false,
                isTimelineReady = false,
                mediaGeneration = 0L,
                activeChannelKey = "ch:95",
                activeContentId = vodDesc.contentId
            )

            val coordinator = makeCoordinator(
                scope = scope,
                stateFlow = stateFlow,
                channels = listOf(movie),
                clockMs = { nowMs }
            )
            coordinator.attachPlayerTarget(unreadyTarget)
            coordinator.onPlaybackStateUpdated()

            // Must defer HardSeek (not SyncLiveEdge) until ready
            assertTrue(coordinator.hasDeferredDecision())
            assertEquals(0, unreadyTarget.seekToLiveEdgeCalls)
            assertEquals(0, unreadyTarget.seekToCalls.size)

            // 3 seconds later, player becomes READY as VOD -> seeks to projected 243_000ms!
            nowMs += 3_000L
            unreadyTarget.isReady = true
            unreadyTarget.isTimelineReady = true
            unreadyTarget.isLive = false
            unreadyTarget.durationMs = 9_000_000L
            unreadyTarget.mediaGeneration = 1L
            coordinator.onMediaReady()

            assertFalse(coordinator.hasDeferredDecision())
            assertEquals(0, unreadyTarget.seekToLiveEdgeCalls)
            assertEquals(243_000L, unreadyTarget.positionMs)
            assertTrue(unreadyTarget.isPlaying)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 16 & 17. Channel Switch Race (mediaGeneration + channelKey) & Newer RTDB Command Supersedes Stale Deferred
    // -------------------------------------------------------------------------

    @Test
    fun channelSwitchReadinessRace_ignoresOldMediaReadyAndAppliesLatestRtdbStateOnNewMediaReady() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val movieA = Channel(101L, 1L, "Movie A", "https://cdn.example.com/movie/a.mp4", "Filmler")
            val movieB = Channel(102L, 1L, "Movie B", "https://cdn.example.com/movie/b.mp4", "Filmler")
            val descA = WatchPartyContentDescriptor.fromChannel(movieA, WatchPartyContentType.VOD)
            val descB = WatchPartyContentDescriptor.fromChannel(movieB, WatchPartyContentType.VOD)
            var nowMs = 12_000_000L

            val stateFlow = MutableStateFlow(
                makeRoomState(
                    roomId = "room_race",
                    isHost = false,
                    descriptor = descB,
                    playbackPosition = 100_000L,
                    isPlaying = true,
                    serverTimestamp = nowMs,
                    commandSequence = 5L,
                    action = WatchPartyPlaybackAction.CONTENT_CHANGE
                )
            )
            // Player is STILL playing old Movie A (gen=1, ch:101, STATE_READY)!
            val target = RegressionPlayerTarget(
                positionMs = 50_000L,
                durationMs = 5_000_000L,
                isPlaying = true,
                isLive = false,
                isReady = true,
                isTimelineReady = true,
                mediaGeneration = 1L,
                activeChannelKey = "ch:101",
                activeContentId = descA.contentId
            )

            val opened = mutableListOf<Channel>()
            val coordinator = makeCoordinator(
                scope = scope,
                stateFlow = stateFlow,
                channels = listOf(movieA, movieB),
                onOpenLocalChannel = { ch, _, _ -> opened += ch },
                clockMs = { nowMs }
            )
            coordinator.attachPlayerTarget(target)

            // 16a. Guest receives CONTENT_CHANGE -> opens Movie B, defers HardSeek(minMediaGeneration = 2L, ch:102)
            coordinator.onPlaybackStateUpdated()
            assertEquals(listOf(movieB.id), opened.map { it.id })
            assertTrue(coordinator.hasDeferredDecision())

            // 16b. Simulate DisposableEffect firing synchronously BEFORE LaunchedEffect resets ExoPlayer:
            // ExoPlayer STILL reports STATE_READY for old Movie A (gen=1, ch:101)!
            coordinator.attachPlayerTarget(target)
            coordinator.onMediaReady()
            // MUST NOT consume deferred decision on old Movie A!
            assertTrue(coordinator.hasDeferredDecision())
            assertEquals(0, target.seekToCalls.size)
            assertEquals(50_000L, target.positionMs)

            // 17. While Movie B is loading, host sends a NEWER command (seq=6: SEEK to 450_000ms, paused!)
            nowMs += 2_000L
            stateFlow.value = stateFlow.value.copy(
                playbackState = stateFlow.value.playbackState!!.copy(
                    playbackPosition = 450_000L,
                    isPlaying = false,
                    serverTimestamp = nowMs,
                    commandSequence = 6L,
                    action = WatchPartyPlaybackAction.SEEK
                )
            )
            coordinator.onPlaybackStateUpdated()
            assertTrue(coordinator.hasDeferredDecision())
            assertEquals(0, target.seekToCalls.size)

            // Now LaunchedEffect loads Movie B (gen=2, ch:102) and Movie B genuinely reaches STATE_READY!
            target.mediaGeneration = 2L
            target.activeChannelKey = "ch:102"
            target.activeContentId = descB.contentId
            target.positionMs = 0L
            target.isReady = true
            target.isTimelineReady = true

            coordinator.onMediaReady()
            assertFalse(coordinator.hasDeferredDecision())
            // Must apply the LATEST RTDB state (450_000ms, paused), NOT stale 100_000ms!
            assertEquals(450_000L, target.positionMs)
            assertFalse(target.isPlaying)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 18 & 19. DVR Live TV Preserved On SEEK/pos>0 & Non-DVR Live TV Never Jumps Live Edge On PAUSE
    // -------------------------------------------------------------------------

    @Test
    fun liveTv_dvrSeekPreservedAndNonDvrPauseNeverCallsSeekToLiveEdge() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val liveCh = Channel(110L, 1L, "Spor HD", "https://iptv.example.com/live/u/p/110.ts", "Spor")
            val liveDesc = WatchPartyContentDescriptor.fromChannel(liveCh, WatchPartyContentType.LIVE_TV)

            // 18. DVR Live TV with SEEK and playbackPosition > 0 MUST stay LIVE_TV (DVR window seek)
            val dvrTelemetry = WatchPartyPlayerTelemetry(
                positionMs = 1_200_000L,
                durationMs = 3_600_000L,
                isPlaying = true,
                isLive = true,
                isDvrSupported = true,
                liveOffsetMs = 5_000L,
                isReady = true,
                isTimelineReady = true,
                activeContentId = liveDesc.contentId
            )
            assertEquals(
                WatchPartyContentType.LIVE_TV,
                WatchPartyContentDescriptor.resolveEffectiveContentType(liveCh, dvrTelemetry)
            )
            val dvrSeekState = WatchPartyPlaybackState(
                roomId = "room_dvr",
                contentId = liveDesc.contentId,
                contentType = WatchPartyContentType.LIVE_TV,
                playbackPosition = 1_160_000L,
                isPlaying = true,
                liveOffset = 45_000L,
                commandSequence = 4L,
                action = WatchPartyPlaybackAction.SEEK
            )
            val dvrDecision = WatchPartySyncEngine.evaluate(
                incoming = dvrSeekState,
                telemetry = dvrTelemetry,
                lastAppliedSequence = 3L,
                serverTimeOffsetMs = 0L
            )
            assertTrue(dvrDecision is WatchPartySyncDecision.SyncLiveEdge)
            val dvrSync = dvrDecision as WatchPartySyncDecision.SyncLiveEdge
            assertTrue(dvrSync.supportsDvr)
            assertEquals(45_000L, dvrSync.targetLiveOffsetMs)
            assertFalse(dvrSync.useLiveEdge)

            // 19. Non-DVR Live TV receiving PAUSE MUST NOT jump to live edge!
            val nonDvrStateFlow = MutableStateFlow(
                makeRoomState(
                    roomId = "room_live_pause",
                    isHost = false,
                    descriptor = liveDesc,
                    playbackPosition = 0L,
                    isPlaying = false,
                    liveOffset = 0L,
                    commandSequence = 2L,
                    action = WatchPartyPlaybackAction.PAUSE
                )
            )
            val nonDvrTarget = RegressionPlayerTarget(
                positionMs = 50_000L,
                durationMs = 0L,
                isPlaying = true,
                isLive = true,
                isDvrSupported = false,
                isReady = true,
                isTimelineReady = true,
                mediaGeneration = 1L,
                activeChannelKey = "ch:110",
                activeContentId = liveDesc.contentId
            )
            val coordinator = makeCoordinator(
                scope = scope,
                stateFlow = nonDvrStateFlow,
                channels = listOf(liveCh)
            )
            coordinator.attachPlayerTarget(nonDvrTarget)
            coordinator.onPlaybackStateUpdated()

            assertFalse(nonDvrTarget.isPlaying)
            assertEquals(0, nonDvrTarget.seekToLiveEdgeCalls)
            assertEquals(0, nonDvrTarget.seekToCalls.size)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // 20 & 21. Guest Control Lock, Room/Account Switch Cleanup, Anti-Thrashing, Rapid A -> B -> A
    // -------------------------------------------------------------------------

    @Test
    fun guestLockCleanupAntiThrashingAndRapidHostSwitchABA() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val movieA = Channel(120L, 1L, "Movie Alpha", "https://cdn.example.com/movie/a.mp4", "Filmler")
            val movieB = Channel(121L, 1L, "Movie Beta", "https://cdn.example.com/movie/b.mp4", "Filmler")
            val descA = WatchPartyContentDescriptor.fromChannel(movieA, WatchPartyContentType.VOD)
            val descB = WatchPartyContentDescriptor.fromChannel(movieB, WatchPartyContentType.VOD)
            var nowMs = 20_000_000L

            // 20. Guest control lock blocks alternative UI actions while in room, restores on exit
            var blockedCount = 0
            val guestStateFlow = MutableStateFlow(
                makeRoomState(
                    roomId = "room_guest_lock",
                    isHost = false,
                    descriptor = descA,
                    playbackPosition = 300_000L,
                    isPlaying = true,
                    serverTimestamp = nowMs,
                    commandSequence = 1L
                )
            )
            val guestTarget = RegressionPlayerTarget(
                positionMs = 100_000L, // huge drift
                durationMs = 5_000_000L,
                isPlaying = true,
                isLive = false,
                isReady = true,
                isTimelineReady = true,
                currentSpeed = 1.05f,
                mediaGeneration = 1L,
                activeChannelKey = "ch:120",
                activeContentId = descA.contentId
            )
            val guestCoordinator = WatchPartyPlayerCoordinator(
                scope = scope,
                stateProvider = { guestStateFlow.value },
                localChannelsProvider = { listOf(movieA, movieB) },
                onSendHostCommand = {},
                onEvaluateTelemetry = { t, n ->
                    WatchPartySyncEngine.evaluate(
                        incoming = guestStateFlow.value.playbackState!!,
                        telemetry = t,
                        lastAppliedSequence = 0L,
                        serverTimeOffsetMs = 0L,
                        nowClientMs = n
                    )
                },
                onConsumeDecision = {},
                onOpenLocalChannel = { _, _, _ -> },
                onReportContentUnavailable = {},
                onReportAmbiguousContent = {},
                onReportGuestControlBlocked = { blockedCount++ },
                clockMs = { nowMs }
            )
            guestCoordinator.attachPlayerTarget(guestTarget)
            assertTrue(guestCoordinator.shouldBlockGuestPlaybackControl())
            assertTrue(guestCoordinator.handleGuestControlAttempt())
            assertEquals(1, blockedCount)

            // 21a. Anti-thrashing: repeated large-drift periodic ticks within cooldown do NOT thrash seekTo!
            guestCoordinator.onPeriodicGuestTelemetryTick()
            assertEquals(1, guestTarget.seekToCalls.size)
            // Simulate player position still lagging 1s later (within 2500ms cooldown)
            nowMs += 1_000L
            guestTarget.positionMs = 100_000L
            guestCoordinator.onPeriodicGuestTelemetryTick()
            assertEquals(1, guestTarget.seekToCalls.size) // Cooldown prevented seek thrashing!
            // After cooldown elapses (> 2500ms), recovery seek is allowed again
            nowMs += 2_000L
            guestCoordinator.onPeriodicGuestTelemetryTick()
            assertEquals(2, guestTarget.seekToCalls.size)

            // 21b. Room exit / account change clears deferred decisions and resets temporary speed
            guestTarget.isReady = false
            guestStateFlow.value = guestStateFlow.value.copy(
                playbackState = guestStateFlow.value.playbackState!!.copy(
                    playbackPosition = 400_000L,
                    commandSequence = 2L,
                    action = WatchPartyPlaybackAction.SEEK
                )
            )
            guestCoordinator.onPlaybackStateUpdated()
            assertTrue(guestCoordinator.hasDeferredDecision())

            guestStateFlow.value = WatchPartyUiState() // Room left / account switched
            guestCoordinator.onActiveRoomChanged(null)
            assertFalse(guestCoordinator.hasDeferredDecision())
            assertFalse(guestCoordinator.shouldBlockGuestPlaybackControl())
            assertFalse(guestCoordinator.handleGuestControlAttempt()) // Local controls restored!

            // 21c. Rapid host A -> B -> A switch MUST NOT drop return to A
            val sentHostCommands = mutableListOf<WatchPartyPendingHostCommand>()
            val hostStateFlow = MutableStateFlow(
                makeRoomState(
                    roomId = "room_aba",
                    isHost = true,
                    descriptor = descA,
                    playbackPosition = 10_000L,
                    isPlaying = true,
                    commandSequence = 1L
                )
            )
            val hostCoordinator = makeCoordinator(
                scope = scope,
                stateFlow = hostStateFlow,
                channels = listOf(movieA, movieB),
                onSendHostCommand = { sentHostCommands += it },
                clockMs = { nowMs }
            )
            hostCoordinator.onHostChannelChanged(movieB)
            hostCoordinator.onHostChannelChanged(movieA)
            advanceTimeBy(400L)

            assertTrue(sentHostCommands.isNotEmpty())
            assertEquals(descA.contentId, sentHostCommands.last().content?.contentId)
            assertEquals(WatchPartyPlaybackAction.CONTENT_CHANGE, sentHostCommands.last().action)
        } finally {
            scope.cancel()
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun makeCoordinator(
        scope: CoroutineScope,
        stateFlow: MutableStateFlow<WatchPartyUiState>,
        channels: List<Channel>,
        onSendHostCommand: (WatchPartyPendingHostCommand) -> Unit = {},
        onOpenLocalChannel: (Channel, Long, Boolean) -> Unit = { _, _, _ -> },
        clockMs: () -> Long = { 1_000_000L }
    ): WatchPartyPlayerCoordinator {
        var lastSeq = 0L
        return WatchPartyPlayerCoordinator(
            scope = scope,
            stateProvider = { stateFlow.value },
            localChannelsProvider = { channels },
            onSendHostCommand = onSendHostCommand,
            onEvaluateTelemetry = { telemetry, evalNow ->
                val s = stateFlow.value
                val incoming = s.playbackState ?: return@WatchPartyPlayerCoordinator null
                val decision = WatchPartySyncEngine.evaluate(
                    incoming = incoming,
                    telemetry = telemetry,
                    lastAppliedSequence = lastSeq,
                    serverTimeOffsetMs = s.serverTimeOffsetMs,
                    nowClientMs = evalNow
                )
                if (decision !is WatchPartySyncDecision.IgnoreStale) {
                    lastSeq = maxOf(lastSeq, decision.sequence)
                }
                decision
            },
            onConsumeDecision = {},
            onOpenLocalChannel = onOpenLocalChannel,
            onReportContentUnavailable = {},
            onReportAmbiguousContent = {},
            onReportGuestControlBlocked = {},
            coalesceWindowMs = 100L,
            clockMs = clockMs
        )
    }

    private fun makeRoomState(
        roomId: String,
        isHost: Boolean,
        descriptor: WatchPartyContentDescriptor,
        playbackPosition: Long,
        isPlaying: Boolean,
        playbackSpeed: Float = 1.0f,
        liveOffset: Long = 0L,
        serverTimestamp: Long = 1_000_000L,
        serverTimeOffsetMs: Long = 0L,
        commandSequence: Long = 1L,
        action: WatchPartyPlaybackAction = WatchPartyPlaybackAction.PLAY
    ): WatchPartyUiState {
        val currentUid = if (isHost) "host_uid" else "guest_uid"
        return WatchPartyUiState(
            currentUser = WatchPartyAuthUser(
                uid = currentUid,
                displayName = if (isHost) "Host" else "Guest",
                email = "$currentUid@example.com"
            ),
            activeRoomId = roomId,
            serverTimeOffsetMs = serverTimeOffsetMs,
            room = WatchPartyRoom(
                id = roomId,
                roomCode = "ABC123",
                hostId = "host_uid",
                status = WatchPartyRoomStatus.ACTIVE.wireValue,
                contentId = descriptor.contentId,
                contentType = descriptor.contentType.wireValue,
                contentTitle = descriptor.title,
                normalizedTitle = descriptor.normalizedTitle,
                tvgId = descriptor.tvgId,
                categoryHint = descriptor.categoryHint
            ),
            playbackState = WatchPartyPlaybackState(
                roomId = roomId,
                contentId = descriptor.contentId,
                contentType = descriptor.contentType,
                playbackPosition = playbackPosition,
                isPlaying = isPlaying,
                playbackSpeed = playbackSpeed,
                serverTimestamp = serverTimestamp,
                liveOffset = liveOffset,
                commandSequence = commandSequence,
                hostId = "host_uid",
                action = action,
                contentTitle = descriptor.title,
                normalizedTitle = descriptor.normalizedTitle,
                tvgId = descriptor.tvgId,
                categoryHint = descriptor.categoryHint
            )
        )
    }

    private class RegressionPlayerTarget(
        var positionMs: Long = 0L,
        var durationMs: Long = 0L,
        var isPlaying: Boolean = true,
        var isLive: Boolean = false,
        var isDvrSupported: Boolean = false,
        var liveOffsetMs: Long = 0L,
        var currentSpeed: Float = 1.0f,
        var isReady: Boolean = true,
        var isTimelineReady: Boolean = true,
        var isBuffering: Boolean = false,
        var mediaGeneration: Long = 1L,
        var activeChannelKey: String = "",
        var activeContentId: String = "",
        var alternateContentId: String = "",
        var activeTvgId: String = "",
        var activeCategoryHint: String = ""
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
            playbackSpeed = currentSpeed,
            activeContentId = activeContentId,
            isReady = isReady,
            isTimelineReady = isTimelineReady,
            isBuffering = isBuffering,
            isSeekable = !isLive || isDvrSupported,
            mediaGeneration = mediaGeneration,
            activeChannelKey = activeChannelKey,
            alternateContentId = alternateContentId,
            activeTvgId = activeTvgId,
            activeCategoryHint = activeCategoryHint
        )

        override fun isMediaReadyForSeek(): Boolean = isReady && isTimelineReady

        override fun play() {
            isPlaying = true
        }

        override fun pause() {
            isPlaying = false
        }

        override fun seekTo(positionMs: Long) {
            this.positionMs = positionMs
            seekToCalls += positionMs
        }

        override fun seekToLiveEdge() {
            seekToLiveEdgeCalls++
        }

        override fun setPlaybackSpeed(speed: Float) {
            currentSpeed = speed
        }

        override fun getCurrentPlaybackSpeed(): Float = currentSpeed
    }
}
