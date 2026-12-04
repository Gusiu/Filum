package pl.wspa.filum.app.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import pl.wspa.filum.app.CycleResult
import pl.wspa.filum.app.FilumApplication
import pl.wspa.filum.app.ui.formatBytes
import pl.wspa.filum.data.BudgetTracker
import pl.wspa.filum.data.LogLevel
import pl.wspa.filum.data.LogEventEntity
import pl.wspa.filum.data.SyncSessionEntity
import pl.wspa.filum.protocol.ManifestRequest

/**
 * The sync cycle run in the background, as a `dataSync` foreground service.
 *
 * The work is interruptible by design. We do not try to finish everything in one go:
 * the first sync covers the device's whole library and on a typical phone does not fit
 * into a single background window, whatever that library weighs. The worker does what the
 * budget allows, saves state and ends by itself.
 */
class SyncWorker(
    context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {

    private val container get() = (applicationContext as FilumApplication).container

    override suspend fun doWork(): Result {
        val budget = BudgetTracker(container.database.budget())
        budget.prune()

        if (!budget.hasRoomToStart()) {
            // The budget is spent for the rolling window. That is not an error - just not
            // today. We return success so WorkManager does not multiply attempts.
            log(LogLevel.INFO, "budget_exhausted", "Background work budget spent; coming back later.")
            return Result.success()
        }

        val remaining = budget.remainingSeconds()
        val startedAt = System.currentTimeMillis()
        val deadline = container.cycleStop.begin(budgetEndsAtMillis = startedAt + remaining * 1000)

        // Until it ends, the home screen offers to stop the cycle.
        return try {
            runCycle(budget, startedAt, deadline)
        } finally {
            container.cycleStop.end(deadline)
        }
    }

    private suspend fun runCycle(budget: BudgetTracker, startedAt: Long, deadline: CycleStop.CycleDeadline): Result {
        setForeground(foregroundInfo(LOOKING_FOR_SERVER, stoppable = true))

        // Without the lock, Wi-Fi power saving can cut throughput several times over,
        // and the budget then drains on waiting rather than on transferring.
        val wifiLock = acquireWifiLock()

        return try {
            val result = coroutineScope {
                val progress = launch { followProgress(startedAt, deadline) }
                try {
                    container.syncRunner.runOnce(
                        mode = if (isFullReconciliation()) ManifestRequest.MODE_FULL else ManifestRequest.MODE_DELTA,
                        deadline = deadline,
                    )
                } finally {
                    progress.cancel()
                }
            }
            interpret(result, deadline.stopRequested)
        } catch (e: Exception) {
            Log.w(TAG, "The cycle ended in an exception", e)
            log(LogLevel.ERROR, "worker_failed", e.message ?: e::class.java.simpleName)
            // A retry would start again what the person had just stopped.
            if (deadline.stopRequested) Result.success() else Result.retry()
        } finally {
            runCatching { wifiLock?.release() }
            // Time spent is always recorded, including after an exception and after
            // cancellation - otherwise the budget would stop reflecting reality and the
            // system would kill the work at a random point in the next cycle.
            budget.record(startedAt, System.currentTimeMillis())
        }
    }

    private fun interpret(result: CycleResult, stopRequested: Boolean): Result =
        when (CycleOutcomes.decide(result, stopRequested)) {
            WorkerDecision.SUCCESS -> Result.success()
            WorkerDecision.RETRY -> Result.retry()
            WorkerDecision.FAILURE -> Result.failure()
        }

    /**
     * Whether this cycle should agree the complete file set.
     *
     * An incremental scan is cheap but rests on the MediaStore counter, which does not
     * cover files outside the index. A periodic full reconciliation catches what the
     * increment missed - and it is the only thing that lets the server compute orphans (§5.6).
     */
    private suspend fun isFullReconciliation(): Boolean {
        val last = container.database.scanState().get(VOLUME)?.lastFullScanAt ?: return true
        return System.currentTimeMillis() - last > FULL_SCAN_INTERVAL_MILLIS
    }

    private fun acquireWifiLock(): WifiManager.WifiLock? = runCatching {
        val manager = applicationContext.getSystemService(WifiManager::class.java)
        manager?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WIFI_LOCK_TAG)?.apply {
            setReferenceCounted(false)
            acquire()
        }
    }.getOrNull()

    private suspend fun log(level: LogLevel, code: String, message: String) {
        container.database.log().insert(
            LogEventEntity(at = System.currentTimeMillis(), level = level, code = code, message = message)
        )
        container.database.log().trim()
    }

    /**
     * Keeps the notification in step with the cycle until cancelled. The progress is read from
     * the database, where the cycle records it anyway, so the sync engine needs no hook for it.
     *
     * A refresh that fails is logged and tried again: thrown on, it would cancel the cycle
     * running alongside, which the notification only shows.
     */
    private suspend fun followProgress(runStartedAt: Long, deadline: CycleStop.CycleDeadline) {
        var shown = LOOKING_FOR_SERVER
        while (true) {
            delay(PROGRESS_INTERVAL_MILLIS)
            try {
                val stopRequested = deadline.stopRequested
                val files = container.database.files()
                val text = progressText(
                    session = container.database.sessions().latest(),
                    runStartedAt = runStartedAt,
                    waitingFiles = files.countWaiting(),
                    remainingBytes = files.remainingBytes(),
                    stopRequested = stopRequested,
                )
                if (text != shown) {
                    setForeground(foregroundInfo(text, stoppable = !stopRequested))
                    shown = text
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Could not refresh the notification", e)
            }
        }
    }

    /** [stoppable]: whether the notification offers to stop the cycle - not once it is stopping. */
    private fun foregroundInfo(text: String, stoppable: Boolean): ForegroundInfo {
        ensureChannel()

        val builder = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setContentTitle("Filum")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setSilent(true)

        if (stoppable) {
            val stop = PendingIntent.getBroadcast(
                applicationContext, 0,
                Intent(applicationContext, StopCycleReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stop)
        }

        return ForegroundInfo(NOTIFICATION_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    private fun ensureChannel() {
        val manager = applicationContext.getSystemService(NotificationManager::class.java) ?: return

        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Sync", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Progress of the background backup"
                setShowBadge(false)
            }
        )
    }

    companion object {
        private const val TAG = "FilumWorker"
        private const val CHANNEL_ID = "filum-sync"
        private const val NOTIFICATION_ID = 1
        private const val WIFI_LOCK_TAG = "filum:sync"
        private const val VOLUME = "external_primary"

        /** How often the notification is brought up to date with the cycle's progress. */
        private const val PROGRESS_INTERVAL_MILLIS = 2_000L

        /** How often we do a full reconciliation instead of an increment. */
        private const val FULL_SCAN_INTERVAL_MILLIS = 7L * 24 * 60 * 60 * 1000
    }
}

private const val LOOKING_FOR_SERVER = "Looking for the server…"

/**
 * The notification text for a cycle that started at [runStartedAt], from what the database shows
 * of it. The runner opens a session once a route to the server has answered and closes it when
 * the transfers end; the queue holds what is still to be sent.
 */
internal fun progressText(
    session: SyncSessionEntity?,
    runStartedAt: Long,
    waitingFiles: Int,
    remainingBytes: Long,
    stopRequested: Boolean,
): String = when {
    // Transfers under way are let finish, which on a slow link takes a while; meanwhile the
    // text says the request to stop was heard.
    stopRequested -> "Stopping…"
    // A session that started before this run belongs to an earlier cycle.
    session == null || session.startedAt < runStartedAt -> LOOKING_FOR_SERVER
    session.endedAt != null -> "Finishing…"
    waitingFiles == 0 -> "Comparing files with the server…"
    // Files enter the queue while the manifest is being agreed, before any is sent, so the
    // text counts what is queued rather than claiming it is being sent.
    else -> {
        val noun = if (waitingFiles == 1) "file" else "files"
        "$waitingFiles $noun queued, ${formatBytes(remainingBytes)} to send"
    }
}
