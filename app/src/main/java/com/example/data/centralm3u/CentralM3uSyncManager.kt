package com.example.data.centralm3u

import com.example.billing.PremiumGatePolicy
import com.example.data.model.Channel
import com.example.data.model.Playlist
import com.example.data.repository.FreePlaylistLimitExceededException
import com.example.data.repository.IptvRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicLong

sealed class CentralM3uUiState {
    data object Idle : CentralM3uUiState()

    /**
     * [progressFraction] is strictly derived from real `Content-Length` bytes read (`0f..1f`),
     * or `null` when server omits `Content-Length` (indeterminate bar, never fake percentages).
     */
    data class Downloading(
        val progressFraction: Float? = null,
        val message: String = CentralM3uConfig.UI_MSG_DOWNLOADING
    ) : CentralM3uUiState()

    data class Preparing(
        val message: String = CentralM3uConfig.UI_MSG_PREPARING
    ) : CentralM3uUiState()

    data class Success(
        val message: String = CentralM3uConfig.UI_MSG_SUCCESS
    ) : CentralM3uUiState()

    data class Error(
        val message: String = CentralM3uConfig.UI_MSG_ERROR
    ) : CentralM3uUiState()
}

enum class CentralM3uSyncOutcome {
    UPDATED,
    ALREADY_UP_TO_DATE,
    SKIPPED_ALREADY_IN_PROGRESS,
    SKIPPED_NOT_INSTALLED,
    SKIPPED_INTERVAL_NOT_ELAPSED,
    SKIPPED_FREE_PLAYLIST_LIMIT,
    FAILED_DOWNLOAD,
    FAILED_INVALID_M3U,
    FAILED_DB
}

/**
 * Abstraction over local playlist storage so both Room (`IptvRepository`) and deterministic
 * JVM unit tests can exercise the full atomic sync, Option B limit, and rollback workflow.
 */
interface CentralM3uLocalStorage {
    suspend fun getAllPlaylists(): List<Playlist>
    suspend fun findCentralPlaylist(storedPlaylistId: Long): Playlist?
    suspend fun upsertCentralPlaylistAtomically(
        channels: List<Channel>,
        storedPlaylistId: Long,
        activatePlaylist: Boolean,
        allowCreate: Boolean = true,
        isPremium: Boolean = true
    ): Playlist?
    suspend fun setActivePlaylist(playlistId: Long)
}

class RoomCentralM3uLocalStorage(
    private val repository: IptvRepository
) : CentralM3uLocalStorage {
    override suspend fun getAllPlaylists(): List<Playlist> =
        repository.getAllPlaylistsSync()

    override suspend fun findCentralPlaylist(storedPlaylistId: Long): Playlist? =
        repository.findCentralM3uPlaylistSync(storedPlaylistId)

    override suspend fun upsertCentralPlaylistAtomically(
        channels: List<Channel>,
        storedPlaylistId: Long,
        activatePlaylist: Boolean,
        allowCreate: Boolean,
        isPremium: Boolean
    ): Playlist? = repository.upsertCentralM3uPlaylistAtomically(
        parsedChannels = channels,
        storedPlaylistId = storedPlaylistId,
        activatePlaylist = activatePlaylist,
        allowCreate = allowCreate,
        isPremium = isPremium
    )

    override suspend fun setActivePlaylist(playlistId: Long) {
        repository.setActivePlaylist(playlistId)
    }
}

/**
 * Orchestrates one-tap centralized M3U installation and silent background auto-updates.
 *
 * Key invariants:
 * - Single-flight [Mutex] guarantees rapid repeated taps never spawn concurrent downloads.
 * - Option B Access Policy: initial creation counts toward the Free 1-playlist limit via
 *   [PremiumGatePolicy.canAddAnotherUserPlaylist], enforced both pre-download and inside Room
 *   transactions. Updating an already-installed central playlist ("VİP") is ALWAYS free.
 * - Background auto-update runs ONLY if user previously tapped "Güncel M3U Listesini Yükle"
 *   AND the central playlist still exists in local playlists (`allowCreate = false`).
 * - Deleting the central playlist cancels WorkManager, bumps [deleteGeneration], and makes
 *   in-flight update resurrection impossible.
 * - Uses conditional HTTP (ETag / Last-Modified) + SHA-256 comparison to skip redundant DB writes.
 * - Failed downloads or invalid M3U payloads NEVER corrupt or wipe the existing working playlist.
 * - Background refreshes NEVER touch other user playlists or interrupt active ExoPlayer playback.
 */
class CentralM3uSyncManager(
    private val store: CentralM3uStore,
    private val localStorage: CentralM3uLocalStorage,
    private val downloader: CentralM3uDownloader = CentralM3uDownloader(),
    private val scheduler: CentralM3uSyncScheduler = NoOpCentralM3uSyncScheduler,
    private val urlProvider: () -> String = { CentralM3uConfig.GITHUB_RAW_M3U_URL },
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) {
    private val syncMutex = Mutex()
    private val deleteGeneration = AtomicLong(0L)

    private val _uiState = MutableStateFlow<CentralM3uUiState>(CentralM3uUiState.Idle)
    val uiState: StateFlow<CentralM3uUiState> = _uiState.asStateFlow()

    private val _isInstalled = MutableStateFlow(store.isInstalledByUser)
    val isInstalled: StateFlow<Boolean> = _isInstalled.asStateFlow()

    fun dismissStatus() {
        val current = _uiState.value
        if (current is CentralM3uUiState.Success || current is CentralM3uUiState.Error) {
            _uiState.value = CentralM3uUiState.Idle
        }
    }

    /**
     * Synchronizes [isInstalled] state against actual Room database contents on app launch.
     * If user deleted the playlist while the app was closed or DB was reset, cleans up auto-update state.
     */
    suspend fun reconcileInstallState(): Boolean {
        if (!store.isInstalledByUser) {
            _isInstalled.value = false
            return false
        }
        val existing = localStorage.findCentralPlaylist(store.localPlaylistId)
        if (existing == null) {
            store.markUninstalledAndClear()
            _isInstalled.value = false
            scheduler.cancelPeriodicSync()
            return false
        }
        if (store.localPlaylistId != existing.id) {
            store.localPlaylistId = existing.id
        }
        _isInstalled.value = true
        return true
    }

    /**
     * One-tap user-initiated install or manual refresh.
     * - If the central playlist ("VİP") does NOT exist yet, enforces [PremiumGatePolicy.canAddAnotherUserPlaylist]
     *   for Option B (both before download and atomically in Room).
     * - If the central playlist ALREADY exists, updates it in-place for FREE (never treated as a new playlist).
     */
    suspend fun installOrUpdateManually(
        activatePlaylist: Boolean = true,
        isPremium: Boolean = true
    ): CentralM3uSyncOutcome {
        if (!syncMutex.tryLock()) {
            return CentralM3uSyncOutcome.SKIPPED_ALREADY_IN_PROGRESS
        }
        return try {
            val startDeleteGen = deleteGeneration.get()
            val nowMs = nowProvider()
            val existingPlaylist = localStorage.findCentralPlaylist(store.localPlaylistId)

            // Option B pre-download check: creating a new central playlist respects Free 1-playlist limit.
            // Updating an already-installed central playlist is always free.
            if (existingPlaylist == null) {
                val allPlaylists = localStorage.getAllPlaylists()
                if (!PremiumGatePolicy.canAddAnotherUserPlaylist(isPremium, allPlaylists)) {
                    _uiState.value = CentralM3uUiState.Idle
                    return CentralM3uSyncOutcome.SKIPPED_FREE_PLAYLIST_LIMIT
                }
            }

            val hasValidLocalCopy = existingPlaylist != null && existingPlaylist.channelCount > 0
            _uiState.value = CentralM3uUiState.Downloading(progressFraction = null)

            val fetchResult = downloader.download(
                url = urlProvider(),
                etag = if (hasValidLocalCopy) store.etag else null,
                lastModified = if (hasValidLocalCopy) store.lastModified else null,
                bypassCache = true,
                onProgress = { fraction ->
                    _uiState.value = CentralM3uUiState.Downloading(progressFraction = fraction)
                }
            )

            // If user deleted the central playlist while this manual refresh was in flight, abort cleanly
            if (deleteGeneration.get() != startDeleteGen) {
                _uiState.value = CentralM3uUiState.Idle
                return CentralM3uSyncOutcome.SKIPPED_NOT_INSTALLED
            }

            when (fetchResult) {
                CentralM3uFetchResult.NotModified -> {
                    val currentExisting = localStorage.findCentralPlaylist(store.localPlaylistId)
                    if (currentExisting != null) {
                        store.markChecked(nowMs)
                        if (activatePlaylist && !currentExisting.isActive) {
                            localStorage.setActivePlaylist(currentExisting.id)
                        }
                        store.isInstalledByUser = true
                        store.localPlaylistId = currentExisting.id
                        _isInstalled.value = true
                        scheduler.schedulePeriodicSync()
                        _uiState.value = CentralM3uUiState.Success()
                        CentralM3uSyncOutcome.ALREADY_UP_TO_DATE
                    } else {
                        _uiState.value = CentralM3uUiState.Error()
                        CentralM3uSyncOutcome.FAILED_DOWNLOAD
                    }
                }

                is CentralM3uFetchResult.Failure -> {
                    _uiState.value = CentralM3uUiState.Error()
                    CentralM3uSyncOutcome.FAILED_DOWNLOAD
                }

                is CentralM3uFetchResult.Downloaded -> {
                    _uiState.value = CentralM3uUiState.Preparing()

                    // Fast path: identical SHA-256 and local playlist already intact -> skip Room write
                    if (hasValidLocalCopy &&
                        !store.contentSha256.isNullOrBlank() &&
                        store.contentSha256 == fetchResult.sha256 &&
                        localStorage.findCentralPlaylist(existingPlaylist!!.id) != null
                    ) {
                        store.markInstalled(
                            playlistId = existingPlaylist.id,
                            sha256 = fetchResult.sha256,
                            etag = fetchResult.etag ?: store.etag,
                            lastModified = fetchResult.lastModified ?: store.lastModified,
                            timestampMs = nowMs
                        )
                        if (activatePlaylist && !existingPlaylist.isActive) {
                            localStorage.setActivePlaylist(existingPlaylist.id)
                        }
                        _isInstalled.value = true
                        scheduler.schedulePeriodicSync()
                        _uiState.value = CentralM3uUiState.Success()
                        return CentralM3uSyncOutcome.ALREADY_UP_TO_DATE
                    }

                    val parseResult = CentralM3uValidatorAndMerger.validateAndParse(
                        rawContent = fetchResult.content,
                        playlistId = existingPlaylist?.id ?: 0L
                    )
                    if (parseResult !is CentralM3uParseResult.Valid) {
                        _uiState.value = CentralM3uUiState.Error()
                        return CentralM3uSyncOutcome.FAILED_INVALID_M3U
                    }

                    if (deleteGeneration.get() != startDeleteGen) {
                        _uiState.value = CentralM3uUiState.Idle
                        return CentralM3uSyncOutcome.SKIPPED_NOT_INSTALLED
                    }

                    val savedPlaylist = try {
                        localStorage.upsertCentralPlaylistAtomically(
                            channels = parseResult.channels,
                            storedPlaylistId = store.localPlaylistId,
                            activatePlaylist = activatePlaylist,
                            allowCreate = existingPlaylist == null,
                            isPremium = isPremium
                        )
                    } catch (_: FreePlaylistLimitExceededException) {
                        _uiState.value = CentralM3uUiState.Idle
                        return CentralM3uSyncOutcome.SKIPPED_FREE_PLAYLIST_LIMIT
                    } catch (_: Exception) {
                        _uiState.value = CentralM3uUiState.Error()
                        return CentralM3uSyncOutcome.FAILED_DB
                    }

                    if (savedPlaylist == null) {
                        _uiState.value = CentralM3uUiState.Idle
                        return CentralM3uSyncOutcome.SKIPPED_NOT_INSTALLED
                    }

                    store.markInstalled(
                        playlistId = savedPlaylist.id,
                        sha256 = fetchResult.sha256,
                        etag = fetchResult.etag,
                        lastModified = fetchResult.lastModified,
                        timestampMs = nowMs
                    )
                    _isInstalled.value = true
                    scheduler.schedulePeriodicSync()
                    _uiState.value = CentralM3uUiState.Success()
                    CentralM3uSyncOutcome.UPDATED
                }
            }
        } finally {
            syncMutex.unlock()
        }
    }

    /**
     * Silent background auto-update triggered on app launch, foreground resume (when interval elapsed),
     * or WorkManager periodic sync.
     *
     * Never creates a new playlist (`allowCreate = false`), never activates/switches playlists,
     * never interrupts active playback, never displays blocking UI, and NEVER auto-adds or
     * resurrects a deleted playlist.
     */
    suspend fun runBackgroundAutoUpdateIfEligible(
        forceCheck: Boolean = false
    ): CentralM3uSyncOutcome {
        if (!store.isInstalledByUser) {
            _isInstalled.value = false
            return CentralM3uSyncOutcome.SKIPPED_NOT_INSTALLED
        }

        val nowMs = nowProvider()
        if (!forceCheck && store.lastCheckedAtMs > 0L) {
            val elapsed = nowMs - store.lastCheckedAtMs
            if (elapsed in 0L until CentralM3uConfig.FOREGROUND_MIN_CHECK_INTERVAL_MS) {
                return CentralM3uSyncOutcome.SKIPPED_INTERVAL_NOT_ELAPSED
            }
        }

        if (!syncMutex.tryLock()) {
            return CentralM3uSyncOutcome.SKIPPED_ALREADY_IN_PROGRESS
        }
        return try {
            val startDeleteGen = deleteGeneration.get()
            // Double-check after acquiring lock: user may have deleted the playlist!
            if (!store.isInstalledByUser) {
                _isInstalled.value = false
                return CentralM3uSyncOutcome.SKIPPED_NOT_INSTALLED
            }
            val existingPlaylist = localStorage.findCentralPlaylist(store.localPlaylistId)
            if (existingPlaylist == null) {
                store.markUninstalledAndClear()
                _isInstalled.value = false
                scheduler.cancelPeriodicSync()
                return CentralM3uSyncOutcome.SKIPPED_NOT_INSTALLED
            }

            val fetchResult = downloader.download(
                url = urlProvider(),
                etag = store.etag,
                lastModified = store.lastModified,
                bypassCache = false
            )

            // Delete-vs-update race check immediately after network I/O
            if (deleteGeneration.get() != startDeleteGen || !store.isInstalledByUser) {
                _isInstalled.value = false
                return CentralM3uSyncOutcome.SKIPPED_NOT_INSTALLED
            }

            when (fetchResult) {
                CentralM3uFetchResult.NotModified -> {
                    store.markChecked(nowMs)
                    CentralM3uSyncOutcome.ALREADY_UP_TO_DATE
                }

                is CentralM3uFetchResult.Failure -> {
                    CentralM3uSyncOutcome.FAILED_DOWNLOAD
                }

                is CentralM3uFetchResult.Downloaded -> {
                    if (!store.contentSha256.isNullOrBlank() &&
                        store.contentSha256 == fetchResult.sha256
                    ) {
                        store.markChecked(nowMs)
                        return CentralM3uSyncOutcome.ALREADY_UP_TO_DATE
                    }

                    val parseResult = CentralM3uValidatorAndMerger.validateAndParse(
                        rawContent = fetchResult.content,
                        playlistId = existingPlaylist.id
                    )
                    if (parseResult !is CentralM3uParseResult.Valid) {
                        return CentralM3uSyncOutcome.FAILED_INVALID_M3U
                    }

                    // Re-verify right before commit that user didn't delete the playlist mid-download
                    if (deleteGeneration.get() != startDeleteGen || !store.isInstalledByUser) {
                        _isInstalled.value = false
                        return CentralM3uSyncOutcome.SKIPPED_NOT_INSTALLED
                    }
                    val stillExists = localStorage.findCentralPlaylist(existingPlaylist.id)
                    if (stillExists == null) {
                        store.markUninstalledAndClear()
                        _isInstalled.value = false
                        scheduler.cancelPeriodicSync()
                        return CentralM3uSyncOutcome.SKIPPED_NOT_INSTALLED
                    }

                    // allowCreate = false guarantees background update can NEVER resurrect a deleted playlist
                    val saved = runCatching {
                        localStorage.upsertCentralPlaylistAtomically(
                            channels = parseResult.channels,
                            storedPlaylistId = stillExists.id,
                            activatePlaylist = false,
                            allowCreate = false,
                            isPremium = true
                        )
                    }.getOrNull()

                    if (saved == null || deleteGeneration.get() != startDeleteGen || !store.isInstalledByUser) {
                        store.markUninstalledAndClear()
                        _isInstalled.value = false
                        scheduler.cancelPeriodicSync()
                        return CentralM3uSyncOutcome.SKIPPED_NOT_INSTALLED
                    }

                    store.markInstalled(
                        playlistId = saved.id,
                        sha256 = fetchResult.sha256,
                        etag = fetchResult.etag,
                        lastModified = fetchResult.lastModified,
                        timestampMs = nowMs
                    )
                    _isInstalled.value = true
                    CentralM3uSyncOutcome.UPDATED
                }
            }
        } finally {
            syncMutex.unlock()
        }
    }

    /**
     * Must be invoked whenever a playlist is deleted from "Oynatma Listelerim".
     * If the deleted playlist is the central M3U playlist ("VİP"), permanently disables
     * auto-updates, increments [deleteGeneration] to abort any in-flight sync, and cancels
     * scheduled WorkManager sync until the user explicitly taps again.
     */
    fun onPlaylistDeleted(playlist: Playlist) {
        val isCentral = playlist.sourceUrl == CentralM3uConfig.PERMANENT_SOURCE_ID ||
            (store.localPlaylistId > 0L && playlist.id == store.localPlaylistId)
        if (isCentral) {
            deleteGeneration.incrementAndGet()
            store.markUninstalledAndClear()
            _isInstalled.value = false
            _uiState.value = CentralM3uUiState.Idle
            scheduler.cancelPeriodicSync()
        }
    }
}
