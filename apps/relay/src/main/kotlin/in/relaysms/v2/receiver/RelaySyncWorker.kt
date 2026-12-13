package `in`.relaysms.v2.receiver

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.google.android.gms.tasks.Tasks
import com.google.firebase.messaging.FirebaseMessaging
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.config.AppMode
import java.util.concurrent.TimeUnit
import relay.ReceiverErrorCode

/**
 * WorkManager worker covering background retries in Receiver mode
 * (flushing pending window signals, syncing Always-On/control records, and repairing push tokens).
 */
class RelaySyncWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    override fun doWork(): Result {
        if (AndroidRoleStore(applicationContext).mode() != AppMode.RECEIVER) {
            return Result.success()
        }
        val runtime = ReceiverRuntime.getInstance(applicationContext)
        runtime.ensureFirebaseInitialized()
        runtime.setOnCodeClearedListener {
            Notifications.cancelCodeNotification(applicationContext)
        }
        val phase = runtime.reloadHealthCheck()
        if (phase != RuntimePhase.READY) {
            return Result.success()
        }

        val statusBefore = runtime.statusSnapshot()
        if (statusBefore.enrolled && !statusBefore.pushTokenRegistered && runtime.ensureFirebaseInitialized()) {
            runCatching {
                val token = Tasks.await(FirebaseMessaging.getInstance().token, 5, TimeUnit.SECONDS)
                if (!token.isNullOrBlank()) {
                    runtime.registerPushToken(token)
                }
            }
        }

        val outcome = runtime.syncNow(fromPushWake = false)
        val snap = runtime.consentSnapshot()
        WindowForegroundService.syncServiceForOpenWindows(
            applicationContext,
            snap.openCount,
            snap.isAlwaysOnActive
        )
        if (outcome.deliveredOtp) {
            val newest = runtime.currentFeed().firstOrNull()
            val ttl = newest?.let { maxOf(1_000L, it.expiresAtMs - System.currentTimeMillis()) }
            Notifications.postGenericCodeNotification(applicationContext, ttl)
        } else {
            runtime.feedModel().pruneExpired()
        }
        val shouldRetry = outcome.syncResult.deferred > 0 ||
            runtime.hasPendingWindowSignals() ||
            outcome.errorCode in setOf(
                ReceiverErrorCode.RELAY_NETWORK_IO,
                ReceiverErrorCode.RELAY_HTTP_5XX,
                ReceiverErrorCode.RELAY_HTTP_429
            )
        return if (shouldRetry) Result.retry() else Result.success()
    }

    companion object {
        private const val WORK_RETRY = "relaysms_receiver_sync_retry"
        private const val WORK_PERIODIC = "relaysms_receiver_idle_maintenance"

        fun scheduleOneShotRetry(context: Context) {
            if (AndroidRoleStore(context).mode() != AppMode.RECEIVER) return
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<RelaySyncWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_RETRY,
                ExistingWorkPolicy.REPLACE,
                req
            )
        }

        fun ensurePeriodicMaintenance(context: Context) {
            if (AndroidRoleStore(context).mode() != AppMode.RECEIVER) return
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<RelaySyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                WORK_PERIODIC,
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }

        fun cancelAll(context: Context) {
            val wm = WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork(WORK_RETRY)
            wm.cancelUniqueWork(WORK_PERIODIC)
        }
    }
}
