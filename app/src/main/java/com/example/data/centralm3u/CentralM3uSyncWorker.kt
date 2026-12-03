package com.example.data.centralm3u

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.data.repository.IptvRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Periodic WorkManager worker that silently checks for GitHub RAW M3U updates
 * ONLY when the user has explicitly installed "Soyken Güncel M3U" and hasn't deleted it.
 */
class CentralM3uSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val store = SharedPreferencesCentralM3uStore(applicationContext)
        if (!store.isInstalledByUser) {
            return@withContext Result.success()
        }

        val repository = IptvRepository(applicationContext)
        val manager = CentralM3uSyncManager(
            store = store,
            localStorage = RoomCentralM3uLocalStorage(repository),
            downloader = CentralM3uDownloader(),
            scheduler = WorkManagerCentralM3uSyncScheduler(applicationContext)
        )

        when (manager.runBackgroundAutoUpdateIfEligible(forceCheck = true)) {
            CentralM3uSyncOutcome.UPDATED,
            CentralM3uSyncOutcome.ALREADY_UP_TO_DATE,
            CentralM3uSyncOutcome.SKIPPED_ALREADY_IN_PROGRESS,
            CentralM3uSyncOutcome.SKIPPED_NOT_INSTALLED,
            CentralM3uSyncOutcome.SKIPPED_INTERVAL_NOT_ELAPSED,
            CentralM3uSyncOutcome.SKIPPED_FREE_PLAYLIST_LIMIT,
            CentralM3uSyncOutcome.FAILED_INVALID_M3U -> Result.success()

            CentralM3uSyncOutcome.FAILED_DOWNLOAD,
            CentralM3uSyncOutcome.FAILED_DB -> {
                if (runAttemptCount < 2) Result.retry() else Result.success()
            }
        }
    }
}
