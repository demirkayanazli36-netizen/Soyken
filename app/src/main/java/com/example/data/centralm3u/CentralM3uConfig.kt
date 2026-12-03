package com.example.data.centralm3u

import java.net.URI

/**
 * Central configuration for the single GitHub RAW M3U playlist integration.
 *
 * Security & Policy invariants:
 * - Single centralized M3U source (no catalog, no user-editable GitHub URL, no GitHub login).
 * - Strictly HTTPS in production; embedded credentials in URLs are always rejected.
 * - Never ships fake stream URLs or mock M3U contents. Set [GITHUB_RAW_M3U_URL] to the
 *   verified GitHub RAW HTTPS URL before shipping to end users.
 */
object CentralM3uConfig {
    const val PLAYLIST_DISPLAY_NAME = "VİP"
    const val PERMANENT_SOURCE_ID = "soyken://central-github-m3u"

    /**
     * Centralized GitHub RAW HTTPS URL for the official Soyken Play M3U playlist.
     * Preserves RFC-3986 UTF-8 URL encoding (%C4%B0) for Turkish capital 'İ' in "VİP.m3u".
     */
    const val GITHUB_RAW_M3U_URL =
        "https://raw.githubusercontent.com/demirkayanazli36-netizen/soykenm.3u/main/V%C4%B0P.m3u"

    const val MAX_FILE_SIZE_BYTES = 25L * 1024L * 1024L // 25 MB hard cap
    const val CONNECT_TIMEOUT_SECONDS = 15L
    const val READ_TIMEOUT_SECONDS = 30L
    const val MAX_REDIRECTS = 3
    const val MAX_TRANSIENT_RETRIES = 1

    const val AUTO_UPDATE_INTERVAL_HOURS = 6L
    const val FOREGROUND_MIN_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1_000L // 6 hours
    const val UNIQUE_PERIODIC_WORK_NAME = "soyken_central_m3u_auto_sync"

    const val UI_MSG_DOWNLOADING = "Güncel liste indiriliyor..."
    const val UI_MSG_PREPARING = "İçerikler hazırlanıyor..."
    const val UI_MSG_SUCCESS = "Güncel liste başarıyla yüklendi!"
    const val UI_MSG_ERROR = "Güncel liste yüklenemedi. Lütfen daha sonra tekrar deneyin."

    /**
     * Validates that a target URL is safe to download from.
     * - Production always requires strict `https://` with a non-blank host and NO embedded userInfo.
     * - Rejects GitHub repository HTML pages (`github.com`) and `.git` clone URLs.
     * - [allowLoopbackHttpForTest] is strictly for local JVM loopback test servers (`127.0.0.1` / `localhost`).
     */
    fun isValidDownloadUrl(
        rawUrl: String,
        allowLoopbackHttpForTest: Boolean = false
    ): Boolean {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.endsWith(".git", ignoreCase = true)) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return false

        // Reject non-raw GitHub repository URLs
        if (host == "github.com" || host == "www.github.com") return false

        // Reject embedded credentials (e.g., https://token@host/file.m3u)
        if (!uri.rawUserInfo.isNullOrEmpty()) return false

        return when (scheme) {
            "https" -> true
            "http" -> allowLoopbackHttpForTest && (host == "127.0.0.1" || host == "localhost")
            else -> false
        }
    }
}
