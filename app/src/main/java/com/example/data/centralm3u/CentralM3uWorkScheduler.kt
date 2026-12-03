package com.example.data.centralm3u

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

interface CentralM3uSyncScheduler {
    fun schedulePeriodicSync()
    fun cancelPeriodicSync()
}

class WorkManagerCentralM3uSyncScheduler(
    private val context: Context
) : CentralM3uSyncScheduler {

    override fun schedulePeriodicSync() {
        runCatching {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = PeriodicWorkRequestBuilder<CentralM3uSyncWorker>(
                CentralM3uConfig.AUTO_UPDATE_INTERVAL_HOURS,
                TimeUnit.HOURS
            )
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork(
                    CentralM3uConfig.UNIQUE_PERIODIC_WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
        }
    }

    override fun cancelPeriodicSync() {
        runCatching {
            WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork(CentralM3uConfig.UNIQUE_PERIODIC_WORK_NAME)
        }
    }
}

object NoOpCentralM3uSyncScheduler : CentralM3uSyncScheduler {
    override fun schedulePeriodicSync() = Unit
    override fun cancelPeriodicSync() = Unit
}
