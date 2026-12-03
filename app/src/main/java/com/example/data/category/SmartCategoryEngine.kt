package com.example.data.category

import com.example.data.model.Channel
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * High-performance, pure-Kotlin engine for Soyken Smart Category.
 *
 * Design guarantees:
 * - Zero mutation of original M3U `group-title` category names.
 * - Single-pass O(N) catalog & item-count precomputation (designed for Dispatchers.Default).
 * - Turkish character normalization + Unicode NFD + emoji/symbol stripping for search ONLY.
 * - Deterministic Turkish alphabet collation (A–Z / Z–A) unaffected by device ICU differences.
 * - Strict identity isolation for same/similar-named categories.
 * - Monotonic sequence guard so stale search computations never overwrite newer results.
 */
object SmartCategoryEngine {

    private val COMBINING_MARKS_REGEX = Regex("\\p{Mn}+")
    private val NON_ALNUM_REGEX = Regex("[^a-z0-9]+")

    private val SPORTS_TOKENS = setOf(
        "spor", "sport", "sports", "futbol", "football", "soccer",
        "basketbol", "basketball", "nba", "bein", "beinsports", "ssport",
        "tivibuspor", "trtspor", "aspor", "ufc", "f1", "formula",
        "tenis", "tennis", "voleybol", "volleyball", "mac", "match", "euroleague"
    )

    private val MUSIC_TOKENS = setOf(
        "muzik", "music", "radyo", "radio", "klip", "clip",
        "konser", "concert", "mtv", "kral", "power", "powerturk",
        "dream", "nr1", "hit", "hits", "pop", "rock", "arabesk", "turku"
    )

    private val CINEMA_TOKENS = setOf(
        "sinema", "cinema", "film", "filmler", "movie", "movies",
        "vod", "boxoffice", "vizyon", "hollywood", "yesilcam",
        "aksiyon", "action", "komedi", "comedy", "dram", "drama",
        "korku", "horror", "gerilim", "thriller", "dizi", "diziler", "series"
    )

    private val DOCUMENTARY_TOKENS = setOf(
        "belgesel", "belgeseller", "documentary", "docu", "natgeo",
        "discovery", "history", "tarih", "doga", "nature",
        "bilim", "science", "animal", "wildlife", "iztv", "yaban"
    )

    private val NEWS_TOKENS = setOf(
        "haber", "haberler", "news", "gundem", "ekonomi", "economy",
        "cnn", "cnnturk", "ntv", "haberturk", "ahaber", "trthaber",
        "bbc", "bloomberg", "aljazeera", "euronews", "halktv", "sozcu", "tele1"
    )

    private val KIDS_TOKENS = setOf(
        "cocuk", "kids", "kid", "cizgi", "cartoon", "cartoons",
        "animasyon", "animation", "anime", "disney", "nickelodeon",
        "minika", "minikago", "minikacocuk", "trtcocuk", "bebek", "baby"
    )

    /**
     * Exact Turkish alphabetical rank table for deterministic A–Z / Z–A sorting.
     * Order: A B C Ç D E F G Ğ H I(ı) İ(i) J K L M N O Ö P Q R S Ş T U Ü V W X Y Z.
     */
    private val TURKISH_CHAR_ORDER: Map<Char, Int> = buildMap {
        val alphabet = "abcçdefgğhıijklmnoöpqrsştuüvwxyz"
        alphabet.forEachIndexed { idx, ch -> put(ch, 100 + idx) }
        for (d in '0'..'9') put(d, 50 + (d - '0'))
    }

    /**
     * Normalizes category text strictly for search indexing/querying.
     * Handles Turkish dotted/dotless I, Turkish diacritics, Unicode NFD,
     * emoji/symbol stripping, and whitespace collapsing.
     *
     * NEVER use this output to overwrite [SmartCategoryItem.rawName].
     */
    fun normalizeCategoryForSearch(input: String): String {
        if (input.isBlank()) return ""

        val folded = buildString(input.length) {
            for (ch in input) {
                when (ch) {
                    'İ', 'I', 'ı', 'i', 'î', 'Î', 'ï', 'Ï', 'í', 'Í', 'ì', 'Ì' -> append('i')
                    'Ş', 'ş' -> append('s')
                    'Ğ', 'ğ' -> append('g')
                    'Ü', 'ü', 'û', 'Û', 'ú', 'Ú', 'ù', 'Ù' -> append('u')
                    'Ö', 'ö', 'ô', 'Ô', 'ó', 'Ó', 'ò', 'Ò' -> append('o')
                    'Ç', 'ç' -> append('c')
                    'Â', 'â', 'ä', 'Ä', 'á', 'Á', 'à', 'À' -> append('a')
                    'Ê', 'ê', 'é', 'É', 'è', 'È', 'ë', 'Ë' -> append('e')
                    else -> append(ch.lowercaseChar())
                }
            }
        }

        val deaccented = Normalizer.normalize(folded, Normalizer.Form.NFD)
            .replace(COMBINING_MARKS_REGEX, "")
            .lowercase(Locale.ROOT)

        return deaccented
            .replace(NON_ALNUM_REGEX, " ")
            .trim()
    }

    /**
     * Builds a precomputed category catalog in a single O(N) pass over [channels].
     * Preserves original playlist order of first appearance and exact raw category names.
     */
    fun buildCatalog(channels: List<Channel>): List<SmartCategoryItem> {
        if (channels.isEmpty()) return emptyList()

        val counts = LinkedHashMap<String, Int>(64)
        for (i in channels.indices) {
            val rawCat = channels[i].category
            counts[rawCat] = (counts[rawCat] ?: 0) + 1
        }

        val result = ArrayList<SmartCategoryItem>(counts.size)
        var orderIndex = 0
        for ((rawName, count) in counts) {
            val normalized = normalizeCategoryForSearch(rawName)
            val tokens = if (normalized.isEmpty()) emptyList() else normalized.split(' ')
            result.add(
                SmartCategoryItem(
                    id = SmartCategoryFilter.categoryIdForRaw(rawName),
                    rawName = rawName,
                    normalizedSearchKey = normalized,
                    searchTokens = tokens,
                    itemCount = count,
                    originalOrderIndex = orderIndex++,
                    iconType = detectSemanticIcon(normalized, tokens)
                )
            )
        }
        return result
    }

    /**
     * Detects a visual icon hint when category wording reliably matches a known domain.
     * Falls back to [SmartCategoryIconType.DEFAULT_FOLDER] whenever ambiguous.
     */
    fun detectSemanticIcon(
        normalizedSearchKey: String,
        searchTokens: List<String> = if (normalizedSearchKey.isEmpty()) emptyList() else normalizedSearchKey.split(' ')
    ): SmartCategoryIconType {
        if (searchTokens.isEmpty()) return SmartCategoryIconType.DEFAULT_FOLDER

        for (token in searchTokens) {
            if (token in SPORTS_TOKENS) return SmartCategoryIconType.SPORTS
        }
        for (token in searchTokens) {
            if (token in MUSIC_TOKENS) return SmartCategoryIconType.MUSIC
        }
        for (token in searchTokens) {
            if (token in KIDS_TOKENS) return SmartCategoryIconType.KIDS
        }
        for (token in searchTokens) {
            if (token in NEWS_TOKENS) return SmartCategoryIconType.NEWS
        }
        for (token in searchTokens) {
            if (token in DOCUMENTARY_TOKENS) return SmartCategoryIconType.DOCUMENTARY
        }
        for (token in searchTokens) {
            if (token in CINEMA_TOKENS) return SmartCategoryIconType.CINEMA
        }

        // Compound phrase checks (e.g., "national geographic", "cizgi film")
        if (normalizedSearchKey.contains("national geographic")) return SmartCategoryIconType.DOCUMENTARY
        if (normalizedSearchKey.contains("cizgi film")) return SmartCategoryIconType.KIDS
        if (normalizedSearchKey.contains("bilim kurgu")) return SmartCategoryIconType.CINEMA

        return SmartCategoryIconType.DEFAULT_FOLDER
    }

    /**
     * Filters [catalog] by [rawQuery] (category names ONLY) and sorts by [sortOption].
     *
     * Supports:
     * - Case-insensitive matching
     * - Turkish character normalization
     * - Emoji & decorative symbol stripping
     * - Multi-word AND search
     * - Extra whitespace trimming
     * - Pure-symbol fallback (if user literally searches an emoji like "🟢")
     */
    fun searchAndSortCategories(
        catalog: List<SmartCategoryItem>,
        rawQuery: String,
        sortOption: SmartCategorySortOption
    ): List<SmartCategoryItem> {
        if (catalog.isEmpty()) return emptyList()

        val trimmedRaw = rawQuery.trim()
        if (trimmedRaw.isEmpty()) {
            return sortCategories(catalog, sortOption)
        }

        val normalizedQuery = normalizeCategoryForSearch(trimmedRaw)
        if (normalizedQuery.isEmpty()) {
            // User typed only emojis/symbols; match against raw category names directly
            val symbolMatches = catalog.filter { it.rawName.contains(trimmedRaw, ignoreCase = true) }
            return sortCategories(symbolMatches, sortOption)
        }

        val queryTokens = normalizedQuery.split(' ')
        val matched = ArrayList<SmartCategoryItem>()

        for (i in catalog.indices) {
            val item = catalog[i]
            if (matchesNormalizedQuery(item, normalizedQuery, queryTokens)) {
                matched.add(item)
            }
        }

        if (matched.isEmpty()) return emptyList()

        // Apply selected sort option when explicitly chosen, or rank by relevance within ORIGINAL order
        return if (sortOption == SmartCategorySortOption.ORIGINAL) {
            matched.sortedWith(
                compareByDescending<SmartCategoryItem> {
                    computeSearchRelevance(it, normalizedQuery, queryTokens)
                }.thenBy { it.originalOrderIndex }
            )
        } else {
            sortCategories(matched, sortOption)
        }
    }

    private fun matchesNormalizedQuery(
        item: SmartCategoryItem,
        normalizedQuery: String,
        queryTokens: List<String>
    ): Boolean {
        if (item.normalizedSearchKey.isEmpty()) return false
        if (queryTokens.size == 1) {
            return item.normalizedSearchKey.contains(queryTokens[0])
        }
        // Multi-word AND semantics: every word in the query must appear in the normalized category name
        for (i in queryTokens.indices) {
            if (!item.normalizedSearchKey.contains(queryTokens[i])) {
                return false
            }
        }
        return true
    }

    private fun computeSearchRelevance(
        item: SmartCategoryItem,
        normalizedQuery: String,
        queryTokens: List<String>
    ): Int {
        val key = item.normalizedSearchKey
        if (key == normalizedQuery) return 100
        if (key.startsWith(normalizedQuery)) return 85
        val allWordStarts = queryTokens.all { qt -> item.searchTokens.any { it.startsWith(qt) } }
        if (allWordStarts) return 70
        if (key.contains(normalizedQuery)) return 55
        return 40
    }

    /**
     * Sorts categories strictly for the category panel UI.
     * NEVER touches channel lists or playback order.
     */
    fun sortCategories(
        items: List<SmartCategoryItem>,
        sortOption: SmartCategorySortOption
    ): List<SmartCategoryItem> {
        if (items.size <= 1) return items
        return when (sortOption) {
            SmartCategorySortOption.ORIGINAL ->
                items.sortedBy { it.originalOrderIndex }
            SmartCategorySortOption.ALPHA_ASC ->
                items.sortedWith(TURKISH_ALPHA_ASC_COMPARATOR)
            SmartCategorySortOption.ALPHA_DESC ->
                items.sortedWith(TURKISH_ALPHA_DESC_COMPARATOR)
            SmartCategorySortOption.COUNT_DESC ->
                items.sortedWith(
                    compareByDescending<SmartCategoryItem> { it.itemCount }
                        .thenBy { it.originalOrderIndex }
                )
            SmartCategorySortOption.COUNT_ASC ->
                items.sortedWith(
                    compareBy<SmartCategoryItem> { it.itemCount }
                        .thenBy { it.originalOrderIndex }
                )
        }
    }

    /**
     * Safely resolves pinned or recent IDs against the active playlist catalog.
     * Preserves order, eliminates duplicates, and filters out deleted categories.
     */
    fun resolveValidCategoryItems(
        orderedIds: List<String>,
        catalogById: Map<String, SmartCategoryItem>
    ): List<SmartCategoryItem> {
        if (orderedIds.isEmpty() || catalogById.isEmpty()) return emptyList()
        val seen = HashSet<String>(orderedIds.size)
        val result = ArrayList<SmartCategoryItem>(orderedIds.size)
        for (id in orderedIds) {
            if (seen.add(id)) {
                catalogById[id]?.let { result.add(it) }
            }
        }
        return result
    }

    /**
     * Ensures the active category selection remains valid after playlist switch or refresh.
     * Resets deleted/missing playlist categories cleanly to [SmartCategoryFilter.ALL_ID].
     */
    fun resolveValidSelection(
        currentSelectionId: String,
        catalogById: Map<String, SmartCategoryItem>
    ): String {
        if (SmartCategoryFilter.isSpecialFilter(currentSelectionId)) {
            return currentSelectionId
        }
        if (currentSelectionId in catalogById) {
            return currentSelectionId
        }
        // Support legacy raw category names seamlessly
        val prefixed = SmartCategoryFilter.categoryIdForRaw(currentSelectionId)
        if (prefixed in catalogById) {
            return prefixed
        }
        return SmartCategoryFilter.ALL_ID
    }

    /**
     * Compares two strings using strict Turkish alphabetical ordering
     * (A, B, C, Ç, D, E, F, G, Ğ, H, I/ı, İ/i, J, K, L, M, N, O, Ö, P, Q, R, S, Ş, T, U, Ü, V, W, X, Y, Z).
     * Strips leading emojis/punctuation ONLY for sort key comparison so `"🟢 A Spor"` sorts naturally under A.
     */
    fun compareTurkishAlpha(a: String, b: String): Int {
        val keyA = turkishSortableKey(a)
        val keyB = turkishSortableKey(b)
        val primary = compareTurkishLowerKeys(keyA, keyB)
        if (primary != 0) return primary
        return compareTurkishLowerKeys(toTurkishLower(a), toTurkishLower(b))
    }

    private fun turkishSortableKey(raw: String): String {
        val lower = toTurkishLower(raw)
        val sb = StringBuilder(lower.length)
        var lastWasSpace = true
        for (ch in lower) {
            if (ch in TURKISH_CHAR_ORDER) {
                sb.append(ch)
                lastWasSpace = false
            } else if (ch.isWhitespace() && !lastWasSpace) {
                sb.append(' ')
                lastWasSpace = true
            }
        }
        val trimmed = sb.toString().trim()
        return trimmed.ifEmpty { lower }
    }

    private fun toTurkishLower(input: String): String = buildString(input.length) {
        for (ch in input) {
            when (ch) {
                'I' -> append('ı')
                'İ' -> append('i')
                'Ç' -> append('ç')
                'Ğ' -> append('ğ')
                'Ö' -> append('ö')
                'Ş' -> append('ş')
                'Ü' -> append('ü')
                else -> append(ch.lowercaseChar())
            }
        }
    }

    private fun compareTurkishLowerKeys(a: String, b: String): Int {
        val minLen = minOf(a.length, b.length)
        for (i in 0 until minLen) {
            val ca = a[i]
            val cb = b[i]
            if (ca != cb) {
                val ra = TURKISH_CHAR_ORDER[ca] ?: (1000 + ca.code)
                val rb = TURKISH_CHAR_ORDER[cb] ?: (1000 + cb.code)
                if (ra != rb) return ra.compareTo(rb)
            }
        }
        return a.length.compareTo(b.length)
    }

    private val TURKISH_ALPHA_ASC_COMPARATOR = Comparator<SmartCategoryItem> { a, b ->
        val cmp = compareTurkishAlpha(a.rawName, b.rawName)
        if (cmp != 0) cmp else a.originalOrderIndex.compareTo(b.originalOrderIndex)
    }

    private val TURKISH_ALPHA_DESC_COMPARATOR = Comparator<SmartCategoryItem> { a, b ->
        val cmp = compareTurkishAlpha(b.rawName, a.rawName)
        if (cmp != 0) cmp else a.originalOrderIndex.compareTo(b.originalOrderIndex)
    }
}

/**
 * Monotonic query guard preventing stale/out-of-order search results from overwriting newer queries.
 */
class SmartCategorySearchGuard {
    private val latestSequence = AtomicLong(0L)

    fun nextSequence(): Long = latestSequence.incrementAndGet()

    fun currentSequence(): Long = latestSequence.get()

    fun isCurrent(sequence: Long): Boolean = latestSequence.get() == sequence

    /**
     * Evaluates a search result for [sequence]. Returns null if a newer query has already started.
     */
    fun <T> commitIfLatest(sequence: Long, result: T): T? {
        return if (latestSequence.get() == sequence) result else null
    }
}
