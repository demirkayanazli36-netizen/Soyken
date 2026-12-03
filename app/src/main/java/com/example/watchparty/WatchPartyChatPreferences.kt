package com.example.watchparty

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class DanmakuSpeed(
    val storageKey: String,
    val labelTr: String,
    val durationMs: Long
) {
    SLOW("SLOW", "Yavaş", 9_000L),
    NORMAL("NORMAL", "Normal", 6_000L),
    FAST("FAST", "Hızlı", 4_000L);

    companion object {
        fun fromStorage(raw: String?): DanmakuSpeed {
            return entries.firstOrNull {
                it.storageKey.equals(raw?.trim(), ignoreCase = true)
            } ?: NORMAL
        }
    }
}

enum class DanmakuTextSize(
    val storageKey: String,
    val labelTr: String,
    val messageSp: Float,
    val senderSp: Float
) {
    SMALL("SMALL", "Küçük", 12f, 11f),
    NORMAL("NORMAL", "Normal", 14f, 12.5f),
    LARGE("LARGE", "Büyük", 17f, 14.5f);

    companion object {
        fun fromStorage(raw: String?): DanmakuTextSize {
            return entries.firstOrNull {
                it.storageKey.equals(raw?.trim(), ignoreCase = true)
            } ?: NORMAL
        }
    }
}

enum class DanmakuPosition(
    val storageKey: String,
    val labelTr: String
) {
    TOP("TOP", "Üst"),
    CENTER("CENTER", "Orta");

    companion object {
        fun fromStorage(raw: String?): DanmakuPosition {
            return entries.firstOrNull {
                it.storageKey.equals(raw?.trim(), ignoreCase = true)
            } ?: TOP
        }
    }
}

/**
 * Local-only user preferences for Watch Party quick chat & floating Danmaku overlay.
 *
 * Defaults:
 * - Danmaku enabled: true
 * - Speed: NORMAL (~6s)
 * - Text size: NORMAL
 * - Opacity: 0.85f (clamped to 0.35f..1.0f)
 * - Position: TOP
 * - Unread badge enabled: true
 *
 * Privacy invariant: Strictly stored in local SharedPreferences (`soyken_play_prefs`).
 * Never transmitted to Firebase or any remote server.
 */
data class WatchPartyChatPreferences(
    val danmakuEnabled: Boolean = true,
    val speed: DanmakuSpeed = DanmakuSpeed.NORMAL,
    val textSize: DanmakuTextSize = DanmakuTextSize.NORMAL,
    val opacity: Float = DEFAULT_OPACITY,
    val position: DanmakuPosition = DanmakuPosition.TOP,
    val unreadBadgeEnabled: Boolean = true
) {
    val clampedOpacity: Float
        get() = opacity.coerceIn(MIN_OPACITY, MAX_OPACITY)

    companion object {
        const val MIN_OPACITY = 0.35f
        const val MAX_OPACITY = 1.0f
        const val DEFAULT_OPACITY = 0.85f
    }
}

interface WatchPartyPreferencesStorage {
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun getFloat(key: String, defaultValue: Float): Float
    fun putFloat(key: String, value: Float)
    fun getString(key: String, defaultValue: String?): String?
    fun putString(key: String, value: String)
}

class SharedPreferencesChatStorage(
    private val prefs: SharedPreferences
) : WatchPartyPreferencesStorage {
    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        prefs.getBoolean(key, defaultValue)

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun getFloat(key: String, defaultValue: Float): Float =
        prefs.getFloat(key, defaultValue)

    override fun putFloat(key: String, value: Float) {
        prefs.edit().putFloat(key, value).apply()
    }

    override fun getString(key: String, defaultValue: String?): String? =
        prefs.getString(key, defaultValue)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }
}

class InMemoryChatPreferencesStorage : WatchPartyPreferencesStorage {
    private val values = mutableMapOf<String, Any>()

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        (values[key] as? Boolean) ?: defaultValue

    override fun putBoolean(key: String, value: Boolean) {
        values[key] = value
    }

    override fun getFloat(key: String, defaultValue: Float): Float =
        (values[key] as? Float) ?: defaultValue

    override fun putFloat(key: String, value: Float) {
        values[key] = value
    }

    override fun getString(key: String, defaultValue: String?): String? =
        (values[key] as? String) ?: defaultValue

    override fun putString(key: String, value: String) {
        values[key] = value
    }
}

/**
 * Persists [WatchPartyChatPreferences] using Soyken Play's existing local `soyken_play_prefs`
 * SharedPreferences file without introducing any new database or cloud dependency.
 */
class WatchPartyChatPreferencesStore(
    private val storage: WatchPartyPreferencesStorage
) {
    constructor(context: Context) : this(
        SharedPreferencesChatStorage(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        )
    )

    private val _preferences = MutableStateFlow(load())
    val preferences: StateFlow<WatchPartyChatPreferences> = _preferences.asStateFlow()

    fun current(): WatchPartyChatPreferences = _preferences.value

    fun update(transform: (WatchPartyChatPreferences) -> WatchPartyChatPreferences): WatchPartyChatPreferences {
        var updatedValue = _preferences.value
        _preferences.update { prev ->
            val rawNext = transform(prev)
            val sanitized = rawNext.copy(
                opacity = rawNext.opacity.coerceIn(
                    WatchPartyChatPreferences.MIN_OPACITY,
                    WatchPartyChatPreferences.MAX_OPACITY
                )
            )
            updatedValue = sanitized
            sanitized
        }
        persist(updatedValue)
        return updatedValue
    }

    private fun load(): WatchPartyChatPreferences {
        return WatchPartyChatPreferences(
            danmakuEnabled = storage.getBoolean(KEY_DANMAKU_ENABLED, true),
            speed = DanmakuSpeed.fromStorage(storage.getString(KEY_DANMAKU_SPEED, DanmakuSpeed.NORMAL.storageKey)),
            textSize = DanmakuTextSize.fromStorage(storage.getString(KEY_DANMAKU_TEXT_SIZE, DanmakuTextSize.NORMAL.storageKey)),
            opacity = storage.getFloat(KEY_DANMAKU_OPACITY, WatchPartyChatPreferences.DEFAULT_OPACITY)
                .coerceIn(WatchPartyChatPreferences.MIN_OPACITY, WatchPartyChatPreferences.MAX_OPACITY),
            position = DanmakuPosition.fromStorage(storage.getString(KEY_DANMAKU_POSITION, DanmakuPosition.TOP.storageKey)),
            unreadBadgeEnabled = storage.getBoolean(KEY_UNREAD_BADGE_ENABLED, true)
        )
    }

    private fun persist(prefs: WatchPartyChatPreferences) {
        storage.putBoolean(KEY_DANMAKU_ENABLED, prefs.danmakuEnabled)
        storage.putString(KEY_DANMAKU_SPEED, prefs.speed.storageKey)
        storage.putString(KEY_DANMAKU_TEXT_SIZE, prefs.textSize.storageKey)
        storage.putFloat(KEY_DANMAKU_OPACITY, prefs.clampedOpacity)
        storage.putString(KEY_DANMAKU_POSITION, prefs.position.storageKey)
        storage.putBoolean(KEY_UNREAD_BADGE_ENABLED, prefs.unreadBadgeEnabled)
    }

    companion object {
        const val PREFS_NAME = "soyken_play_prefs"
        private const val KEY_DANMAKU_ENABLED = "wp_danmaku_enabled"
        private const val KEY_DANMAKU_SPEED = "wp_danmaku_speed"
        private const val KEY_DANMAKU_TEXT_SIZE = "wp_danmaku_text_size"
        private const val KEY_DANMAKU_OPACITY = "wp_danmaku_opacity"
        private const val KEY_DANMAKU_POSITION = "wp_danmaku_position"
        private const val KEY_UNREAD_BADGE_ENABLED = "wp_chat_unread_badge_enabled"
    }
}
