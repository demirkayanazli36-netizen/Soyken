package com.example.data.centralm3u

import android.content.Context
import android.content.SharedPreferences

/**
 * Persistence contract for tracking whether the user explicitly installed
 * "Soyken Güncel M3U" and storing HTTP conditional-sync metadata (ETag, Last-Modified, SHA-256).
 */
interface CentralM3uStore {
    var isInstalledByUser: Boolean
    var localPlaylistId: Long
    var etag: String?
    var lastModified: String?
    var contentSha256: String?
    var lastCheckedAtMs: Long
    var lastUpdatedAtMs: Long

    fun markInstalled(
        playlistId: Long,
        sha256: String?,
        etag: String?,
        lastModified: String?,
        timestampMs: Long
    )

    fun markChecked(timestampMs: Long)

    fun markUninstalledAndClear()
}

class SharedPreferencesCentralM3uStore(
    private val prefs: SharedPreferences
) : CentralM3uStore {

    constructor(context: Context) : this(
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    )

    override var isInstalledByUser: Boolean
        get() = prefs.getBoolean(KEY_INSTALLED_BY_USER, false)
        set(value) {
            prefs.edit().putBoolean(KEY_INSTALLED_BY_USER, value).apply()
        }

    override var localPlaylistId: Long
        get() = prefs.getLong(KEY_LOCAL_PLAYLIST_ID, -1L)
        set(value) {
            prefs.edit().putLong(KEY_LOCAL_PLAYLIST_ID, value).apply()
        }

    override var etag: String?
        get() = prefs.getString(KEY_ETAG, null)
        set(value) {
            prefs.edit().putString(KEY_ETAG, value).apply()
        }

    override var lastModified: String?
        get() = prefs.getString(KEY_LAST_MODIFIED, null)
        set(value) {
            prefs.edit().putString(KEY_LAST_MODIFIED, value).apply()
        }

    override var contentSha256: String?
        get() = prefs.getString(KEY_CONTENT_SHA256, null)
        set(value) {
            prefs.edit().putString(KEY_CONTENT_SHA256, value).apply()
        }

    override var lastCheckedAtMs: Long
        get() = prefs.getLong(KEY_LAST_CHECKED_AT_MS, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_CHECKED_AT_MS, value).apply()
        }

    override var lastUpdatedAtMs: Long
        get() = prefs.getLong(KEY_LAST_UPDATED_AT_MS, 0L)
        set(value) {
            prefs.edit().putLong(KEY_LAST_UPDATED_AT_MS, value).apply()
        }

    override fun markInstalled(
        playlistId: Long,
        sha256: String?,
        etag: String?,
        lastModified: String?,
        timestampMs: Long
    ) {
        prefs.edit()
            .putBoolean(KEY_INSTALLED_BY_USER, true)
            .putLong(KEY_LOCAL_PLAYLIST_ID, playlistId)
            .putString(KEY_CONTENT_SHA256, sha256)
            .putString(KEY_ETAG, etag)
            .putString(KEY_LAST_MODIFIED, lastModified)
            .putLong(KEY_LAST_CHECKED_AT_MS, timestampMs)
            .putLong(KEY_LAST_UPDATED_AT_MS, timestampMs)
            .apply()
    }

    override fun markChecked(timestampMs: Long) {
        prefs.edit()
            .putLong(KEY_LAST_CHECKED_AT_MS, timestampMs)
            .apply()
    }

    override fun markUninstalledAndClear() {
        prefs.edit()
            .putBoolean(KEY_INSTALLED_BY_USER, false)
            .remove(KEY_LOCAL_PLAYLIST_ID)
            .remove(KEY_ETAG)
            .remove(KEY_LAST_MODIFIED)
            .remove(KEY_CONTENT_SHA256)
            .remove(KEY_LAST_CHECKED_AT_MS)
            .remove(KEY_LAST_UPDATED_AT_MS)
            .apply()
    }

    companion object {
        const val PREFS_NAME = "soyken_central_m3u_prefs"
        private const val KEY_INSTALLED_BY_USER = "central_m3u_installed_by_user"
        private const val KEY_LOCAL_PLAYLIST_ID = "central_m3u_local_playlist_id"
        private const val KEY_ETAG = "central_m3u_etag"
        private const val KEY_LAST_MODIFIED = "central_m3u_last_modified"
        private const val KEY_CONTENT_SHA256 = "central_m3u_content_sha256"
        private const val KEY_LAST_CHECKED_AT_MS = "central_m3u_last_checked_at_ms"
        private const val KEY_LAST_UPDATED_AT_MS = "central_m3u_last_updated_at_ms"
    }
}

class InMemoryCentralM3uStore : CentralM3uStore {
    override var isInstalledByUser: Boolean = false
    override var localPlaylistId: Long = -1L
    override var etag: String? = null
    override var lastModified: String? = null
    override var contentSha256: String? = null
    override var lastCheckedAtMs: Long = 0L
    override var lastUpdatedAtMs: Long = 0L

    override fun markInstalled(
        playlistId: Long,
        sha256: String?,
        etag: String?,
        lastModified: String?,
        timestampMs: Long
    ) {
        isInstalledByUser = true
        localPlaylistId = playlistId
        contentSha256 = sha256
        this.etag = etag
        this.lastModified = lastModified
        lastCheckedAtMs = timestampMs
        lastUpdatedAtMs = timestampMs
    }

    override fun markChecked(timestampMs: Long) {
        lastCheckedAtMs = timestampMs
    }

    override fun markUninstalledAndClear() {
        isInstalledByUser = false
        localPlaylistId = -1L
        etag = null
        lastModified = null
        contentSha256 = null
        lastCheckedAtMs = 0L
        lastUpdatedAtMs = 0L
    }
}
