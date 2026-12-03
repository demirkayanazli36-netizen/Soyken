package com.example.data.category

import android.content.SharedPreferences

/**
 * Minimal key-value storage abstraction enabling pure-JVM testing of device-local persistence
 * without requiring Robolectric or Android framework stubs.
 */
interface SmartCategoryKeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

/**
 * Android device-local SharedPreferences adapter.
 * Strictly local-only — data is never transmitted to Firebase or any external server.
 */
class AndroidSharedPreferencesStore(
    private val prefs: SharedPreferences
) : SmartCategoryKeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }
}

/**
 * In-memory store for deterministic JVM unit tests (simulates persistence across recreations).
 */
class InMemorySmartCategoryStore : SmartCategoryKeyValueStore {
    private val map = LinkedHashMap<String, String>()

    override fun getString(key: String): String? = map[key]

    override fun putString(key: String, value: String) {
        map[key] = value
    }

    override fun remove(key: String) {
        map.remove(key)
    }

    fun snapshotKeys(): Set<String> = map.keys.toSet()
}

/**
 * Device-local, playlist-isolated persistence for Soyken Smart Category:
 * - Pinned categories (per playlist, independent of channel favorites)
 * - Recently used categories (per playlist, max [MAX_RECENT_CATEGORIES] distinct, MRU order)
 * - Category sort preference (device-local)
 * - Recently watched channel IDs/URLs (per playlist, lightweight companion to existing Room progress)
 *
 * Strictly device-local: zero cloud sync, zero Firebase writes, zero new database tables.
 */
class SmartCategoryPreferences(
    private val store: SmartCategoryKeyValueStore
) {

    fun getSortOption(): SmartCategorySortOption {
        return SmartCategorySortOption.fromStoredName(store.getString(KEY_SORT_OPTION))
    }

    fun setSortOption(option: SmartCategorySortOption) {
        store.putString(KEY_SORT_OPTION, option.name)
    }

    fun getPinnedCategoryIds(playlistId: Long): List<String> {
        if (playlistId <= 0L) return emptyList()
        return deserializeStringList(store.getString(pinnedKey(playlistId)))
    }

    /**
     * Toggles [categoryId] in the pinned list for [playlistId].
     * Returns true if now pinned, false if unpinned.
     */
    fun togglePinnedCategory(playlistId: Long, categoryId: String): Boolean {
        if (playlistId <= 0L || !SmartCategoryFilter.isPlaylistCategoryId(categoryId)) return false
        val current = getPinnedCategoryIds(playlistId).toMutableList()
        val nowPinned = if (current.remove(categoryId)) {
            false
        } else {
            current.add(0, categoryId)
            true
        }
        store.putString(pinnedKey(playlistId), serializeStringList(current))
        return nowPinned
    }

    fun getRecentCategoryIds(playlistId: Long): List<String> {
        if (playlistId <= 0L) return emptyList()
        return deserializeStringList(store.getString(recentKey(playlistId)))
            .take(MAX_RECENT_CATEGORIES)
    }

    /**
     * Records a recently selected playlist category in MRU order, capped at [MAX_RECENT_CATEGORIES].
     * Duplicate selections move to the front rather than duplicating.
     */
    fun recordRecentCategory(playlistId: Long, categoryId: String): List<String> {
        if (playlistId <= 0L || !SmartCategoryFilter.isPlaylistCategoryId(categoryId)) {
            return getRecentCategoryIds(playlistId)
        }
        val current = getRecentCategoryIds(playlistId).toMutableList()
        current.remove(categoryId)
        current.add(0, categoryId)
        val trimmed = current.take(MAX_RECENT_CATEGORIES)
        store.putString(recentKey(playlistId), serializeStringList(trimmed))
        return trimmed
    }

    fun clearRecentCategories(playlistId: Long) {
        if (playlistId <= 0L) return
        store.remove(recentKey(playlistId))
    }

    /**
     * Prunes deleted categories after a playlist refresh while keeping all still-existing
     * pinned and recent categories intact.
     */
    fun pruneDeletedCategories(playlistId: Long, validCategoryIds: Set<String>): Boolean {
        if (playlistId <= 0L || validCategoryIds.isEmpty()) return false
        var changed = false

        val pinned = getPinnedCategoryIds(playlistId)
        val validPinned = pinned.filter { it in validCategoryIds }
        if (validPinned.size != pinned.size) {
            store.putString(pinnedKey(playlistId), serializeStringList(validPinned))
            changed = true
        }

        val recent = getRecentCategoryIds(playlistId)
        val validRecent = recent.filter { it in validCategoryIds }.take(MAX_RECENT_CATEGORIES)
        if (validRecent.size != recent.size) {
            store.putString(recentKey(playlistId), serializeStringList(validRecent))
            changed = true
        }

        return changed
    }

    /**
     * Lightweight device-local recent watch log per playlist (supports Live TV alongside
     * existing Room PlaybackProgress for VOD without creating any new database).
     */
    fun getRecentWatchedKeys(playlistId: Long): List<String> {
        if (playlistId <= 0L) return emptyList()
        return deserializeStringList(store.getString(watchedKey(playlistId)))
            .take(MAX_RECENT_WATCHED_CHANNELS)
    }

    fun recordWatchedChannel(playlistId: Long, normalizedStreamUrl: String) {
        if (playlistId <= 0L || normalizedStreamUrl.isBlank()) return
        val current = getRecentWatchedKeys(playlistId).toMutableList()
        current.remove(normalizedStreamUrl)
        current.add(0, normalizedStreamUrl)
        val trimmed = current.take(MAX_RECENT_WATCHED_CHANNELS)
        store.putString(watchedKey(playlistId), serializeStringList(trimmed))
    }

    fun clearPlaylistData(playlistId: Long) {
        if (playlistId <= 0L) return
        store.remove(pinnedKey(playlistId))
        store.remove(recentKey(playlistId))
        store.remove(watchedKey(playlistId))
    }

    companion object {
        const val MAX_RECENT_CATEGORIES = 5
        const val MAX_RECENT_WATCHED_CHANNELS = 40

        private const val KEY_SORT_OPTION = "smart_cat_sort_option"
        private const val KEY_PINNED_PREFIX = "smart_cat_pinned_pl_"
        private const val KEY_RECENT_PREFIX = "smart_cat_recent_pl_"
        private const val KEY_WATCHED_PREFIX = "smart_cat_watched_pl_"

        private fun pinnedKey(playlistId: Long): String = "$KEY_PINNED_PREFIX$playlistId"
        private fun recentKey(playlistId: Long): String = "$KEY_RECENT_PREFIX$playlistId"
        private fun watchedKey(playlistId: Long): String = "$KEY_WATCHED_PREFIX$playlistId"

        /**
         * Lossless length-prefixed encoding (`<utf16_len>:<value>`) so arbitrary category names
         * containing emojis, colons, quotes, pipes, or newlines survive serialization intact.
         */
        internal fun serializeStringList(items: List<String>): String {
            if (items.isEmpty()) return ""
            val sb = StringBuilder()
            for (item in items) {
                sb.append(item.length).append(':').append(item)
            }
            return sb.toString()
        }

        internal fun deserializeStringList(encoded: String?): List<String> {
            if (encoded.isNullOrEmpty()) return emptyList()
            val result = ArrayList<String>()
            var idx = 0
            val total = encoded.length
            while (idx < total) {
                val colon = encoded.indexOf(':', idx)
                if (colon <= idx) break
                val len = encoded.substring(idx, colon).toIntOrNull() ?: break
                val start = colon + 1
                val end = start + len
                if (len < 0 || end > total) break
                result.add(encoded.substring(start, end))
                idx = end
            }
            return result
        }
    }
}
