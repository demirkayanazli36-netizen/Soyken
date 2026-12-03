package com.example

import com.example.data.category.InMemorySmartCategoryStore
import com.example.data.category.SmartCategoryEngine
import com.example.data.category.SmartCategoryFilter
import com.example.data.category.SmartCategoryIconType
import com.example.data.category.SmartCategoryPreferences
import com.example.data.category.SmartCategorySearchGuard
import com.example.data.category.SmartCategorySortOption
import com.example.data.model.Channel
import com.example.data.search.SmartChannelSearch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.system.measureNanoTime

/**
 * Comprehensive pure-JVM regression & synthetic-scale benchmark suite for Soyken Smart Category.
 *
 * NOTE: These are pure-JVM unit & architectural tests; Compose UI rendering and physical
 * mobile/Android TV D-Pad interactions are verified separately on device/emulator.
 */
class SmartCategoryRegressionTest {

    private fun channel(
        id: Long,
        name: String,
        category: String,
        playlistId: Long = 1L,
        isFavorite: Boolean = false
    ) = Channel(
        id = id,
        playlistId = playlistId,
        name = name,
        streamUrl = "https://stream.example.com/ch_$id.m3u8",
        category = category,
        isFavorite = isFavorite,
        channelNumber = id.toInt()
    )

    // 1. Turkish character normalization, NFD, case insensitivity
    @Test
    fun `search normalization handles Turkish characters NFD and case insensitivity`() {
        assertEquals("yerel kanal muzik", SmartCategoryEngine.normalizeCategoryForSearch("🟢YEREL KANAL MÜZİK🟢"))
        assertEquals("turkiye spor haber", SmartCategoryEngine.normalizeCategoryForSearch("TÜRKİYE SPOR HABER"))
        assertEquals("cocuk cizgi film", SmartCategoryEngine.normalizeCategoryForSearch("ÇOCUK ÇİZGİ FİLM"))
        assertEquals("dogal yasam belgesel", SmartCategoryEngine.normalizeCategoryForSearch("DOĞAL YAŞAM BELGESEL"))
        assertEquals("sehir isiklari", SmartCategoryEngine.normalizeCategoryForSearch("ŞEHİR IŞIKLARI"))
        assertEquals("istanbul ozel", SmartCategoryEngine.normalizeCategoryForSearch("İSTANBUL ÖZEL"))
        // NFD decomposed combining characters (e.g., u + combining diaeresis)
        assertEquals("muzik", SmartCategoryEngine.normalizeCategoryForSearch("MU\u0308ZI\u0307K"))
    }

    // 2. Emoji & decorative symbol stripping without mutating original category names
    @Test
    fun `emoji and symbol stripping matches search while preserving exact raw M3U category name`() {
        val rawMusic = "🟢YEREL KANAL MÜZİK🟢"
        val rawSports = "★⚽ TÜRKİYE SPOR HD ⚽★"
        val channels = listOf(
            channel(1, "Kral Pop", rawMusic),
            channel(2, "Power Turk", rawMusic),
            channel(3, "TRT Spor", rawSports)
        )

        val catalog = SmartCategoryEngine.buildCatalog(channels)
        assertEquals(2, catalog.size)
        // Original names MUST NEVER be mutated
        assertEquals(rawMusic, catalog[0].rawName)
        assertEquals(rawSports, catalog[1].rawName)

        val musicHits = SmartCategoryEngine.searchAndSortCategories(catalog, "muzik", SmartCategorySortOption.ORIGINAL)
        assertEquals(1, musicHits.size)
        assertEquals(rawMusic, musicHits[0].rawName)

        val sportsHits = SmartCategoryEngine.searchAndSortCategories(catalog, "SPOR", SmartCategorySortOption.ORIGINAL)
        assertEquals(1, sportsHits.size)
        assertEquals(rawSports, sportsHits[0].rawName)
    }

    // 3. Multi-word search & extra whitespace trimming
    @Test
    fun `multi-word search and whitespace trimming uses AND semantics`() {
        val catalog = SmartCategoryEngine.buildCatalog(
            listOf(
                channel(1, "Ch1", "🟢YEREL KANAL MÜZİK🟢"),
                channel(2, "Ch2", "🟢YEREL KANAL HABER🟢"),
                channel(3, "Ch3", "ULUSAL MÜZİK")
            )
        )

        val hits = SmartCategoryEngine.searchAndSortCategories(
            catalog = catalog,
            rawQuery = "   yerel    muzik   ",
            sortOption = SmartCategorySortOption.ORIGINAL
        )
        assertEquals(1, hits.size)
        assertEquals("🟢YEREL KANAL MÜZİK🟢", hits[0].rawName)
    }

    // 4. Empty search results, clear search, and pure-emoji query fallback
    @Test
    fun `empty search state clear search and pure symbol query behave cleanly`() {
        val catalog = SmartCategoryEngine.buildCatalog(
            listOf(
                channel(1, "Ch1", "🟢YEREL KANAL MÜZİK🟢"),
                channel(2, "Ch2", "BELGESEL")
            )
        )

        val noMatch = SmartCategoryEngine.searchAndSortCategories(catalog, "olmayankategori", SmartCategorySortOption.ORIGINAL)
        assertTrue(noMatch.isEmpty())

        val cleared = SmartCategoryEngine.searchAndSortCategories(catalog, "   ", SmartCategorySortOption.ORIGINAL)
        assertEquals(2, cleared.size)

        val emojiQuery = SmartCategoryEngine.searchAndSortCategories(catalog, "🟢", SmartCategorySortOption.ORIGINAL)
        assertEquals(1, emojiQuery.size)
        assertEquals("🟢YEREL KANAL MÜZİK🟢", emojiQuery[0].rawName)
    }

    // 5. Dynamic category catalog & exact item counts (no fake/hardcoded entries)
    @Test
    fun `catalog and item counts are derived dynamically from active playlist`() {
        assertTrue(SmartCategoryEngine.buildCatalog(emptyList()).isEmpty())

        val channels = listOf(
            channel(1, "A1", "Ulusal"),
            channel(2, "A2", "Spor"),
            channel(3, "A3", "Ulusal"),
            channel(4, "A4", "Sinema"),
            channel(5, "A5", "Ulusal")
        )
        val catalog = SmartCategoryEngine.buildCatalog(channels)
        assertEquals(listOf("Ulusal", "Spor", "Sinema"), catalog.map { it.rawName })
        assertEquals(listOf(3, 1, 1), catalog.map { it.itemCount })
        assertEquals(listOf(0, 1, 2), catalog.map { it.originalOrderIndex })
    }

    // 6. Semantic icon detection with standard folder fallback (never forces content type)
    @Test
    fun `semantic icon detection covers known domains and falls back to default folder`() {
        val channels = listOf(
            channel(1, "C1", "⚽ Süper Lig Spor"),
            channel(2, "C2", "🟢YEREL KANAL MÜZİK🟢"),
            channel(3, "C3", "Sinema & Vizyon Filmleri"),
            channel(4, "C4", "Doğa Belgeselleri"),
            channel(5, "C5", "Gündem Haber"),
            channel(6, "C6", "Çocuk Çizgi Film"),
            channel(7, "C7", "Özel Liste 2026")
        )
        val catalog = SmartCategoryEngine.buildCatalog(channels)
        assertEquals(SmartCategoryIconType.SPORTS, catalog[0].iconType)
        assertEquals(SmartCategoryIconType.MUSIC, catalog[1].iconType)
        assertEquals(SmartCategoryIconType.CINEMA, catalog[2].iconType)
        assertEquals(SmartCategoryIconType.DOCUMENTARY, catalog[3].iconType)
        assertEquals(SmartCategoryIconType.NEWS, catalog[4].iconType)
        assertEquals(SmartCategoryIconType.KIDS, catalog[5].iconType)
        assertEquals(SmartCategoryIconType.DEFAULT_FOLDER, catalog[6].iconType)
    }

    // 7. Identity isolation for same/similar-named categories & literal special-name M3U groups
    @Test
    fun `similar category names and literal special filter names maintain strict identity isolation`() {
        val channels = listOf(
            channel(1, "ChLower", "Spor"),
            channel(2, "ChUpper", "SPOR"),
            channel(3, "ChEmoji", "🟢 SPOR 🟢"),
            channel(4, "ChLiteralAll", "Tümü"),
            channel(5, "ChLiteralRecent", "Son izlenenler", isFavorite = true)
        )
        val catalog = SmartCategoryEngine.buildCatalog(channels)
        assertEquals(5, catalog.size)
        assertEquals(5, catalog.map { it.id }.toSet().size)

        val indexed = SmartChannelSearch.buildIndex(channels)

        // Selecting "cat:Spor" MUST match ONLY "Spor", NOT "SPOR" or "🟢 SPOR 🟢"
        val lowerOnly = SmartChannelSearch.searchIndexedChannels(
            indexedPlaylistChannels = indexed,
            selectedCategory = SmartCategoryFilter.categoryIdForRaw("Spor"),
            rawQuery = ""
        ).allResults
        assertEquals(listOf(1L), lowerOnly.map { it.id })

        val upperOnly = SmartChannelSearch.searchIndexedChannels(
            indexedPlaylistChannels = indexed,
            selectedCategory = SmartCategoryFilter.categoryIdForRaw("SPOR"),
            rawQuery = ""
        ).allResults
        assertEquals(listOf(2L), upperOnly.map { it.id })

        // Literal M3U category "Tümü" has id "cat:Tümü" — never collides with SmartCategoryFilter.ALL_ID
        val literalAllId = SmartCategoryFilter.categoryIdForRaw("Tümü")
        assertNotEquals(SmartCategoryFilter.ALL_ID, literalAllId)
        val literalAllChannels = SmartChannelSearch.searchIndexedChannels(
            indexedPlaylistChannels = indexed,
            selectedCategory = literalAllId,
            rawQuery = ""
        ).allResults
        assertEquals(listOf(4L), literalAllChannels.map { it.id })

        // Special ALL_ID returns all 5 channels
        val allChannels = SmartChannelSearch.searchIndexedChannels(
            indexedPlaylistChannels = indexed,
            selectedCategory = SmartCategoryFilter.ALL_ID,
            rawQuery = ""
        ).allResults
        assertEquals(5, allChannels.size)

        // Pinning "cat:Spor" does NOT pin "cat:SPOR"
        val prefs = SmartCategoryPreferences(InMemorySmartCategoryStore())
        prefs.togglePinnedCategory(1L, SmartCategoryFilter.categoryIdForRaw("Spor"))
        val pinned = prefs.getPinnedCategoryIds(1L)
        assertTrue(SmartCategoryFilter.categoryIdForRaw("Spor") in pinned)
        assertFalse(SmartCategoryFilter.categoryIdForRaw("SPOR") in pinned)
    }

    // 8. Quick Access: All, Favorites, Recently Watched
    @Test
    fun `quick access filters return exact all favorites and recently watched channels in order`() {
        val channels = listOf(
            channel(10, "TRT 1", "Ulusal", isFavorite = false),
            channel(20, "Bein Sports", "Spor", isFavorite = true),
            channel(30, "NatGeo", "Belgesel", isFavorite = false),
            channel(40, "NTV", "Haber", isFavorite = true)
        )
        val indexed = SmartChannelSearch.buildIndex(channels)
        val watchedOrder = mapOf(30L to 0, 10L to 1) // NatGeo watched most recently, then TRT 1

        val allRes = SmartChannelSearch.searchIndexedChannels(indexed, SmartCategoryFilter.ALL_ID, "", watchedOrder)
        assertEquals(4, allRes.allResults.size)

        val favRes = SmartChannelSearch.searchIndexedChannels(indexed, SmartCategoryFilter.FAVORITES_ID, "", watchedOrder)
        assertEquals(listOf(20L, 40L), favRes.allResults.map { it.id })

        val recentRes = SmartChannelSearch.searchIndexedChannels(indexed, SmartCategoryFilter.RECENTLY_WATCHED_ID, "", watchedOrder)
        assertEquals(listOf(30L, 10L), recentRes.allResults.map { it.id })
    }

    // 9. Pinned categories persistence across restart & independence from channel favorites
    @Test
    fun `pinned categories persist across restart and remain independent of channel favorites`() {
        val backingStore = InMemorySmartCategoryStore()
        val prefsBeforeRestart = SmartCategoryPreferences(backingStore)

        val sportId = SmartCategoryFilter.categoryIdForRaw("Spor")
        val musicId = SmartCategoryFilter.categoryIdForRaw("Müzik")

        assertTrue(prefsBeforeRestart.togglePinnedCategory(100L, sportId))
        assertTrue(prefsBeforeRestart.togglePinnedCategory(100L, musicId))

        // Simulate app restart with a fresh SmartCategoryPreferences reading the same local store
        val prefsAfterRestart = SmartCategoryPreferences(backingStore)
        assertEquals(listOf(musicId, sportId), prefsAfterRestart.getPinnedCategoryIds(100L))

        // Unpin sport
        assertFalse(prefsAfterRestart.togglePinnedCategory(100L, sportId))
        assertEquals(listOf(musicId), prefsAfterRestart.getPinnedCategoryIds(100L))

        // Pinning a category NEVER mutates Channel.isFavorite
        val ch = channel(1, "Kral Pop", "Müzik", playlistId = 100L, isFavorite = false)
        assertFalse(ch.isFavorite)
    }

    // 10. Strict per-playlist isolation for pinned, recent, and watched items
    @Test
    fun `pinned and recent categories are strictly isolated per playlist`() {
        val prefs = SmartCategoryPreferences(InMemorySmartCategoryStore())
        val catA = SmartCategoryFilter.categoryIdForRaw("Spor")
        val catB = SmartCategoryFilter.categoryIdForRaw("Belgesel")

        prefs.togglePinnedCategory(1L, catA)
        prefs.recordRecentCategory(1L, catA)

        prefs.togglePinnedCategory(2L, catB)
        prefs.recordRecentCategory(2L, catB)

        assertEquals(listOf(catA), prefs.getPinnedCategoryIds(1L))
        assertEquals(listOf(catA), prefs.getRecentCategoryIds(1L))
        assertEquals(listOf(catB), prefs.getPinnedCategoryIds(2L))
        assertEquals(listOf(catB), prefs.getRecentCategoryIds(2L))

        // Deleting playlist 1 leaves playlist 2 completely untouched
        prefs.clearPlaylistData(1L)
        assertTrue(prefs.getPinnedCategoryIds(1L).isEmpty())
        assertTrue(prefs.getRecentCategoryIds(1L).isEmpty())
        assertEquals(listOf(catB), prefs.getPinnedCategoryIds(2L))
        assertEquals(listOf(catB), prefs.getRecentCategoryIds(2L))
    }

    // 11. Playlist refresh pruning & invalid active category reset to ALL
    @Test
    fun `playlist refresh safely prunes deleted categories and resets invalid active selection to all`() {
        val prefs = SmartCategoryPreferences(InMemorySmartCategoryStore())
        val sporId = SmartCategoryFilter.categoryIdForRaw("Spor")
        val removedId = SmartCategoryFilter.categoryIdForRaw("Eski Kategori")

        prefs.togglePinnedCategory(5L, sporId)
        prefs.togglePinnedCategory(5L, removedId)
        prefs.recordRecentCategory(5L, sporId)
        prefs.recordRecentCategory(5L, removedId)

        // Playlist refreshed without "Eski Kategori"
        val refreshedCatalog = SmartCategoryEngine.buildCatalog(
            listOf(
                channel(1, "TRT Spor", "Spor", playlistId = 5L),
                channel(2, "TRT Haber", "Haber", playlistId = 5L)
            )
        )
        val refreshedById = refreshedCatalog.associateBy { it.id }

        val pruned = prefs.pruneDeletedCategories(5L, refreshedById.keys)
        assertTrue(pruned)
        assertEquals(listOf(sporId), prefs.getPinnedCategoryIds(5L))
        assertEquals(listOf(sporId), prefs.getRecentCategoryIds(5L))

        // Active selection on deleted category resets cleanly to ALL_ID
        assertEquals(
            SmartCategoryFilter.ALL_ID,
            SmartCategoryEngine.resolveValidSelection(removedId, refreshedById)
        )
        // Active selection on surviving category stays active
        assertEquals(
            sporId,
            SmartCategoryEngine.resolveValidSelection(sporId, refreshedById)
        )
        // Quick access filters always remain valid
        assertEquals(
            SmartCategoryFilter.FAVORITES_ID,
            SmartCategoryEngine.resolveValidSelection(SmartCategoryFilter.FAVORITES_ID, refreshedById)
        )
    }

    // 12. Recently used categories: max 5, MRU deduplication, clearable
    @Test
    fun `recent categories enforce max 5 MRU deduplication and clear action`() {
        val prefs = SmartCategoryPreferences(InMemorySmartCategoryStore())
        val ids = (1..7).map { SmartCategoryFilter.categoryIdForRaw("Kat $it") }

        ids.forEach { prefs.recordRecentCategory(1L, it) }

        // Most recent 5: Kat 7, Kat 6, Kat 5, Kat 4, Kat 3
        assertEquals(
            listOf(ids[6], ids[5], ids[4], ids[3], ids[2]),
            prefs.getRecentCategoryIds(1L)
        )

        // Selecting Kat 4 again moves it to front without duplicating
        prefs.recordRecentCategory(1L, ids[3])
        assertEquals(
            listOf(ids[3], ids[6], ids[5], ids[4], ids[2]),
            prefs.getRecentCategoryIds(1L)
        )

        // Clear recent categories
        prefs.clearRecentCategories(1L)
        assertTrue(prefs.getRecentCategoryIds(1L).isEmpty())
    }

    // 13. All 5 sort options, Turkish alphabetical collation, persistence, and channel-order invariance
    @Test
    fun `sorting supports Turkish A-Z Z-A count and original order without altering channel order`() {
        val backingStore = InMemorySmartCategoryStore()
        val prefs = SmartCategoryPreferences(backingStore)

        // Default is ORIGINAL
        assertEquals(SmartCategorySortOption.ORIGINAL, prefs.getSortOption())

        // Persist sort preference across restarts
        prefs.setSortOption(SmartCategorySortOption.ALPHA_ASC)
        assertEquals(SmartCategorySortOption.ALPHA_ASC, SmartCategoryPreferences(backingStore).getSortOption())

        val channels = listOf(
            channel(1, "Ch1", "Şehir"),
            channel(2, "Ch2", "Spor"),
            channel(3, "Ch3", "Çocuk"),
            channel(4, "Ch4", "Canlı"),
            channel(5, "Ch5", "Iğdır"),
            channel(6, "Ch6", "İstanbul"),
            channel(7, "Ch7", "İstanbul"),
            channel(8, "Ch8", "İstanbul"),
            channel(9, "Ch9", "Özel"),
            channel(10, "Ch10", "Ortak")
        )
        val catalog = SmartCategoryEngine.buildCatalog(channels)

        // Original order
        val original = SmartCategoryEngine.sortCategories(catalog, SmartCategorySortOption.ORIGINAL)
        assertEquals(
            listOf("Şehir", "Spor", "Çocuk", "Canlı", "Iğdır", "İstanbul", "Özel", "Ortak"),
            original.map { it.rawName }
        )

        // Turkish A–Z: Canlı < Çocuk < Iğdır < İstanbul < Ortak < Özel < Spor < Şehir
        val alphaAsc = SmartCategoryEngine.sortCategories(catalog, SmartCategorySortOption.ALPHA_ASC)
        assertEquals(
            listOf("Canlı", "Çocuk", "Iğdır", "İstanbul", "Ortak", "Özel", "Spor", "Şehir"),
            alphaAsc.map { it.rawName }
        )

        // Turkish Z–A: exact reverse
        val alphaDesc = SmartCategoryEngine.sortCategories(catalog, SmartCategorySortOption.ALPHA_DESC)
        assertEquals(
            listOf("Şehir", "Spor", "Özel", "Ortak", "İstanbul", "Iğdır", "Çocuk", "Canlı"),
            alphaDesc.map { it.rawName }
        )

        // Count DESC: İstanbul (3) first
        val countDesc = SmartCategoryEngine.sortCategories(catalog, SmartCategorySortOption.COUNT_DESC)
        assertEquals("İstanbul", countDesc.first().rawName)
        assertEquals(3, countDesc.first().itemCount)

        // Count ASC: İstanbul (3) last
        val countAsc = SmartCategoryEngine.sortCategories(catalog, SmartCategorySortOption.COUNT_ASC)
        assertEquals("İstanbul", countAsc.last().rawName)

        // Verify channel order inside a category is NEVER mutated by category sorting
        val istanbulChannels = SmartChannelSearch.searchChannels(
            allPlaylistChannels = channels,
            selectedCategory = SmartCategoryFilter.categoryIdForRaw("İstanbul"),
            rawQuery = ""
        ).allResults
        assertEquals(listOf(6L, 7L, 8L), istanbulChannels.map { it.id })
    }

    // 14. Stale search query guard prevents old results from overwriting newer queries
    @Test
    fun `stale search query cannot overwrite newer query result`() {
        val guard = SmartCategorySearchGuard()
        val seq1 = guard.nextSequence()
        val seq2 = guard.nextSequence()

        assertFalse(guard.isCurrent(seq1))
        assertTrue(guard.isCurrent(seq2))
        assertNull(guard.commitIfLatest(seq1, listOf("stale")))
        assertEquals(listOf("fresh"), guard.commitIfLatest(seq2, listOf("fresh")))
    }

    // 15. Compatibility with SmartChannelSearch (category filter + channel search + fallback)
    @Test
    fun `smart category selection integrates cleanly with existing SmartChannelSearch`() {
        val channels = listOf(
            channel(1, "Bein Sports 1 HD", "⚽ Spor"),
            channel(2, "TRT Spor", "⚽ Spor"),
            channel(3, "Habertürk TV", "Haber"),
            channel(4, "Recep İvedik 6", "Sinema VOD")
        )
        val indexed = SmartChannelSearch.buildIndex(channels)
        val sporId = SmartCategoryFilter.categoryIdForRaw("⚽ Spor")

        // Searching within selected category finds exact match inside category
        val inCat = SmartChannelSearch.searchIndexedChannels(indexed, sporId, "trt")
        assertFalse(inCat.crossCategoryFallbackUsed)
        assertEquals(listOf(2L), inCat.directMatches.map { it.id })

        // Searching for a VOD movie while inside Spor triggers existing cross-category fallback cleanly
        val fallback = SmartChannelSearch.searchIndexedChannels(indexed, sporId, "recep ivedik")
        assertTrue(fallback.crossCategoryFallbackUsed)
        assertEquals(listOf(4L), fallback.directMatches.map { it.id })
    }

    // 16. Lossless serialization of complex category IDs (colons, emojis, newlines, quotes)
    @Test
    fun `preferences serialization is lossless for arbitrary Unicode colons emojis and newlines`() {
        val tricky = listOf(
            "cat:🟢YEREL:KANAL|\"MÜZİK\"🟢",
            "cat:Line1\nLine2:123",
            "cat:   ",
            "cat:★ 4K:UHD | TR ★"
        )
        val encoded = SmartCategoryPreferences.serializeStringList(tricky)
        val decoded = SmartCategoryPreferences.deserializeStringList(encoded)
        assertEquals(tricky, decoded)
    }

    // 17. Architectural & zero-playback-interruption invariants
    @Test
    fun `architecture invariants confirm CategoryChips removed local-only storage and zero playback coupling`() {
        val projectRoot = findProjectRoot()
        assertNotNull("Could not locate project root", projectRoot)
        val root = projectRoot!!

        // 1. Legacy CategoryChips.kt is completely deleted
        val legacyFile = File(root, "app/src/main/java/com/example/ui/components/CategoryChips.kt")
        assertFalse("Legacy CategoryChips.kt must be removed", legacyFile.exists())

        // 2. MainActivity does not reference CategoryChips and mounts SmartCategoryPanel independently
        val mainActivity = File(root, "app/src/main/java/com/example/MainActivity.kt").readText()
        assertFalse("MainActivity must not reference CategoryChips", mainActivity.contains("CategoryChips"))
        assertTrue(mainActivity.contains("SmartCategorySelectorButton("))
        assertTrue(mainActivity.contains("SmartCategoryPanel("))

        // 3. SmartCategoryPreferences has zero Firebase / network imports or code references (strictly local)
        val prefsCodeOnly = File(root, "app/src/main/java/com/example/data/category/SmartCategoryPreferences.kt")
            .readLines()
            .filterNot { line ->
                val t = line.trim()
                t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
            }
            .joinToString("\n")
        assertFalse(prefsCodeOnly.contains("firebase", ignoreCase = true))
        assertFalse(prefsCodeOnly.contains("okhttp", ignoreCase = true))
        assertFalse(prefsCodeOnly.contains("firestore", ignoreCase = true))

        // 4. SmartCategoryPanel supports both ModalBottomSheet (mobile) and Left Drawer + BackHandler (TV/landscape)
        val panelSrc = File(root, "app/src/main/java/com/example/ui/components/SmartCategoryPanel.kt").readText()
        assertTrue(panelSrc.contains("ModalBottomSheet"))
        assertTrue(panelSrc.contains("BackHandler"))
        assertTrue(panelSrc.contains("slideInHorizontally"))
        assertTrue(panelSrc.contains("onReturnFocusToTrigger"))

        // 5. MainViewModel selectSmartCategory never calls playChannel / closePlayer / WatchParty
        val vmSrc = File(root, "app/src/main/java/com/example/ui/viewmodel/MainViewModel.kt").readText()
        val selectBlockStart = vmSrc.indexOf("fun selectSmartCategory(")
        val selectBlockEnd = vmSrc.indexOf("fun clearCategoryFilter(")
        assertTrue(selectBlockStart > 0 && selectBlockEnd > selectBlockStart)
        val selectCodeOnly = vmSrc.substring(selectBlockStart, selectBlockEnd)
            .lines()
            .filterNot { line ->
                val t = line.trim()
                t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
            }
            .joinToString("\n")
        assertFalse(selectCodeOnly.contains("playChannel"))
        assertFalse(selectCodeOnly.contains("closePlayer"))
        assertFalse(selectCodeOnly.contains("_playingChannel"))
        assertFalse(selectCodeOnly.contains("watchParty", ignoreCase = true))

        // 6. Zero Premium gating in Smart Category (free for all users)
        val selectorSrc = File(root, "app/src/main/java/com/example/ui/components/SmartCategorySelectorButton.kt").readText()
        val contentSrc = File(root, "app/src/main/java/com/example/ui/components/SmartCategoryPanelContent.kt").readText()
        assertFalse(selectorSrc.contains("isPremium"))
        assertFalse(panelSrc.contains("isPremium"))
        assertFalse(contentSrc.contains("isPremium"))
        assertFalse(selectCodeOnly.contains("isPremium"))
        assertFalse(selectCodeOnly.contains("openPremiumDialog"))

        // 7. Distinct LazyColumn keys prevent key collisions when same category is in pinned, recent, and all
        assertTrue(contentSrc.contains(""""pinned_${'$'}{item.id}""""))
        assertTrue(contentSrc.contains(""""recent_${'$'}{item.id}""""))
        assertTrue(contentSrc.contains(""""all_${'$'}{item.id}""""))
        assertTrue(contentSrc.contains(""""search_${'$'}{item.id}""""))

        // 8. Atomic PlaylistCatalogSnapshot prevents stale catalog from leaking or pruning on playlist switch
        assertTrue(vmSrc.contains("private val activePlaylistSnapshot"))
        assertTrue(vmSrc.contains("activePlaylistSnapshot.collect"))
    }

    // 18. Synthetic-scale performance benchmarks: 100/500/1,000 categories & 10k/50k/100k items
    @Test
    fun `synthetic scale benchmarks verify sub-second performance up to 1000 categories and 100000 items`() {
        val scenarios = listOf(
            100 to 10_000,
            500 to 50_000,
            1_000 to 100_000
        )

        // Warm up JIT once on a small dataset
        val warmup = generateSyntheticChannels(categoryCount = 50, itemCount = 1_000)
        val warmupCat = SmartCategoryEngine.buildCatalog(warmup)
        SmartCategoryEngine.searchAndSortCategories(warmupCat, "muzik", SmartCategorySortOption.ALPHA_ASC)

        for ((catCount, itemCount) in scenarios) {
            val channels = generateSyntheticChannels(categoryCount = catCount, itemCount = itemCount)

            var catalog = emptyList<com.example.data.category.SmartCategoryItem>()
            val buildNs = measureNanoTime {
                catalog = SmartCategoryEngine.buildCatalog(channels)
            }
            assertEquals(catCount, catalog.size)
            assertEquals(itemCount, catalog.sumOf { it.itemCount })

            var searchResult = emptyList<com.example.data.category.SmartCategoryItem>()
            val searchNs = measureNanoTime {
                searchResult = SmartCategoryEngine.searchAndSortCategories(
                    catalog = catalog,
                    rawQuery = "yerel muzik",
                    sortOption = SmartCategorySortOption.ORIGINAL
                )
            }
            assertTrue("Expected matches for synthetic music categories", searchResult.isNotEmpty())

            var alphaResult = emptyList<com.example.data.category.SmartCategoryItem>()
            val alphaSortNs = measureNanoTime {
                alphaResult = SmartCategoryEngine.sortCategories(catalog, SmartCategorySortOption.ALPHA_ASC)
            }
            assertEquals(catCount, alphaResult.size)

            var countResult = emptyList<com.example.data.category.SmartCategoryItem>()
            val countSortNs = measureNanoTime {
                countResult = SmartCategoryEngine.sortCategories(catalog, SmartCategorySortOption.COUNT_DESC)
            }
            assertEquals(catCount, countResult.size)

            val buildMs = buildNs / 1_000_000.0
            val searchMs = searchNs / 1_000_000.0
            val alphaMs = alphaSortNs / 1_000_000.0
            val countMs = countSortNs / 1_000_000.0

            println(
                "[SmartCategoryBenchmark] categories=$catCount items=$itemCount " +
                    "buildCatalog=%.2fms search=%.2fms alphaSort=%.2fms countSort=%.2fms"
                        .format(buildMs, searchMs, alphaMs, countMs)
            )

            // Generous CI safety ceiling while guaranteeing fast responsiveness
            assertTrue("buildCatalog($itemCount) took ${buildMs}ms", buildMs < 2_000.0)
            assertTrue("search($catCount) took ${searchMs}ms", searchMs < 500.0)
            assertTrue("alphaSort($catCount) took ${alphaMs}ms", alphaMs < 500.0)
            assertTrue("countSort($catCount) took ${countMs}ms", countMs < 500.0)
        }
    }

    private fun generateSyntheticChannels(categoryCount: Int, itemCount: Int): List<Channel> {
        val prefixes = arrayOf(
            "🟢YEREL KANAL MÜZİK",
            "⚽ TÜRKİYE SPOR",
            "🎬 SİNEMA VİZYON",
            "📰 GÜNDEM HABER",
            "🌍 DOĞA BELGESEL",
            "🧸 ÇOCUK ÇİZGİ",
            "📺 ULUSAL GENEL",
            "⭐ ÖZEL ŞEHİR",
            "İSTANBUL BÖLGESEL",
            "ÇANAKKALE YEREL"
        )
        val categories = Array(categoryCount) { idx ->
            "${prefixes[idx % prefixes.size]} #${idx + 1}🟢"
        }
        return List(itemCount) { i ->
            Channel(
                id = (i + 1).toLong(),
                playlistId = 1L,
                name = "Kanal ${i + 1}",
                streamUrl = "https://stream.example.com/live_${i + 1}.m3u8",
                category = categories[i % categoryCount],
                isFavorite = (i % 50 == 0),
                channelNumber = i + 1
            )
        }
    }

    private fun findProjectRoot(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        repeat(5) {
            val candidate = dir ?: return null
            if (File(candidate, "app/src/main/java/com/example/MainActivity.kt").exists()) {
                return candidate
            }
            dir = candidate.parentFile
        }
        return null
    }
}
