package com.example.data.category

/**
 * Filter identifiers and helpers for Soyken Smart Category.
 *
 * Playlist categories are keyed by [CATEGORY_ID_PREFIX] + exact raw `group-title` so
 * special quick-access filters never collide with literal M3U category names, and
 * distinct casing/emoji variants (e.g., `"Spor"`, `"SPOR"`, `"🟢 SPOR 🟢"`) remain
 * strictly isolated by identity.
 */
object SmartCategoryFilter {
    /** Backward-compatible ID for showing all channels in the active playlist. */
    const val ALL_ID: String = "Tümü"

    /** Backward-compatible ID for showing favorite channels in the active playlist. */
    const val FAVORITES_ID: String = "⭐ Favoriler"

    /** Dedicated internal ID for recently watched channels (never collides with M3U names). */
    const val RECENTLY_WATCHED_ID: String = "__SOYKEN_SMART_CAT_RECENTLY_WATCHED__"

    /** Prefix for playlist-derived categories to isolate exact raw group-title identity. */
    const val CATEGORY_ID_PREFIX: String = "cat:"

    const val LABEL_ALL: String = "Tüm içerikler"
    const val LABEL_FAVORITES: String = "Favorilerim"
    const val LABEL_RECENTLY_WATCHED: String = "Son izlenenler"

    fun categoryIdForRaw(rawCategory: String): String = "$CATEGORY_ID_PREFIX$rawCategory"

    fun isPlaylistCategoryId(filterId: String): Boolean = filterId.startsWith(CATEGORY_ID_PREFIX)

    fun extractRawCategory(filterId: String): String? = when {
        filterId == ALL_ID || filterId == FAVORITES_ID || filterId == RECENTLY_WATCHED_ID -> null
        filterId.startsWith(CATEGORY_ID_PREFIX) -> filterId.removePrefix(CATEGORY_ID_PREFIX)
        else -> filterId
    }

    fun isSpecialFilter(filterId: String): Boolean =
        filterId == ALL_ID || filterId == FAVORITES_ID || filterId == RECENTLY_WATCHED_ID

    fun displayLabelFor(filterId: String): String = when {
        filterId == ALL_ID -> LABEL_ALL
        filterId == FAVORITES_ID -> LABEL_FAVORITES
        filterId == RECENTLY_WATCHED_ID -> LABEL_RECENTLY_WATCHED
        filterId.startsWith(CATEGORY_ID_PREFIX) -> filterId.removePrefix(CATEGORY_ID_PREFIX)
        else -> filterId
    }
}

/**
 * Semantic icon hint for category rows.
 * Used strictly for visual icon rendering — NEVER alters stream/content type or playback behavior.
 */
enum class SmartCategoryIconType {
    SPORTS,
    MUSIC,
    CINEMA,
    DOCUMENTARY,
    NEWS,
    KIDS,
    DEFAULT_FOLDER
}

/**
 * Sorting modes for the category panel list ONLY.
 * Changing sort order NEVER mutates channel ordering inside any category.
 */
enum class SmartCategorySortOption(val label: String, val shortLabel: String) {
    ORIGINAL("Orijinal liste sırası", "Orijinal"),
    ALPHA_ASC("Alfabetik (A–Z)", "A–Z"),
    ALPHA_DESC("Alfabetik (Z–A)", "Z–A"),
    COUNT_DESC("En çok içerikli", "En çok"),
    COUNT_ASC("En az içerikli", "En az");

    companion object {
        fun fromStoredName(name: String?): SmartCategorySortOption {
            if (name.isNullOrBlank()) return ORIGINAL
            return entries.firstOrNull { it.name == name } ?: ORIGINAL
        }
    }
}

/**
 * Precomputed, immutable category descriptor derived dynamically from the active playlist.
 *
 * [rawName] preserves the exact original M3U `group-title` without any mutation.
 * [normalizedSearchKey] and [searchTokens] exist solely for fast search matching.
 */
data class SmartCategoryItem(
    val id: String,
    val rawName: String,
    val normalizedSearchKey: String,
    val searchTokens: List<String>,
    val itemCount: Int,
    val originalOrderIndex: Int,
    val iconType: SmartCategoryIconType
)

data class SmartCategoryQuickAccessCounts(
    val allCount: Int = 0,
    val favoritesCount: Int = 0,
    val recentlyWatchedCount: Int = 0
)

/**
 * Immutable snapshot consumed by the main-screen selector button and adaptive category panel.
 * All counts, sorting, pinning, and filtering are precomputed off the main thread.
 */
data class SmartCategoryPanelState(
    val isOpen: Boolean = false,
    val searchQuery: String = "",
    val selectedFilterId: String = SmartCategoryFilter.ALL_ID,
    val selectedDisplayLabel: String = SmartCategoryFilter.LABEL_ALL,
    val selectedIconType: SmartCategoryIconType? = null,
    val isFilterActive: Boolean = false,
    val sortOption: SmartCategorySortOption = SmartCategorySortOption.ORIGINAL,
    val quickAccess: SmartCategoryQuickAccessCounts = SmartCategoryQuickAccessCounts(),
    val pinnedCategories: List<SmartCategoryItem> = emptyList(),
    val recentCategories: List<SmartCategoryItem> = emptyList(),
    val displayedCategories: List<SmartCategoryItem> = emptyList(),
    val totalCategoryCount: Int = 0,
    val pinnedIds: Set<String> = emptySet(),
    val querySequence: Long = 0L
)
