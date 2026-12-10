/**
 * Configures periodic and reactive WorkManager scheduling for automatic
 * photo/video backup.
 */
package com.simplephotos.sync

import android.content.Context
import android.provider.MediaStore
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.work.*
import com.simplephotos.ui.navigation.NavViewModel.Companion.KEY_WIFI_ONLY_BACKUP
import kotlinx.coroutines.flow.first
import java.util.concurrent.TimeUnit

/**
 * The network a backup run may use (N11a). Automatic runs — periodic,
 * new-media, the one fired when the app opens — follow the user's Wi-Fi-only
 * setting; a run the user explicitly asked for uses any network.
 *
 * Before this, the background schedule always waited for Wi-Fi while opening
 * the app uploaded on any network, and neither read the setting.
 */
fun backupNetworkType(wifiOnly: Boolean, userInitiated: Boolean): NetworkType =
    if (userInitiated || !wifiOnly) NetworkType.CONNECTED else NetworkType.UNMETERED

/**
 * Configures WorkManager scheduling for [BackupWorker].
 *
 * Two strategies run in parallel:
 * - **Periodic**: every 15 minutes as a fallback safety net.
 * - **Reactive**: content-URI triggers on MediaStore that fire within seconds
 *   of a new photo/video being captured. The reactive observer is a one-shot
 *   worker that must be re-registered after each execution.
 */
object SyncScheduler {
    private const val TAG = "SyncScheduler"
    private const val WORK_NAME = "photo_backup"
    private const val REACTIVE_WORK_NAME = "photo_backup_reactive"
    private const val AUTO_NOW_WORK_NAME = "photo_backup_immediate"
    private const val MANUAL_NOW_WORK_NAME = "photo_backup_manual"

    /** The Wi-Fi-only setting; on by default, and on when it cannot be read. */
    suspend fun readWifiOnly(dataStore: DataStore<Preferences>): Boolean =
        try {
            dataStore.data.first()[KEY_WIFI_ONLY_BACKUP] ?: true
        } catch (e: Exception) {
            Log.w(TAG, "could not read the Wi-Fi-only setting — assuming Wi-Fi only", e)
            true
        }

    /**
     * (Re)arm the periodic and reactive backups for [wifiOnly]. `UPDATE`, not
     * `KEEP`: with `KEEP` the first constraints ever enqueued stayed forever, so
     * changing the setting could not take effect.
     */
    fun schedule(context: Context, wifiOnly: Boolean) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(backupNetworkType(wifiOnly, userInitiated = false))
            .setRequiresBatteryNotLow(true)
            .build()

        val periodicRequest = PeriodicWorkRequestBuilder<BackupWorker>(15, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES)
            .build()

        WorkManager.getInstance(context)
            .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, periodicRequest)

        rescheduleReactive(context, wifiOnly)
        Log.i(TAG, "backup scheduled (wifiOnly=$wifiOnly)")
    }

    /**
     * Re-register the reactive content-URI observer. Called by BackupWorker at
     * the end of doWork() so that the next media change is also detected.
     */
    fun rescheduleReactive(context: Context, wifiOnly: Boolean) {
        val reactiveConstraints = Constraints.Builder()
            .setRequiredNetworkType(backupNetworkType(wifiOnly, userInitiated = false))
            .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
            .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
            // Small delay to batch rapid bursts (e.g., burst-mode photos)
            .setTriggerContentUpdateDelay(5, TimeUnit.SECONDS)
            .setTriggerContentMaxDelay(30, TimeUnit.SECONDS)
            .build()

        val reactiveRequest = OneTimeWorkRequestBuilder<BackupWorker>()
            .setConstraints(reactiveConstraints)
            .build()

        WorkManager.getInstance(context)
            .enqueueUniqueWork(REACTIVE_WORK_NAME, ExistingWorkPolicy.REPLACE, reactiveRequest)
    }

    /**
     * Run a backup pass now. [userInitiated] (the user just enabled folders)
     * uses any network; the automatic app-open pass follows [wifiOnly].
     *
     * Separate unique names, so an automatic pass waiting for Wi-Fi never
     * swallows one the user asked for (both are `KEEP`; `BackupWorker`'s gate
     * keeps two passes from running at once).
     */
    fun triggerNow(context: Context, wifiOnly: Boolean, userInitiated: Boolean) {
        val request = OneTimeWorkRequestBuilder<BackupWorker>()
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(backupNetworkType(wifiOnly, userInitiated))
                    .build()
            )
            // Expedited so the pass starts immediately even under Doze; falls
            // back to a normal job if the app is out of expedited quota (TODO
            // #9). The worker's getForegroundInfo() backs this on API < 31.
            // Content-URI-triggered work can't be expedited, so only these do.
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            if (userInitiated) MANUAL_NOW_WORK_NAME else AUTO_NOW_WORK_NAME,
            ExistingWorkPolicy.KEEP,
            request,
        )
    }

    fun cancel(context: Context) {
        val wm = WorkManager.getInstance(context)
        wm.cancelUniqueWork(WORK_NAME)
        wm.cancelUniqueWork(REACTIVE_WORK_NAME)
        wm.cancelUniqueWork(AUTO_NOW_WORK_NAME)
        wm.cancelUniqueWork(MANUAL_NOW_WORK_NAME)
    }
}
