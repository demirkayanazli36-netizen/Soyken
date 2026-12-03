package com.example

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.category.AndroidSharedPreferencesStore
import com.example.data.category.SmartCategoryPreferences
import com.example.data.centralm3u.CentralM3uConfig
import com.example.data.centralm3u.CentralM3uDownloader
import com.example.data.centralm3u.CentralM3uFailureCategory
import com.example.data.centralm3u.CentralM3uFetchResult
import com.example.data.centralm3u.CentralM3uLocalStorage
import com.example.data.centralm3u.CentralM3uParseResult
import com.example.data.centralm3u.CentralM3uSyncManager
import com.example.data.centralm3u.CentralM3uSyncOutcome
import com.example.data.centralm3u.CentralM3uSyncScheduler
import com.example.data.centralm3u.CentralM3uUiState
import com.example.data.centralm3u.CentralM3uValidatorAndMerger
import com.example.data.centralm3u.InMemoryCentralM3uStore
import com.example.data.centralm3u.RoomCentralM3uLocalStorage
import com.example.data.model.Channel
import com.example.data.model.Playlist
import com.example.data.model.ProgramReminder
import com.example.data.repository.IptvRepository
import com.example.ui.components.FEATURE_REQUEST_EMAIL
import com.example.ui.components.FeatureRequestDispatchResult
import com.example.ui.components.FeatureRequestType
import com.example.ui.components.SmartMenuAccordionState
import com.example.ui.components.SmartMenuCopy
import com.example.ui.components.SmartMenuSection
import com.example.ui.components.buildFeatureRequestBody
import com.example.ui.components.buildFeatureRequestMailtoUriString
import com.example.ui.components.buildFeatureRequestSubject
import com.example.ui.components.dispatchFeatureRequestEmail
import com.example.ui.components.validateFeatureRequestInput
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SmartMenuAndCentralM3uRegressionTest {

    // -------------------------------------------------------------------------
    // 1. Soyken Smart Menu (Accordion Menu) & UI Cleanup Regression Tests
    // -------------------------------------------------------------------------

    @Test
    fun smartMenuAccordionStartsAllCollapsed() {
        val state = SmartMenuAccordionState()
        assertNull(state.expandedSection)
        SmartMenuSection.entries.forEach { section ->
            assertFalse("Section ${section.title} must start collapsed", state.isExpanded(section))
        }
    }

    @Test
    fun smartMenuAccordionEnforcesSingleOpenSectionAndToggleClose() {
        val state = SmartMenuAccordionState()

        // Open ÜYELİK
        state.toggle(SmartMenuSection.MEMBERSHIP)
        assertEquals(SmartMenuSection.MEMBERSHIP, state.expandedSection)
        assertTrue(state.isExpanded(SmartMenuSection.MEMBERSHIP))
        assertFalse(state.isExpanded(SmartMenuSection.PLAYLISTS))

        // Open LİSTE İŞLEMLERİ -> auto-closes ÜYELİK
        state.toggle(SmartMenuSection.PLAYLISTS)
        assertEquals(SmartMenuSection.PLAYLISTS, state.expandedSection)
        assertFalse(state.isExpanded(SmartMenuSection.MEMBERSHIP))
        assertTrue(state.isExpanded(SmartMenuSection.PLAYLISTS))

        // Tap LİSTE İŞLEMLERİ again -> collapses all
        state.toggle(SmartMenuSection.PLAYLISTS)
        assertNull(state.expandedSection)
        assertEquals(0, SmartMenuSection.entries.count { state.isExpanded(it) })

        // Open DESTEK & BİLGİ then collapseAll() on menu close
        state.toggle(SmartMenuSection.SUPPORT_INFO)
        assertTrue(state.isExpanded(SmartMenuSection.SUPPORT_INFO))
        state.collapseAll()
        assertNull(state.expandedSection)
    }

    @Test
    fun smartMenuSectionsCopyAndDynamicVersionFooterMatchSpec() {
        assertEquals(
            listOf("ÜYELİK", "LİSTE İŞLEMLERİ", "UYGULAMA AYARLARI", "DESTEK & BİLGİ"),
            SmartMenuSection.entries.map { it.title }
        )
        assertEquals("Güncel M3U Listesini Yükle", SmartMenuCopy.CENTRAL_M3U_TITLE)
        assertEquals(
            "Tek dokunuşla güncel listeye eriş",
            SmartMenuCopy.resolveCentralM3uSubtitle(isInstalled = false)
        )
        assertEquals(
            "Liste eklendi • Otomatik güncelleme aktif",
            SmartMenuCopy.resolveCentralM3uSubtitle(isInstalled = true)
        )
        assertEquals("İstek & Öneri", SmartMenuCopy.FEATURE_REQUEST_TITLE)
        assertEquals("İsteklerinizi ve önerilerinizi bize iletin.", SmartMenuCopy.FEATURE_REQUEST_SUBTITLE)
        assertEquals(
            "Soyken Play v${BuildConfig.VERSION_NAME}",
            SmartMenuCopy.formatDynamicVersionFooter(BuildConfig.VERSION_NAME)
        )
    }

    @Test
    fun testNotificationAndConnectionDiagnosticsAreCompletelyAbsentFromSmartMenu() {
        val headerFile = File("src/main/java/com/example/ui/components/SoykenHeader.kt")
        assertTrue("SoykenHeader.kt must exist", headerFile.exists())
        val headerSource = headerFile.readText(StandardCharsets.UTF_8)

        assertFalse(headerSource.contains("Test Bildirimi Gönder"))
        assertFalse(headerSource.contains("send_test_notification_menu_item"))
        assertFalse(headerSource.contains("onSendTestNotification"))
        assertFalse(headerSource.contains("Bağlantı Teşhis Raporu"))
        assertFalse(headerSource.contains("connection_diagnostics"))
        assertFalse(headerSource.contains("smart_menu_version_footer"))
        assertFalse(headerSource.contains("formatDynamicVersionFooter"))
        assertFalse(headerSource.contains("isGoldAccent"))
    }

    // -------------------------------------------------------------------------
    // 2. İstek & Öneri (Feature Request) Regression Tests
    // -------------------------------------------------------------------------

    @Test
    fun featureRequestRejectsBlankContentTitle() {
        val empty = validateFeatureRequestInput("")
        assertFalse(empty.isValid)
        assertNotNull(empty.errorMessage)

        val spaces = validateFeatureRequestInput("   \n\t  ")
        assertFalse(spaces.isValid)

        val valid = validateFeatureRequestInput("TRT Belgesel HD")
        assertTrue(valid.isValid)
        assertNull(valid.errorMessage)
    }

    @Test
    fun featureRequestProducesExactRecipientSubjectAndPrivacySafeBody() {
        assertEquals("polazmaison@gmail.com", FEATURE_REQUEST_EMAIL)
        assertEquals(
            "Soyken Play - Kanal isteği",
            buildFeatureRequestSubject(FeatureRequestType.CHANNEL_REQUEST)
        )
        assertEquals(
            "Soyken Play - Film isteği",
            buildFeatureRequestSubject(FeatureRequestType.MOVIE_REQUEST)
        )
        assertEquals(
            "Soyken Play - Dizi isteği",
            buildFeatureRequestSubject(FeatureRequestType.SERIES_REQUEST)
        )
        assertEquals(
            "Soyken Play - Özellik önerisi",
            buildFeatureRequestSubject(FeatureRequestType.FEATURE_SUGGESTION)
        )
        assertEquals(
            "Soyken Play - Diğer",
            buildFeatureRequestSubject(FeatureRequestType.OTHER)
        )

        val body = buildFeatureRequestBody(
            requestType = FeatureRequestType.CHANNEL_REQUEST,
            contentTitle = "TRT Spor Yıldız",
            additionalNote = "HD yayın eklense harika olur.",
            appVersion = "40.0"
        )
        val expected = """
            Merhaba Soyken Play,

            Talep türü: Kanal isteği
            İçerik adı / Konu: TRT Spor Yıldız
            Ek açıklama: HD yayın eklense harika olur.
            Uygulama sürümü: 40.0
        """.trimIndent()
        assertEquals(expected, body)

        // Verify zero sensitive/personal data fields are injected
        assertFalse(body.contains("uid", ignoreCase = true))
        assertFalse(body.contains("device", ignoreCase = true))
        assertFalse(body.contains("http://"))
        assertFalse(body.contains("https://"))
        assertFalse(body.contains("token", ignoreCase = true))
    }

    @Test
    fun featureRequestMailtoUriSafelyEncodesTurkishCharsAndLineBreaks() {
        val mailto = buildFeatureRequestMailtoUriString(
            requestType = FeatureRequestType.FEATURE_SUGGESTION,
            contentTitle = "Karanlık Tema & TV Kumanda",
            additionalNote = "Satır 1\nSatır 2?ğüşıöç",
            appVersion = "40.0"
        )
        assertTrue(mailto.startsWith("mailto:polazmaison@gmail.com?subject="))
        assertTrue(mailto.contains("&body="))
        assertFalse("Spaces must be %20, not raw spaces", mailto.contains(" "))
        assertFalse("Newlines must be percent-encoded", mailto.contains("\n"))
        assertTrue(mailto.contains("%0A"))
        assertTrue(mailto.contains("%26")) // '&' in content title properly encoded
    }

    @Test
    fun featureRequestReturnsFallbackWhenNoEmailClientExists() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // In default Robolectric without a registered mailto Activity, ACTION_SENDTO throws ActivityNotFoundException
        // or starts cleanly if ShadowPackageManager allows; wrap a throwing context to verify fallback deterministically.
        val noMailContext = object : android.content.ContextWrapper(context) {
            override fun startActivity(intent: android.content.Intent?) {
                throw android.content.ActivityNotFoundException("No mail client")
            }
        }
        val result = dispatchFeatureRequestEmail(
            context = noMailContext,
            requestType = FeatureRequestType.MOVIE_REQUEST,
            contentTitle = "Interstellar",
            additionalNote = "",
            appVersion = "40.0"
        )
        assertTrue(result is FeatureRequestDispatchResult.NoEmailClientFallback)
        val fallback = result as FeatureRequestDispatchResult.NoEmailClientFallback
        assertEquals("polazmaison@gmail.com", fallback.recipient)
        assertEquals("Soyken Play - Film isteği", fallback.subject)
        assertTrue(fallback.body.contains("İçerik adı / Konu: Interstellar"))
    }

    // -------------------------------------------------------------------------
    // 3. Centralized GitHub M3U Auto-Import & Auto-Update Regression Tests
    //    (Controlled Local HTTP Test Server on 127.0.0.1)
    // -------------------------------------------------------------------------

    private class RecordingScheduler : CentralM3uSyncScheduler {
        var scheduleCalls = 0
        var cancelCalls = 0
        override fun schedulePeriodicSync() { scheduleCalls++ }
        override fun cancelPeriodicSync() { cancelCalls++ }
    }

    private fun startTestHttpServer(
        handler: (com.sun.net.httpserver.HttpExchange) -> Unit
    ): Pair<HttpServer, String> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/playlist.m3u") { exchange -> handler(exchange) }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/playlist.m3u"
        return server to url
    }

    private val sampleM3uV1 = """
        #EXTM3U
        #EXTINF:-1 tvg-id="ch.news.1" group-title="Haber",Haber HD
        https://stream.example.test/live/news1.m3u8
        #EXTINF:-1 tvg-id="ch.news.2" group-title="Haber",Haber HD
        https://stream.example.test/live/news2.m3u8
        #EXTINF:-1 tvg-id="ch.sport.1" group-title="Spor",Spor 1
        https://stream.example.test/live/sport1.m3u8
    """.trimIndent()

    private val sampleM3uV2 = """
        #EXTM3U
        #EXTINF:-1 tvg-id="ch.news.1" group-title="Haber",Haber HD Plus
        https://stream.example.test/live/news1.m3u8
        #EXTINF:-1 tvg-id="ch.news.2" group-title="Haber",Haber HD
        https://stream.example.test/live/news2.m3u8
        #EXTINF:-1 tvg-id="ch.cinema.1" group-title="Sinema",Sinema 4K
        https://stream.example.test/live/cinema1.m3u8
    """.trimIndent()

    @Test
    fun oneTapCentralM3uDownloadsValidatesAndIntegratesWithHonestProgress() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repo = IptvRepository(app)
        val store = InMemoryCentralM3uStore()
        val scheduler = RecordingScheduler()
        val progressValues = mutableListOf<Float?>()

        val bytes = sampleM3uV1.toByteArray(StandardCharsets.UTF_8)
        val (server, url) = startTestHttpServer { ex ->
            ex.responseHeaders.add("ETag", "\"v1-etag\"")
            ex.responseHeaders.add("Last-Modified", "Wed, 02 Dec 2026 10:00:00 GMT")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        try {
            val downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true)
            val fetchProbe = downloader.download(url, onProgress = { progressValues.add(it) })
            assertTrue(fetchProbe is CentralM3uFetchResult.Downloaded)
            assertTrue("Known Content-Length must report real numeric progress", progressValues.any { it != null && it >= 1.0f })

            val manager = CentralM3uSyncManager(
                store = store,
                localStorage = RoomCentralM3uLocalStorage(repo),
                downloader = downloader,
                scheduler = scheduler,
                urlProvider = { url }
            )

            val outcome = manager.installOrUpdateManually(activatePlaylist = true)
            assertEquals(CentralM3uSyncOutcome.UPDATED, outcome)
            assertTrue(store.isInstalledByUser)
            assertTrue(manager.isInstalled.value)
            assertEquals(1, scheduler.scheduleCalls)
            assertTrue(manager.uiState.value is CentralM3uUiState.Success)
            assertEquals(
                "Güncel liste başarıyla yüklendi!",
                (manager.uiState.value as CentralM3uUiState.Success).message
            )

            val installed = repo.findCentralM3uPlaylistSync(store.localPlaylistId)
            assertNotNull(installed)
            assertEquals(CentralM3uConfig.PLAYLIST_DISPLAY_NAME, installed!!.name)
            assertEquals(CentralM3uConfig.PERMANENT_SOURCE_ID, installed.sourceUrl)
            assertEquals(3, installed.channelCount)
            assertTrue(installed.isActive)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun centralM3uReportsIndeterminateProgressWhenContentLengthOmitted() = runBlocking {
        val bytes = sampleM3uV1.toByteArray(StandardCharsets.UTF_8)
        val (server, url) = startTestHttpServer { ex ->
            // 0 in Sun HttpServer triggers chunked transfer encoding (no Content-Length)
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { it.write(bytes) }
        }
        try {
            val progressEvents = mutableListOf<Float?>()
            val downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true)
            val result = downloader.download(url, onProgress = { progressEvents.add(it) })
            assertTrue(result is CentralM3uFetchResult.Downloaded)
            assertTrue("Must emit null indeterminate progress when Content-Length absent", progressEvents.isNotEmpty() && progressEvents.all { it == null })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun centralM3uDetectsUpdateSkips304AndSkipsIdenticalSha256WithoutDuplicatePlaylists() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repo = IptvRepository(app)
        val store = InMemoryCentralM3uStore()
        val scheduler = RecordingScheduler()

        var mode = "V1"
        var lastIfNoneMatch: String? = null
        val (server, url) = startTestHttpServer { ex ->
            lastIfNoneMatch = ex.requestHeaders.getFirst("If-None-Match")
            when (mode) {
                "V1" -> {
                    val b = sampleM3uV1.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("ETag", "\"etag-1\"")
                    ex.sendResponseHeaders(200, b.size.toLong())
                    ex.responseBody.use { it.write(b) }
                }
                "304" -> {
                    ex.sendResponseHeaders(304, -1)
                    ex.responseBody.close()
                }
                "V1_200_SAME_BODY" -> {
                    val b = sampleM3uV1.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("ETag", "\"etag-1b\"")
                    ex.sendResponseHeaders(200, b.size.toLong())
                    ex.responseBody.use { it.write(b) }
                }
                "V2" -> {
                    val b = sampleM3uV2.toByteArray(StandardCharsets.UTF_8)
                    ex.responseHeaders.add("ETag", "\"etag-2\"")
                    ex.sendResponseHeaders(200, b.size.toLong())
                    ex.responseBody.use { it.write(b) }
                }
            }
        }

        try {
            var upsertCount = 0
            val realStorage = RoomCentralM3uLocalStorage(repo)
            val countingStorage = object : CentralM3uLocalStorage {
                override suspend fun getAllPlaylists() = realStorage.getAllPlaylists()
                override suspend fun findCentralPlaylist(storedPlaylistId: Long) =
                    realStorage.findCentralPlaylist(storedPlaylistId)
                override suspend fun upsertCentralPlaylistAtomically(
                    channels: List<Channel>,
                    storedPlaylistId: Long,
                    activatePlaylist: Boolean,
                    allowCreate: Boolean,
                    isPremium: Boolean
                ): Playlist? {
                    upsertCount++
                    return realStorage.upsertCentralPlaylistAtomically(
                        channels = channels,
                        storedPlaylistId = storedPlaylistId,
                        activatePlaylist = activatePlaylist,
                        allowCreate = allowCreate,
                        isPremium = isPremium
                    )
                }
                override suspend fun setActivePlaylist(playlistId: Long) =
                    realStorage.setActivePlaylist(playlistId)
            }

            val manager = CentralM3uSyncManager(
                store = store,
                localStorage = countingStorage,
                downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true),
                scheduler = scheduler,
                urlProvider = { url }
            )

            // 1. Initial install (V1)
            assertEquals(CentralM3uSyncOutcome.UPDATED, manager.installOrUpdateManually())
            val firstId = store.localPlaylistId
            assertEquals(1, upsertCount)

            // 2. HTTP 304 -> sends If-None-Match and skips DB write
            mode = "304"
            assertEquals(
                CentralM3uSyncOutcome.ALREADY_UP_TO_DATE,
                manager.runBackgroundAutoUpdateIfEligible(forceCheck = true)
            )
            assertEquals("\"etag-1\"", lastIfNoneMatch)
            assertEquals(1, upsertCount)

            // 3. HTTP 200 with identical body -> SHA-256 unchanged skips DB write
            mode = "V1_200_SAME_BODY"
            assertEquals(
                CentralM3uSyncOutcome.ALREADY_UP_TO_DATE,
                manager.runBackgroundAutoUpdateIfEligible(forceCheck = true)
            )
            assertEquals(1, upsertCount)

            // 4. Updated V2 -> updates same playlist in-place without duplicates
            mode = "V2"
            assertEquals(
                CentralM3uSyncOutcome.UPDATED,
                manager.runBackgroundAutoUpdateIfEligible(forceCheck = true)
            )
            assertEquals(2, upsertCount)
            assertEquals("Must preserve exact same local playlist ID", firstId, store.localPlaylistId)

            val allPlaylists = com.example.data.local.AppDatabase.getInstance(app)
                .playlistDao()
                .getAllPlaylistsSync()
                .filter { it.sourceUrl == CentralM3uConfig.PERMANENT_SOURCE_ID }
            assertEquals("Must never create duplicate playlists", 1, allPlaylists.size)
            assertEquals(3, allPlaylists.first().channelCount)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun rapidTapsExecuteSingleConcurrentDownloadWithoutDuplication() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repo = IptvRepository(app)
        val store = InMemoryCentralM3uStore()
        val requestCounter = AtomicInteger(0)

        val bytes = sampleM3uV1.toByteArray(StandardCharsets.UTF_8)
        val (server, url) = startTestHttpServer { ex ->
            requestCounter.incrementAndGet()
            Thread.sleep(150)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        try {
            val manager = CentralM3uSyncManager(
                store = store,
                localStorage = RoomCentralM3uLocalStorage(repo),
                downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true),
                urlProvider = { url }
            )

            val outcomes = (1..5).map {
                async { manager.installOrUpdateManually() }
            }.awaitAll()

            assertEquals("Single-flight mutex must permit exactly 1 download", 1, requestCounter.get())
            assertEquals(1, outcomes.count { it == CentralM3uSyncOutcome.UPDATED })
            assertEquals(4, outcomes.count { it == CentralM3uSyncOutcome.SKIPPED_ALREADY_IN_PROGRESS })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun invalidM3uAndFailedUpdatesPreserveExistingWorkingPlaylistIntact() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repo = IptvRepository(app)
        val store = InMemoryCentralM3uStore()

        // Validator unit checks
        assertTrue(CentralM3uValidatorAndMerger.validateAndParse("<html><body>404 Not Found</body></html>", 1L) is CentralM3uParseResult.Invalid)
        assertTrue(CentralM3uValidatorAndMerger.validateAndParse("{\"error\":\"not found\"}", 1L) is CentralM3uParseResult.Invalid)
        assertTrue(CentralM3uValidatorAndMerger.validateAndParse("just random text", 1L) is CentralM3uParseResult.Invalid)
        assertTrue(CentralM3uValidatorAndMerger.validateAndParse("", 1L) is CentralM3uParseResult.Invalid)
        val directHls = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:6\n#EXTINF:6.0,\nseg1.ts"
        assertTrue(CentralM3uValidatorAndMerger.validateAndParse(directHls, 1L) is CentralM3uParseResult.Invalid)

        var responseMode = "VALID"
        val (server, url) = startTestHttpServer { ex ->
            when (responseMode) {
                "VALID" -> {
                    val b = sampleM3uV1.toByteArray(StandardCharsets.UTF_8)
                    ex.sendResponseHeaders(200, b.size.toLong())
                    ex.responseBody.use { it.write(b) }
                }
                "HTML_ERROR" -> {
                    val b = "<!DOCTYPE html><html><body>Rate limited</body></html>".toByteArray(StandardCharsets.UTF_8)
                    ex.sendResponseHeaders(200, b.size.toLong())
                    ex.responseBody.use { it.write(b) }
                }
                "HTTP_500" -> {
                    val b = "Internal Server Error".toByteArray(StandardCharsets.UTF_8)
                    ex.sendResponseHeaders(500, b.size.toLong())
                    ex.responseBody.use { it.write(b) }
                }
            }
        }

        try {
            val manager = CentralM3uSyncManager(
                store = store,
                localStorage = RoomCentralM3uLocalStorage(repo),
                downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true, maxTransientRetries = 0),
                urlProvider = { url }
            )

            assertEquals(CentralM3uSyncOutcome.UPDATED, manager.installOrUpdateManually())
            val playlistId = store.localPlaylistId

            // Corrupt HTML response must fail safely & keep V1 untouched
            responseMode = "HTML_ERROR"
            assertEquals(CentralM3uSyncOutcome.FAILED_INVALID_M3U, manager.installOrUpdateManually())
            assertEquals(CentralM3uConfig.UI_MSG_ERROR, (manager.uiState.value as CentralM3uUiState.Error).message)
            val afterHtml = repo.findCentralM3uPlaylistSync(playlistId)
            assertNotNull(afterHtml)
            assertEquals(3, afterHtml!!.channelCount)

            // HTTP 500 must fail safely & keep V1 untouched
            responseMode = "HTTP_500"
            assertEquals(CentralM3uSyncOutcome.FAILED_DOWNLOAD, manager.installOrUpdateManually())
            val after500 = repo.findCentralM3uPlaylistSync(playlistId)
            assertNotNull(after500)
            assertEquals(3, after500!!.channelCount)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun updatePreservesFavoritesWatchHistoryRemindersAndSmartCategoryPrefsWithoutTitleOnlyCollision() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repo = IptvRepository(app)
        val store = InMemoryCentralM3uStore()
        val prefs = app.getSharedPreferences("test_smart_cat_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        val smartCategoryPrefs = SmartCategoryPreferences(AndroidSharedPreferencesStore(prefs))

        var bodyText = sampleM3uV1
        val (server, url) = startTestHttpServer { ex ->
            val b = bodyText.toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }

        try {
            val manager = CentralM3uSyncManager(
                store = store,
                localStorage = RoomCentralM3uLocalStorage(repo),
                downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true),
                urlProvider = { url }
            )

            // Install V1
            assertEquals(CentralM3uSyncOutcome.UPDATED, manager.installOrUpdateManually())
            val playlistId = store.localPlaylistId

            val db = com.example.data.local.AppDatabase.getInstance(app)
            val v1Channels = db.channelDao().getChannelsForPlaylistSync(playlistId)
            // Favorite ONLY ch.news.1 ("Haber HD" #1), NOT ch.news.2 ("Haber HD" #2 with same title!)
            val news1 = v1Channels.first { it.tvgId == "ch.news.1" }
            val news2 = v1Channels.first { it.tvgId == "ch.news.2" }
            db.channelDao().setFavorite(news1.id, true)
            assertFalse(news2.isFavorite)

            // Save VOD watch progress, channel reminder, and pinned Smart Category under playlistId
            repo.savePlaybackProgress(news1, positionMs = 45_000L, durationMs = 180_000L, isLive = false)
            repo.addReminder(
                ProgramReminder(
                    programId = "ch_${news1.id}_2100",
                    channelId = news1.id,
                    channelName = news1.name,
                    programTitle = "21:00",
                    startTime = System.currentTimeMillis() + 3_600_000L
                )
            )
            smartCategoryPrefs.togglePinnedCategory(playlistId, "cat:haber")

            // Update to V2 (news1 renamed to "Haber HD Plus", sport1 removed, cinema1 added)
            bodyText = sampleM3uV2
            assertEquals(
                CentralM3uSyncOutcome.UPDATED,
                manager.runBackgroundAutoUpdateIfEligible(forceCheck = true)
            )

            val v2Channels = com.example.data.local.AppDatabase.getInstance(app)
                .channelDao()
                .getChannelsForPlaylistSync(playlistId)
            assertEquals(3, v2Channels.size)

            val updatedNews1 = v2Channels.first { it.tvgId == "ch.news.1" }
            val updatedNews2 = v2Channels.first { it.tvgId == "ch.news.2" }
            assertTrue("Favorited channel must preserve favorite across rename/update", updatedNews1.isFavorite)
            assertFalse("Same-titled different stream must NOT falsely inherit favorite", updatedNews2.isFavorite)
            assertTrue("Removed channel must be dropped", v2Channels.none { it.tvgId == "ch.sport.1" })
            assertTrue("New channel must be added", v2Channels.any { it.tvgId == "ch.cinema.1" })

            // Verify watch history, reminder remap, and pinned Smart Category survived
            val progress = repo.getPlaybackProgressSync(news1.streamUrl)
            assertNotNull(progress)
            assertEquals(45_000L, progress!!.positionMs)

            val reminders = com.example.data.local.AppDatabase.getInstance(app)
                .reminderDao()
                .getAllRemindersSync()
            val remapped = reminders.firstOrNull { it.programId == "ch_${news1.id}_2100" }
            assertNotNull(remapped)
            assertEquals("Reminder channelId must remap to refreshed channel row", updatedNews1.id, remapped!!.channelId)

            assertTrue(
                "Pinned Smart Category must survive in-place playlist update",
                smartCategoryPrefs.getPinnedCategoryIds(playlistId).contains("cat:haber")
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun deletedCentralPlaylistIsNeverAutoReAddedAndNeverAutoInstalledForNewUsers() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repo = IptvRepository(app)
        val store = InMemoryCentralM3uStore()
        val scheduler = RecordingScheduler()
        val hits = AtomicInteger(0)

        val bytes = sampleM3uV1.toByteArray(StandardCharsets.UTF_8)
        val (server, url) = startTestHttpServer { ex ->
            hits.incrementAndGet()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        try {
            val manager = CentralM3uSyncManager(
                store = store,
                localStorage = RoomCentralM3uLocalStorage(repo),
                downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true),
                scheduler = scheduler,
                urlProvider = { url }
            )

            // 1. Fresh user who NEVER installed -> background sync does nothing (0 HTTP hits)
            assertEquals(
                CentralM3uSyncOutcome.SKIPPED_NOT_INSTALLED,
                manager.runBackgroundAutoUpdateIfEligible(forceCheck = true)
            )
            assertEquals(0, hits.get())

            // 2. User installs via one-tap
            assertEquals(CentralM3uSyncOutcome.UPDATED, manager.installOrUpdateManually())
            val installed = repo.findCentralM3uPlaylistSync(store.localPlaylistId)!!
            assertEquals(1, hits.get())

            // 3. User deletes "Soyken Güncel M3U" from Oynatma Listelerim
            repo.deletePlaylist(installed)
            manager.onPlaylistDeleted(installed)
            assertFalse(store.isInstalledByUser)
            assertFalse(manager.isInstalled.value)
            assertEquals(1, scheduler.cancelCalls)

            // 4. Subsequent background/launch/resume/periodic sync MUST NEVER re-add it
            assertEquals(
                CentralM3uSyncOutcome.SKIPPED_NOT_INSTALLED,
                manager.runBackgroundAutoUpdateIfEligible(forceCheck = true)
            )
            assertEquals("Deleted playlist must trigger 0 background network calls", 1, hits.get())
            assertNull(repo.findCentralM3uPlaylistSync())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun backgroundUpdatePreservesOtherUserPlaylistsAndDoesNotSwitchActivePlaylist() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val repo = IptvRepository(app)
        val store = InMemoryCentralM3uStore()

        var bodyText = sampleM3uV1
        val (server, url) = startTestHttpServer { ex ->
            val b = bodyText.toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }

        try {
            val manager = CentralM3uSyncManager(
                store = store,
                localStorage = RoomCentralM3uLocalStorage(repo),
                downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true),
                urlProvider = { url }
            )

            // Install central M3U first
            assertEquals(CentralM3uSyncOutcome.UPDATED, manager.installOrUpdateManually())

            // User adds and activates their own separate personal playlist
            val personalM3u = """
                #EXTM3U
                #EXTINF:-1 group-title="Özel",Benim Kanalım
                https://personal.example.test/my.m3u8
            """.trimIndent()
            val personalResult = repo.importFromString("Kişisel Listem", personalM3u)
            assertTrue(personalResult.isSuccess)
            val personalPlaylist = personalResult.getOrThrow()

            // Background update arrives for central M3U
            bodyText = sampleM3uV2
            assertEquals(
                CentralM3uSyncOutcome.UPDATED,
                manager.runBackgroundAutoUpdateIfEligible(forceCheck = true)
            )

            // Personal playlist must remain active and 100% untouched
            val active = repo.getActivePlaylistSync()
            assertEquals(personalPlaylist.id, active?.id)
            val personalChannels = com.example.data.local.AppDatabase.getInstance(app)
                .channelDao()
                .getChannelsForPlaylistSync(personalPlaylist.id)
            assertEquals(1, personalChannels.size)
            assertEquals("Benim Kanalım", personalChannels.first().name)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun securityRejectsCleartextHttpEmbeddedCredentialsOversizedPayloadAndOfflineGracefully() = runBlocking {
        // Production URL policy checks
        assertTrue(CentralM3uConfig.isValidDownloadUrl("https://raw.githubusercontent.com/org/repo/main/list.m3u"))
        assertFalse(CentralM3uConfig.isValidDownloadUrl("http://raw.githubusercontent.com/org/repo/main/list.m3u"))
        assertFalse(CentralM3uConfig.isValidDownloadUrl("https://user:pass@raw.githubusercontent.com/org/repo/main/list.m3u"))
        assertFalse(CentralM3uConfig.isValidDownloadUrl("https://ghp_secret@raw.githubusercontent.com/org/repo/main/list.m3u"))
        assertFalse(CentralM3uConfig.isValidDownloadUrl(""))

        // Oversized payload test
        val oversized = "#EXTM3U\n" + "A".repeat(4_096)
        val (server, url) = startTestHttpServer { ex ->
            val b = oversized.toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        try {
            val strictDownloader = CentralM3uDownloader(
                maxFileSizeBytes = 1_024L,
                allowLoopbackHttpForTest = true,
                maxTransientRetries = 0
            )
            val oversizeResult = strictDownloader.download(url)
            assertTrue(oversizeResult is CentralM3uFetchResult.Failure)
            assertEquals(
                CentralM3uFailureCategory.SIZE_LIMIT_EXCEEDED,
                (oversizeResult as CentralM3uFetchResult.Failure).category
            )
        } finally {
            server.stop(0)
        }

        // Offline / unreachable port fails cleanly without exposing technical details in UI message
        val offlineManager = CentralM3uSyncManager(
            store = InMemoryCentralM3uStore(),
            localStorage = RoomCentralM3uLocalStorage(IptvRepository(ApplicationProvider.getApplicationContext())),
            downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true, maxTransientRetries = 0),
            urlProvider = { "http://127.0.0.1:1/unreachable.m3u" }
        )
        assertEquals(CentralM3uSyncOutcome.FAILED_DOWNLOAD, offlineManager.installOrUpdateManually())
        val uiErr = offlineManager.uiState.value as CentralM3uUiState.Error
        assertEquals("Güncel liste yüklenemedi. Lütfen daha sonra tekrar deneyin.", uiErr.message)
        assertFalse(uiErr.message.contains("127.0.0.1"))
        assertFalse(uiErr.message.contains("http"))
    }

    // -------------------------------------------------------------------------
    // 4. Option B Access Policy, Concurrency & Delete-Race Regression Tests
    // -------------------------------------------------------------------------

    private val personalSampleM3u = """
        #EXTM3U
        #EXTINF:-1 group-title="Özel",Kişisel Kanal 1
        https://personal.example.test/live/ch1.m3u8
    """.trimIndent()

    @Test
    fun freeUserWithZeroUserPlaylistsCanInstallCentralM3uAsVip() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = com.example.data.local.AppDatabase.getInstance(app)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { db.clearAllTables() }
        val repo = IptvRepository(app)
        // Demo playlist does not count toward Free 1-playlist limit
        repo.initializeDemoIfEmpty()

        val store = InMemoryCentralM3uStore()
        val bytes = sampleM3uV1.toByteArray(StandardCharsets.UTF_8)
        val (server, url) = startTestHttpServer { ex ->
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        try {
            val manager = CentralM3uSyncManager(
                store = store,
                localStorage = RoomCentralM3uLocalStorage(repo),
                downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true),
                urlProvider = { url }
            )
            val outcome = manager.installOrUpdateManually(activatePlaylist = true, isPremium = false)
            assertEquals(CentralM3uSyncOutcome.UPDATED, outcome)
            val installed = repo.findCentralM3uPlaylistSync(store.localPlaylistId)
            assertNotNull(installed)
            assertEquals("VİP", installed!!.name)
            assertEquals("soyken://central-github-m3u", installed.sourceUrl)
            assertEquals(1, com.example.billing.PremiumGatePolicy.countUserPlaylists(repo.getAllPlaylistsSync()))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun freeUserWithExistingPersonalPlaylistCannotAddCentralM3uAndPersonalRemainsUntouched() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = com.example.data.local.AppDatabase.getInstance(app)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { db.clearAllTables() }
        val repo = IptvRepository(app)

        val personal = repo.importFromString("Benim Listem", personalSampleM3u, isPremium = false).getOrThrow()
        val hits = AtomicInteger(0)
        val bytes = sampleM3uV1.toByteArray(StandardCharsets.UTF_8)
        val (server, url) = startTestHttpServer { ex ->
            hits.incrementAndGet()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        try {
            val manager = CentralM3uSyncManager(
                store = InMemoryCentralM3uStore(),
                localStorage = RoomCentralM3uLocalStorage(repo),
                downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true),
                urlProvider = { url }
            )
            val outcome = manager.installOrUpdateManually(activatePlaylist = true, isPremium = false)
            assertEquals(CentralM3uSyncOutcome.SKIPPED_FREE_PLAYLIST_LIMIT, outcome)
            assertEquals("Blocked free user must not even start network download", 0, hits.get())
            assertNull(repo.findCentralM3uPlaylistSync())

            // Existing personal playlist must remain completely intact & active
            val playlists = repo.getAllPlaylistsSync()
            assertEquals(1, playlists.size)
            assertEquals(personal.id, playlists.first().id)
            assertEquals("Benim Listem", playlists.first().name)
            assertTrue(playlists.first().isActive)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun freeUserWithExistingCentralM3uCanManuallyAndAutomaticallyUpdateForFreeAndCannotAddSecondPersonalPlaylist() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = com.example.data.local.AppDatabase.getInstance(app)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { db.clearAllTables() }
        val repo = IptvRepository(app)
        val store = InMemoryCentralM3uStore()

        var bodyText = sampleM3uV1
        val (server, url) = startTestHttpServer { ex ->
            val b = bodyText.toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        try {
            val manager = CentralM3uSyncManager(
                store = store,
                localStorage = RoomCentralM3uLocalStorage(repo),
                downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true),
                urlProvider = { url }
            )

            // 1. Free user installs central M3U (count = 1)
            assertEquals(
                CentralM3uSyncOutcome.UPDATED,
                manager.installOrUpdateManually(activatePlaylist = true, isPremium = false)
            )
            val originalId = store.localPlaylistId

            // 2. Free user taps button again with V2 -> manual update succeeds FREE, no duplicate
            bodyText = sampleM3uV2
            assertEquals(
                CentralM3uSyncOutcome.UPDATED,
                manager.installOrUpdateManually(activatePlaylist = true, isPremium = false)
            )
            assertEquals(originalId, store.localPlaylistId)
            assertEquals(1, com.example.billing.PremiumGatePolicy.countUserPlaylists(repo.getAllPlaylistsSync()))

            // 3. Background auto-update with V1 -> succeeds FREE, no duplicate
            bodyText = sampleM3uV1
            assertEquals(
                CentralM3uSyncOutcome.UPDATED,
                manager.runBackgroundAutoUpdateIfEligible(forceCheck = true)
            )
            assertEquals(originalId, store.localPlaylistId)

            // 4. Scenario 5: Free user with central M3U cannot add a 2nd personal playlist
            assertFalse(
                com.example.billing.PremiumGatePolicy.canAddAnotherUserPlaylist(
                    isPremium = false,
                    playlists = repo.getAllPlaylistsSync()
                )
            )
            val secondPersonal = repo.importFromString("İkinci Liste", personalSampleM3u, isPremium = false)
            assertTrue(secondPersonal.isFailure)
            assertTrue(secondPersonal.exceptionOrNull() is com.example.data.repository.FreePlaylistLimitExceededException)
            assertEquals(1, com.example.billing.PremiumGatePolicy.countUserPlaylists(repo.getAllPlaylistsSync()))

            // 5. Scenario 4: After deleting central M3U, Free user with 0 playlists can reinstall it
            val installed = repo.findCentralM3uPlaylistSync(originalId)!!
            manager.onPlaylistDeleted(installed)
            repo.deletePlaylist(installed)
            assertEquals(0, com.example.billing.PremiumGatePolicy.countUserPlaylists(repo.getAllPlaylistsSync()))

            assertEquals(
                CentralM3uSyncOutcome.UPDATED,
                manager.installOrUpdateManually(activatePlaylist = true, isPremium = false)
            )
            assertNotNull(repo.findCentralM3uPlaylistSync())
            assertEquals(1, com.example.billing.PremiumGatePolicy.countUserPlaylists(repo.getAllPlaylistsSync()))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun premiumUserWithExistingPlaylistsCanAddAndUpdateCentralM3uWithoutDuplicatesOrInterference() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = com.example.data.local.AppDatabase.getInstance(app)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { db.clearAllTables() }
        val repo = IptvRepository(app)

        val p1 = repo.importFromString("Kişisel 1", personalSampleM3u, isPremium = true).getOrThrow()
        val p2 = repo.importFromString("Kişisel 2", personalSampleM3u, isPremium = true).getOrThrow()
        val store = InMemoryCentralM3uStore()

        var bodyText = sampleM3uV1
        val (server, url) = startTestHttpServer { ex ->
            val b = bodyText.toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        try {
            val manager = CentralM3uSyncManager(
                store = store,
                localStorage = RoomCentralM3uLocalStorage(repo),
                downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true),
                urlProvider = { url }
            )

            assertEquals(
                CentralM3uSyncOutcome.UPDATED,
                manager.installOrUpdateManually(activatePlaylist = true, isPremium = true)
            )
            val centralId = store.localPlaylistId
            assertEquals(3, com.example.billing.PremiumGatePolicy.countUserPlaylists(repo.getAllPlaylistsSync()))

            // Updating again must never duplicate central playlist and must keep p1 & p2 intact
            bodyText = sampleM3uV2
            assertEquals(
                CentralM3uSyncOutcome.UPDATED,
                manager.installOrUpdateManually(activatePlaylist = true, isPremium = true)
            )
            val all = repo.getAllPlaylistsSync()
            assertEquals(1, all.count { it.sourceUrl == CentralM3uConfig.PERMANENT_SOURCE_ID })
            assertEquals(centralId, store.localPlaylistId)
            assertTrue(all.any { it.id == p1.id && it.name == "Kişisel 1" })
            assertTrue(all.any { it.id == p2.id && it.name == "Kişisel 2" })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun concurrentPersonalAndCentralImportsCannotExceedFreeOnePlaylistLimit() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = com.example.data.local.AppDatabase.getInstance(app)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { db.clearAllTables() }
        val repo = IptvRepository(app)

        val downloadStarted = java.util.concurrent.CountDownLatch(1)
        val allowFinishDownload = java.util.concurrent.CountDownLatch(1)
        val bytes = sampleM3uV1.toByteArray(StandardCharsets.UTF_8)
        val (server, url) = startTestHttpServer { ex ->
            downloadStarted.countDown()
            allowFinishDownload.await(3, java.util.concurrent.TimeUnit.SECONDS)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        try {
            val manager = CentralM3uSyncManager(
                store = InMemoryCentralM3uStore(),
                localStorage = RoomCentralM3uLocalStorage(repo),
                downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true),
                urlProvider = { url }
            )

            // Launch central M3U install as Free user (0 playlists at start)
            val centralJob = async(kotlinx.coroutines.Dispatchers.IO) {
                manager.installOrUpdateManually(activatePlaylist = true, isPremium = false)
            }
            assertTrue(downloadStarted.await(3, java.util.concurrent.TimeUnit.SECONDS))

            // While central M3U is mid-download, Free user inserts a personal playlist!
            val personalResult = repo.importFromString("Eşzamanlı Kişisel", personalSampleM3u, isPremium = false)
            assertTrue(personalResult.isSuccess)

            // Let central M3U finish downloading and try to commit inside Room transaction
            allowFinishDownload.countDown()
            val centralOutcome = centralJob.await()

            assertEquals(CentralM3uSyncOutcome.SKIPPED_FREE_PLAYLIST_LIMIT, centralOutcome)
            assertEquals(
                "Free 1-playlist limit must NEVER be exceeded under concurrent imports",
                1,
                com.example.billing.PremiumGatePolicy.countUserPlaylists(repo.getAllPlaylistsSync())
            )
            assertNull(repo.findCentralM3uPlaylistSync())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun deleteVsUpdateRaceConditionNeverResurrectsDeletedCentralPlaylist() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = com.example.data.local.AppDatabase.getInstance(app)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { db.clearAllTables() }
        val repo = IptvRepository(app)
        val store = InMemoryCentralM3uStore()
        val scheduler = RecordingScheduler()

        val v2DownloadStarted = java.util.concurrent.CountDownLatch(1)
        val allowV2Finish = java.util.concurrent.CountDownLatch(1)
        var serveV2 = false
        val (server, url) = startTestHttpServer { ex ->
            if (!serveV2) {
                val b = sampleM3uV1.toByteArray(StandardCharsets.UTF_8)
                ex.sendResponseHeaders(200, b.size.toLong())
                ex.responseBody.use { it.write(b) }
            } else {
                v2DownloadStarted.countDown()
                allowV2Finish.await(3, java.util.concurrent.TimeUnit.SECONDS)
                val b = sampleM3uV2.toByteArray(StandardCharsets.UTF_8)
                ex.sendResponseHeaders(200, b.size.toLong())
                ex.responseBody.use { it.write(b) }
            }
        }
        try {
            val manager = CentralM3uSyncManager(
                store = store,
                localStorage = RoomCentralM3uLocalStorage(repo),
                downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true),
                scheduler = scheduler,
                urlProvider = { url }
            )

            // Install V1
            assertEquals(CentralM3uSyncOutcome.UPDATED, manager.installOrUpdateManually(isPremium = false))
            val installed = repo.findCentralM3uPlaylistSync(store.localPlaylistId)!!

            // Trigger background V2 update; pause mid-download
            serveV2 = true
            val updateJob = async(kotlinx.coroutines.Dispatchers.IO) {
                manager.runBackgroundAutoUpdateIfEligible(forceCheck = true)
            }
            assertTrue(v2DownloadStarted.await(3, java.util.concurrent.TimeUnit.SECONDS))

            // User deletes central playlist WHILE V2 download is in flight
            manager.onPlaylistDeleted(installed)
            repo.deletePlaylist(installed)

            // Release V2 response
            allowV2Finish.countDown()
            val raceOutcome = updateJob.await()

            assertEquals(CentralM3uSyncOutcome.SKIPPED_NOT_INSTALLED, raceOutcome)
            assertFalse(store.isInstalledByUser)
            assertFalse(manager.isInstalled.value)
            assertNull("In-flight update MUST NEVER resurrect a deleted central playlist", repo.findCentralM3uPlaylistSync())
            assertTrue(scheduler.cancelCalls >= 1)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun realGitHubRawUrlConfigurationAndTurkishEncodingAreExactAndSafe() {
        val url = CentralM3uConfig.GITHUB_RAW_M3U_URL
        assertEquals(
            "https://raw.githubusercontent.com/demirkayanazli36-netizen/soykenm.3u/main/V%C4%B0P.m3u",
            url
        )
        assertEquals("VİP", CentralM3uConfig.PLAYLIST_DISPLAY_NAME)
        assertEquals("soyken://central-github-m3u", CentralM3uConfig.PERMANENT_SOURCE_ID)
        assertTrue("Turkish capital İ must remain percent-encoded as %C4%B0", url.contains("V%C4%B0P.m3u"))
        assertTrue(CentralM3uConfig.isValidDownloadUrl(url))

        // Reject GitHub HTML repo pages and .git clone URLs
        assertFalse(CentralM3uConfig.isValidDownloadUrl("https://github.com/demirkayanazli36-netizen/soykenm.3u"))
        assertFalse(CentralM3uConfig.isValidDownloadUrl("https://github.com/demirkayanazli36-netizen/soykenm.3u.git"))
        assertFalse(CentralM3uConfig.isValidDownloadUrl("https://raw.githubusercontent.com/org/repo/main/list.git"))
    }

    @Test
    fun readOnlyLiveGitHubRawDownloadValidatesAndParsesWithRealM3uParser() = runBlocking {
        // Read-only test against the verified live GitHub RAW M3U URL (never modifies repository,
        // never logs stream URLs, usernames, passwords, or credentials).
        val downloader = CentralM3uDownloader(allowLoopbackHttpForTest = false)
        val firstFetch = downloader.download(CentralM3uConfig.GITHUB_RAW_M3U_URL, bypassCache = true)
        assertTrue("Live GitHub RAW HTTPS fetch must succeed", firstFetch is CentralM3uFetchResult.Downloaded)

        val downloaded = firstFetch as CentralM3uFetchResult.Downloaded
        assertTrue("File size must be > 0", downloaded.contentLengthBytes > 0L)
        assertTrue("File size must stay under 25 MB limit", downloaded.contentLengthBytes <= CentralM3uConfig.MAX_FILE_SIZE_BYTES)
        assertEquals("SHA-256 must be 64-char lowercase hex", 64, downloaded.sha256.length)
        assertFalse("ETag should be provided by GitHub RAW CDN", downloaded.etag.isNullOrBlank())

        // Parse with real validator + M3uParser
        val parsed = CentralM3uValidatorAndMerger.validateAndParse(downloaded.content, playlistId = 1L)
        assertTrue("Live GitHub M3U must pass strict validation and parsing", parsed is CentralM3uParseResult.Valid)
        val channels = (parsed as CentralM3uParseResult.Valid).channels
        assertTrue("Parsed channel list must be non-empty", channels.size >= 100)

        // Verify UTF-8 Turkish character fidelity in parsed channel/category metadata (without logging URLs)
        val hasTurkishMetadata = channels.any { ch ->
            val meta = "${ch.name} ${ch.category}"
            meta.any { it in "çğıöşüÇĞİÖŞÜ" }
        }
        assertTrue("Parsed Turkish channel/category metadata must preserve UTF-8 characters", hasTurkishMetadata)

        // Verify conditional HTTP 304 Not Modified with ETag
        val conditionalFetch = downloader.download(
            url = CentralM3uConfig.GITHUB_RAW_M3U_URL,
            etag = downloaded.etag,
            lastModified = downloaded.lastModified,
            bypassCache = false
        )
        assertTrue(
            "Conditional fetch with GitHub ETag must return NotModified or identical SHA-256",
            conditionalFetch is CentralM3uFetchResult.NotModified ||
                (conditionalFetch is CentralM3uFetchResult.Downloaded && conditionalFetch.sha256 == downloaded.sha256)
        )
    }

    @Test
    fun backgroundUpdateDoesNotInterruptActivePlaybackAndPremiumExpiryFollowsExistingPolicy() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val db = com.example.data.local.AppDatabase.getInstance(app)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { db.clearAllTables() }
        val repo = IptvRepository(app)
        val store = InMemoryCentralM3uStore()

        var bodyText = sampleM3uV1
        val (server, url) = startTestHttpServer { ex ->
            val b = bodyText.toByteArray(StandardCharsets.UTF_8)
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        try {
            val manager = CentralM3uSyncManager(
                store = store,
                localStorage = RoomCentralM3uLocalStorage(repo),
                downloader = CentralM3uDownloader(allowLoopbackHttpForTest = true),
                urlProvider = { url }
            )
            assertEquals(CentralM3uSyncOutcome.UPDATED, manager.installOrUpdateManually(isPremium = false))

            val vm = com.example.ui.viewmodel.MainViewModel(app)
            val activeStream = Channel(
                id = 909L,
                playlistId = store.localPlaylistId,
                name = "Haber HD",
                streamUrl = "https://stream.example.test/live/news1.m3u8",
                category = "Haber",
                channelNumber = 1
            )
            vm.playChannel(activeStream)
            assertEquals(activeStream.id, vm.playingChannel.value?.id)

            // Trigger background update to V2 -> active playback in ViewModel MUST NOT be interrupted
            bodyText = sampleM3uV2
            assertEquals(CentralM3uSyncOutcome.UPDATED, manager.runBackgroundAutoUpdateIfEligible(forceCheck = true))
            assertEquals(activeStream.id, vm.playingChannel.value?.id)
            assertEquals(activeStream.streamUrl, vm.playingChannel.value?.streamUrl)

            // Premium expiry keeps existing policy:
            // When Premium expires with 2 playlists already stored, user cannot add a 3rd playlist
            // until renewing, while existing central M3U ("VİP") can still be updated in-place.
            repo.importFromString("Premium Dönemi Listem", personalSampleM3u, isPremium = true).getOrThrow()
            val now = System.currentTimeMillis()
            val expiredStatus = com.example.billing.PremiumStatus(
                isActive = true,
                subscriptionState = "ACTIVE",
                expiryTimeMillis = now - 5_000L
            )
            assertFalse(expiredStatus.isEffectivelyPremium(now))
            assertFalse(
                com.example.billing.PremiumGatePolicy.canAddAnotherUserPlaylist(
                    isPremium = expiredStatus.isEffectivelyPremium(now),
                    playlists = repo.getAllPlaylistsSync()
                )
            )
            // Updating existing central M3U still works after expiry (update != create)
            bodyText = sampleM3uV1
            assertEquals(
                CentralM3uSyncOutcome.UPDATED,
                manager.installOrUpdateManually(activatePlaylist = true, isPremium = expiredStatus.isEffectivelyPremium(now))
            )
        } finally {
            server.stop(0)
        }
    }
}
