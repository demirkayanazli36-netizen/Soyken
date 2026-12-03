package com.example.data.repository

import android.content.Context
import com.example.BuildConfig
import com.example.data.local.AppDatabase
import com.example.data.model.Channel
import com.example.data.model.PlaybackProgress
import com.example.data.model.Playlist
import com.example.data.model.ProgramReminder
import com.example.data.parser.DemoPlaylists
import com.example.data.parser.M3uParser
import com.example.data.network.MediaNetworkClient
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import okhttp3.Request
import com.example.billing.PremiumGatePolicy
import java.io.InputStream

class FreePlaylistLimitExceededException :
    IllegalStateException("Ücretsiz planda en fazla 1 oynatma listesi eklenebilir.")

class IptvRepository(context: Context) {

    private val appContext = context.applicationContext
    private val db = AppDatabase.getInstance(appContext)
    private val playlistDao = db.playlistDao()
    private val channelDao = db.channelDao()
    private val reminderDao = db.reminderDao()
    private val playbackProgressDao = db.playbackProgressDao()

    private val httpClient by lazy {
        MediaNetworkClient.createHttpClient(
            connectTimeoutMs = 8_000L,
            readTimeoutMs = 25_000L
        )
    }

    fun getAllPlaylists(): Flow<List<Playlist>> = playlistDao.getAllPlaylists()

    suspend fun getAllPlaylistsSync(): List<Playlist> = withContext(Dispatchers.IO) {
        playlistDao.getAllPlaylistsSync()
    }

    fun getActivePlaylist(): Flow<Playlist?> = playlistDao.getActivePlaylist()

    suspend fun getActivePlaylistSync(): Playlist? = withContext(Dispatchers.IO) {
        playlistDao.getActivePlaylistSync()
    }

    fun getChannelsForPlaylist(playlistId: Long): Flow<List<Channel>> =
        channelDao.getChannelsForPlaylist(playlistId)

    fun getFavoritesForPlaylist(playlistId: Long): Flow<List<Channel>> =
        channelDao.getFavoritesForPlaylist(playlistId)

    fun getCategoriesForPlaylist(playlistId: Long): Flow<List<String>> =
        channelDao.getCategoriesForPlaylist(playlistId)

    fun getChannelsByCategory(playlistId: Long, category: String): Flow<List<Channel>> =
        channelDao.getChannelsByCategory(playlistId, category)

    fun searchChannels(playlistId: Long, query: String): Flow<List<Channel>> =
        channelDao.searchChannels(playlistId, query)

    suspend fun setActivePlaylist(playlistId: Long) = withContext(Dispatchers.IO) {
        playlistDao.clearActivePlaylists()
        playlistDao.setActivePlaylist(playlistId)
    }

    suspend fun deletePlaylist(playlist: Playlist) = withContext(Dispatchers.IO) {
        playlistDao.deletePlaylist(playlist)
        // If deleted playlist was active, activate the first available
        val remaining = playlistDao.getActivePlaylistSync()
        if (remaining == null) {
            val all = playlistDao.getPlaylistCount()
            // Room cascades channel deletion
        }
    }

    suspend fun toggleFavorite(channel: Channel) = withContext(Dispatchers.IO) {
        channelDao.setFavorite(channel.id, !channel.isFavorite)
    }

    private suspend fun insertChannelsChunked(channels: List<Channel>) {
        channels.chunked(500).forEach { batch ->
            channelDao.insertChannels(batch)
        }
    }

    suspend fun importFromUrl(
        name: String,
        url: String,
        isPremium: Boolean = true
    ): Result<Playlist> = withContext(Dispatchers.IO) {
        try {
            if (!PremiumGatePolicy.canAddAnotherUserPlaylist(isPremium, playlistDao.getAllPlaylistsSync())) {
                return@withContext Result.failure(FreePlaylistLimitExceededException())
            }
            val sanitizedRaw = M3uParser.sanitizeUrlPart(url)
            val normalizedUrl = M3uParser.toHlsPlaylistUrl(sanitizedRaw)
            val httpFallbackRaw = if (sanitizedRaw.startsWith("https://", ignoreCase = true)) {
                "http://" + sanitizedRaw.substring(8)
            } else {
                null
            }
            val candidateUrls = buildList {
                add(sanitizedRaw)
                add(normalizedUrl)
                httpFallbackRaw?.let {
                    add(it)
                    add(M3uParser.toHlsPlaylistUrl(it))
                }
            }.filter { it.isNotBlank() }.distinct()

            val userAgents = listOf(
                "IPTVSmartersPlayer",
                "Mozilla/5.0 (Linux; Android 14; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
                "VLC/3.0.20 LibVLC/3.0.20",
                "SoykenPlay/${BuildConfig.VERSION_NAME} IPTV HLS Client"
            )

            var bodyText: String? = null
            var resolvedSourceUrl: String = normalizedUrl.ifBlank { sanitizedRaw }
            var lastHttpCode = 0
            var lastException: Exception? = null

            outer@ for (candidateUrl in candidateUrls) {
                val schemeIdx = candidateUrl.indexOf("://")
                val origin = if (schemeIdx != -1) {
                    val pathIdx = candidateUrl.indexOf('/', schemeIdx + 3)
                    if (pathIdx == -1) candidateUrl else candidateUrl.substring(0, pathIdx)
                } else {
                    null
                }
                var sslFailedForUrl = false

                for (ua in userAgents) {
                    if (sslFailedForUrl) break
                    val reqBuilder = Request.Builder()
                        .url(candidateUrl)
                        .header("User-Agent", ua)
                        .header("Accept", "*/*")
                    if (ua.startsWith("Mozilla/") && origin != null) {
                        reqBuilder.header("Referer", "$origin/")
                    }
                    try {
                        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val text = resp.body?.string()
                                if (!text.isNullOrBlank()) {
                                    bodyText = text
                                    resolvedSourceUrl = resp.request.url.toString()
                                    break@outer
                                }
                            } else {
                                if (lastHttpCode == 0 || (lastHttpCode == 404 && resp.code != 404)) {
                                    lastHttpCode = resp.code
                                }
                            }
                        }
                    } catch (e: Exception) {
                        lastException = e
                        val cls = e.javaClass.name
                        if (cls.contains("SSL", ignoreCase = true) || cls.contains("Cert", ignoreCase = true)) {
                            sslFailedForUrl = true
                        }
                    }
                }
            }

            val resolvedBody = bodyText
                ?: return@withContext Result.failure(
                    Exception(
                        when {
                            lastHttpCode > 0 -> "HTTP Hatası: $lastHttpCode"
                            lastException != null -> lastException?.localizedMessage ?: "Bağlantı hatası"
                            else -> "Boş yanıt alındı"
                        }
                    )
                )

            val parsedChannels = if (M3uParser.isDirectHlsManifest(resolvedBody)) {
                listOf(
                    Channel(
                        playlistId = 0L,
                        name = name.ifBlank { "Canlı HLS Yayını" },
                        streamUrl = resolvedSourceUrl,
                        logoUrl = null,
                        category = "Canlı HLS (M3U8)",
                        channelNumber = 1
                    )
                )
            } else {
                M3uParser.parseString(resolvedBody, 0L)
            }

            if (parsedChannels.isEmpty()) {
                return@withContext Result.failure(Exception("M3U8/M3U bağlantısında geçerli kanal bulunamadı"))
            }

            val resolvedName = name.ifBlank { "HLS (M3U8) Listesi" }
            val saved = db.withTransaction {
                if (!PremiumGatePolicy.canAddAnotherUserPlaylist(isPremium, playlistDao.getAllPlaylistsSync())) {
                    throw FreePlaylistLimitExceededException()
                }
                val playlistId = playlistDao.insertPlaylist(
                    Playlist(
                        name = resolvedName,
                        sourceUrl = resolvedSourceUrl,
                        isLocalFile = false,
                        channelCount = 0,
                        isActive = false
                    )
                )
                val boundChannels = parsedChannels.map { it.copy(id = 0L, playlistId = playlistId) }
                insertChannelsChunked(boundChannels)
                val updated = Playlist(
                    id = playlistId,
                    name = resolvedName,
                    sourceUrl = resolvedSourceUrl,
                    isLocalFile = false,
                    channelCount = boundChannels.size,
                    isActive = true
                )
                playlistDao.clearActivePlaylists()
                playlistDao.updatePlaylist(updated)
                updated
            }

            Result.success(saved)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun importFromInputStream(
        name: String,
        inputStream: InputStream,
        isPremium: Boolean = true
    ): Result<Playlist> =
        withContext(Dispatchers.IO) {
            try {
                if (!PremiumGatePolicy.canAddAnotherUserPlaylist(isPremium, playlistDao.getAllPlaylistsSync())) {
                    return@withContext Result.failure(FreePlaylistLimitExceededException())
                }

                val parsedChannels = M3uParser.parse(inputStream, 0L)
                if (parsedChannels.isEmpty()) {
                    return@withContext Result.failure(Exception("Dosyada geçerli kanal bulunamadı"))
                }

                val resolvedName = name.ifBlank { "Yüklenen HLS Listesi" }
                val saved = db.withTransaction {
                    if (!PremiumGatePolicy.canAddAnotherUserPlaylist(isPremium, playlistDao.getAllPlaylistsSync())) {
                        throw FreePlaylistLimitExceededException()
                    }
                    val playlistId = playlistDao.insertPlaylist(
                        Playlist(
                            name = resolvedName,
                            sourceUrl = null,
                            isLocalFile = true,
                            channelCount = 0,
                            isActive = false
                        )
                    )
                    val boundChannels = parsedChannels.map { it.copy(id = 0L, playlistId = playlistId) }
                    insertChannelsChunked(boundChannels)
                    val updated = Playlist(
                        id = playlistId,
                        name = resolvedName,
                        sourceUrl = null,
                        isLocalFile = true,
                        channelCount = boundChannels.size,
                        isActive = true
                    )
                    playlistDao.clearActivePlaylists()
                    playlistDao.updatePlaylist(updated)
                    updated
                }

                Result.success(saved)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    suspend fun importFromString(
        name: String,
        content: String,
        isPremium: Boolean = true
    ): Result<Playlist> =
        withContext(Dispatchers.IO) {
            try {
                if (!PremiumGatePolicy.canAddAnotherUserPlaylist(isPremium, playlistDao.getAllPlaylistsSync())) {
                    return@withContext Result.failure(FreePlaylistLimitExceededException())
                }

                val trimmedContent = content.trim()
                val parsedChannels = M3uParser.parseString(trimmedContent, 0L)
                if (parsedChannels.isEmpty()) {
                    return@withContext Result.failure(Exception("M3U8/M3U içeriğinde geçerli kanal bulunamadı"))
                }

                val resolvedName = name.ifBlank { "Özel HLS Listesi" }
                val saved = db.withTransaction {
                    if (!PremiumGatePolicy.canAddAnotherUserPlaylist(isPremium, playlistDao.getAllPlaylistsSync())) {
                        throw FreePlaylistLimitExceededException()
                    }
                    val playlistId = playlistDao.insertPlaylist(
                        Playlist(
                            name = resolvedName,
                            sourceUrl = null,
                            isLocalFile = false,
                            channelCount = 0,
                            isActive = false
                        )
                    )
                    val boundChannels = parsedChannels.map { it.copy(id = 0L, playlistId = playlistId) }
                    insertChannelsChunked(boundChannels)
                    val updated = Playlist(
                        id = playlistId,
                        name = resolvedName,
                        sourceUrl = null,
                        isLocalFile = false,
                        channelCount = boundChannels.size,
                        isActive = true
                    )
                    playlistDao.clearActivePlaylists()
                    playlistDao.updatePlaylist(updated)
                    updated
                }

                Result.success(saved)
            } catch (e: Exception) {
                Result.failure(e)
            }
        }

    private suspend fun migrateAllChannelsToHlsOnce() {
        val prefs = appContext.getSharedPreferences("soyken_play_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("hls_url_migrated_v3", false)) {
            val existingChannels = channelDao.getAllChannelsSync()
            val toUpdate = existingChannels.mapNotNull { ch ->
                val hlsUrl = M3uParser.toHlsStreamUrl(ch.streamUrl)
                if (hlsUrl != ch.streamUrl) ch.copy(streamUrl = hlsUrl) else null
            }
            if (toUpdate.isNotEmpty()) {
                db.withTransaction {
                    toUpdate.chunked(500).forEach { batch ->
                        channelDao.insertChannels(batch)
                    }
                }
            }
            prefs.edit().putBoolean("hls_url_migrated_v3", true).apply()
        }
    }

    suspend fun cleanupInvalidProgress() = withContext(Dispatchers.IO) {
        playbackProgressDao.deleteInvalidLiveOrZeroDurationProgress()
    }

    suspend fun initializeDemoIfEmpty() = withContext(Dispatchers.IO) {
        playbackProgressDao.deleteInvalidLiveOrZeroDurationProgress()
        val count = playlistDao.getPlaylistCount()
        if (count == 0) {
            val playlistId = playlistDao.insertPlaylist(
                Playlist(
                    name = DemoPlaylists.DEMO_PLAYLIST_NAME,
                    sourceUrl = "demo://soyken_play",
                    isLocalFile = false,
                    channelCount = 0,
                    isActive = true
                )
            )
            val demoChannels = DemoPlaylists.getDemoChannels(appContext, playlistId)
            insertChannelsChunked(demoChannels)
            playlistDao.updatePlaylist(
                Playlist(
                    id = playlistId,
                    name = DemoPlaylists.DEMO_PLAYLIST_NAME,
                    sourceUrl = "demo://soyken_play",
                    isLocalFile = false,
                    channelCount = demoChannels.size,
                    isActive = true
                )
            )
        } else {
            val allPlaylists = playlistDao.getAllPlaylistsSync()
            for (pl in allPlaylists) {
                if (pl.sourceUrl == "demo://soyken_play") {
                    val existingDemo = channelDao.getChannelsForPlaylistSync(pl.id)
                    val needsRefresh = existingDemo.isEmpty() ||
                        existingDemo.any {
                            !it.streamUrl.contains(".m3u8", ignoreCase = true) ||
                                it.streamUrl.contains("hls.ted.com", ignoreCase = true) ||
                                it.streamUrl.contains("test_001/stream.m3u8", ignoreCase = true) ||
                                it.streamUrl.contains("cph-p2p-msl.akamaized.net", ignoreCase = true)
                        }
                    if (needsRefresh) {
                        channelDao.deleteChannelsByPlaylist(pl.id)
                        val updatedChannels = DemoPlaylists.getDemoChannels(appContext, pl.id)
                        insertChannelsChunked(updatedChannels)
                        playlistDao.updatePlaylist(pl.copy(channelCount = updatedChannels.size))
                    }
                }
            }
            migrateAllChannelsToHlsOnce()
        }
    }

    fun getAllPlaybackProgress(): Flow<List<PlaybackProgress>> =
        playbackProgressDao.getAllProgress()

    suspend fun getPlaybackProgressSync(streamUrl: String): PlaybackProgress? =
        withContext(Dispatchers.IO) {
            val normalized = M3uParser.toHlsStreamUrl(streamUrl)
            val found = playbackProgressDao.getProgressByStreamUrl(normalized)
                ?: playbackProgressDao.getProgressByStreamUrl(streamUrl)
            found?.takeIf { !it.isLive && it.durationMs >= MIN_VOD_DURATION_MS }
        }

    suspend fun savePlaybackProgress(
        channel: Channel,
        positionMs: Long,
        durationMs: Long,
        isLive: Boolean
    ) = withContext(Dispatchers.IO) {
        val normalizedUrl = M3uParser.toHlsStreamUrl(channel.streamUrl)
        // Never save resume timestamp for live broadcasts or unknown-duration streams
        if (isLive || durationMs < MIN_VOD_DURATION_MS) {
            return@withContext
        }
        if (isPlaybackCompleted(positionMs, durationMs)) {
            playbackProgressDao.deleteProgress(normalizedUrl)
            return@withContext
        }
        if (positionMs < MIN_RESUME_POSITION_MS) {
            return@withContext
        }
        playbackProgressDao.upsertProgress(
            PlaybackProgress(
                streamUrl = normalizedUrl,
                channelId = channel.id,
                channelName = channel.name,
                positionMs = positionMs,
                durationMs = durationMs,
                isLive = false,
                updatedAt = System.currentTimeMillis()
            )
        )
    }

    suspend fun clearPlaybackProgress(streamUrl: String) = withContext(Dispatchers.IO) {
        val normalizedUrl = M3uParser.toHlsStreamUrl(streamUrl)
        playbackProgressDao.deleteProgress(normalizedUrl)
        if (normalizedUrl != streamUrl) {
            playbackProgressDao.deleteProgress(streamUrl)
        }
    }

    suspend fun findChannelForResume(channelId: Long, streamUrl: String?): Channel? =
        withContext(Dispatchers.IO) {
            if (channelId > 0L) {
                val byId = channelDao.getChannelById(channelId)
                if (byId != null) return@withContext byId
            }
            if (!streamUrl.isNullOrBlank()) {
                val normalized = M3uParser.toHlsStreamUrl(streamUrl)
                channelDao.getChannelByStreamUrl(normalized)
                    ?: channelDao.getChannelByStreamUrl(streamUrl)
            } else {
                null
            }
        }

    fun getAllReminders(): Flow<List<ProgramReminder>> = reminderDao.getAllReminders()

    suspend fun hasReminder(programId: String): Boolean = withContext(Dispatchers.IO) {
        reminderDao.hasReminder(programId)
    }

    suspend fun addReminder(reminder: ProgramReminder) = withContext(Dispatchers.IO) {
        reminderDao.insertReminder(reminder)
    }

    suspend fun removeReminder(programId: String): Int = withContext(Dispatchers.IO) {
        reminderDao.deleteReminderById(programId)
    }

    suspend fun deleteExpiredReminders(cutoffMillis: Long) = withContext(Dispatchers.IO) {
        reminderDao.deleteLegacyProgramReminders()
        reminderDao.deleteExpiredReminders(cutoffMillis)
    }

    suspend fun findCentralM3uPlaylistSync(storedPlaylistId: Long = -1L): Playlist? =
        withContext(Dispatchers.IO) {
            val all = playlistDao.getAllPlaylistsSync()
            all.firstOrNull { it.sourceUrl == com.example.data.centralm3u.CentralM3uConfig.PERMANENT_SOURCE_ID }
                ?: if (storedPlaylistId > 0L) {
                    all.firstOrNull {
                        it.id == storedPlaylistId &&
                            it.name == com.example.data.centralm3u.CentralM3uConfig.PLAYLIST_DISPLAY_NAME
                    }
                } else {
                    null
                }
        }

    suspend fun upsertCentralM3uPlaylistAtomically(
        parsedChannels: List<Channel>,
        storedPlaylistId: Long,
        activatePlaylist: Boolean,
        allowCreate: Boolean = true,
        isPremium: Boolean = true
    ): Playlist? = withContext(Dispatchers.IO) {
        require(parsedChannels.isNotEmpty()) { "Central M3U channel list must not be empty" }
        db.withTransaction {
            val allPlaylists = playlistDao.getAllPlaylistsSync()
            val existing = allPlaylists.firstOrNull {
                it.sourceUrl == com.example.data.centralm3u.CentralM3uConfig.PERMANENT_SOURCE_ID
            } ?: if (storedPlaylistId > 0L) {
                allPlaylists.firstOrNull {
                    it.id == storedPlaylistId &&
                        it.name == com.example.data.centralm3u.CentralM3uConfig.PLAYLIST_DISPLAY_NAME
                }
            } else {
                null
            }

            if (existing != null) {
                // Existing central playlist update is ALWAYS free and never counts as adding a new playlist
                val oldChannels = channelDao.getChannelsForPlaylistSync(existing.id)
                val mergedChannels = com.example.data.centralm3u.CentralM3uValidatorAndMerger
                    .mergePreservingFavorites(
                        existingChannels = oldChannels,
                        incomingChannels = parsedChannels,
                        playlistId = existing.id
                    )

                channelDao.deleteChannelsByPlaylist(existing.id)
                insertChannelsChunked(mergedChannels)

                // Keep existing channel reminders pointing at the refreshed channel rows
                val newChannels = channelDao.getChannelsForPlaylistSync(existing.id)
                val idRemap = com.example.data.centralm3u.CentralM3uValidatorAndMerger
                    .buildStableChannelIdRemap(oldChannels, newChannels)
                if (idRemap.isNotEmpty()) {
                    val existingReminders = reminderDao.getAllRemindersSync()
                    for (reminder in existingReminders) {
                        val remappedId = idRemap[reminder.channelId] ?: continue
                        reminderDao.insertReminder(reminder.copy(channelId = remappedId))
                    }
                }

                val shouldBeActive = if (activatePlaylist) true else existing.isActive
                if (activatePlaylist) {
                    playlistDao.clearActivePlaylists()
                }
                val updated = existing.copy(
                    name = com.example.data.centralm3u.CentralM3uConfig.PLAYLIST_DISPLAY_NAME,
                    sourceUrl = com.example.data.centralm3u.CentralM3uConfig.PERMANENT_SOURCE_ID,
                    isLocalFile = false,
                    channelCount = mergedChannels.size,
                    isActive = shouldBeActive
                )
                playlistDao.updatePlaylist(updated)
                updated
            } else {
                // Background auto-update MUST NEVER recreate a deleted central playlist
                if (!allowCreate) {
                    return@withTransaction null
                }
                // Transactional Option B guard: prevents concurrent personal + central imports
                // from ever exceeding the Free 1-playlist limit.
                if (!PremiumGatePolicy.canAddAnotherUserPlaylist(isPremium, allPlaylists)) {
                    throw FreePlaylistLimitExceededException()
                }

                val newId = playlistDao.insertPlaylist(
                    Playlist(
                        name = com.example.data.centralm3u.CentralM3uConfig.PLAYLIST_DISPLAY_NAME,
                        sourceUrl = com.example.data.centralm3u.CentralM3uConfig.PERMANENT_SOURCE_ID,
                        isLocalFile = false,
                        channelCount = 0,
                        isActive = false
                    )
                )
                val normalizedChannels = parsedChannels.mapIndexed { index, ch ->
                    ch.copy(id = 0L, playlistId = newId, channelNumber = index + 1)
                }
                insertChannelsChunked(normalizedChannels)

                if (activatePlaylist) {
                    playlistDao.clearActivePlaylists()
                }
                val created = Playlist(
                    id = newId,
                    name = com.example.data.centralm3u.CentralM3uConfig.PLAYLIST_DISPLAY_NAME,
                    sourceUrl = com.example.data.centralm3u.CentralM3uConfig.PERMANENT_SOURCE_ID,
                    isLocalFile = false,
                    channelCount = normalizedChannels.size,
                    isActive = activatePlaylist
                )
                playlistDao.updatePlaylist(created)
                created
            }
        }
    }

    companion object {
        const val MIN_RESUME_POSITION_MS = 3_000L
        const val MIN_VOD_DURATION_MS = 15_000L

        fun isPlaybackCompleted(positionMs: Long, durationMs: Long): Boolean {
            if (durationMs < 20_000L) return false
            val remainingMs = durationMs - positionMs
            val ratio = positionMs.toDouble() / durationMs.toDouble()
            return remainingMs <= 8_000L || ratio >= 0.97
        }
    }
}
