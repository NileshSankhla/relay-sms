package `in`.relaysms.v2.sender

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.google.android.gms.tasks.Tasks
import com.google.firebase.messaging.FirebaseMessaging
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.config.AppMode
import java.util.concurrent.TimeUnit

class RelaySenderFlushWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    override fun doWork(): Result {
        if (AndroidRoleStore(applicationContext).mode() != AppMode.SENDER) {
            return Result.success()
        }
        val runtime = RelaySenderRuntime.getInstance(applicationContext)
        runtime.ensureFirebaseInitialized()
        val phase = runtime.reloadHealthCheck()
        if (phase != SenderPhase.READY) {
            return Result.success()
        }

        val status = runtime.statusSnapshot()
        if (status.enrolled && !status.pushTokenRegistered && runtime.ensureFirebaseInitialized()) {
            runCatching {
                val token = Tasks.await(FirebaseMessaging.getInstance().token, 5, TimeUnit.SECONDS)
                if (!token.isNullOrBlank()) {
                    runtime.registerPushToken(token)
                }
            }
        }

        val outcome = runtime.syncAndFlushNow(syncControlsFirst = true, flushOutbox = true)
        return if (outcome.outboxDeferred > 0 && !outcome.protocolFailed) {
            Result.retry()
        } else {
            Result.success()
        }
    }

    companion object {
        private const val WORK_FLUSH = "relaysms_sender_outbox_flush"
        private const val WORK_PERIODIC = "relaysms_sender_maintenance"

        fun enqueueExpedited(context: Context) {
            if (AndroidRoleStore(context).mode() != AppMode.SENDER) return
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = OneTimeWorkRequestBuilder<RelaySenderFlushWorker>()
                .setConstraints(constraints)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
                WORK_FLUSH,
                ExistingWorkPolicy.REPLACE,
                req
            )
        }

        fun ensurePeriodicMaintenance(context: Context) {
            if (AndroidRoleStore(context).mode() != AppMode.SENDER) return
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val req = PeriodicWorkRequestBuilder<RelaySenderFlushWorker>(15, TimeUnit.MINUTES)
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
            wm.cancelUniqueWork(WORK_FLUSH)
            wm.cancelUniqueWork(WORK_PERIODIC)
        }
    }
}
