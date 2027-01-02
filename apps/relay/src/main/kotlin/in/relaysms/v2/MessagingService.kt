package `in`.relaysms.v2

import android.util.Log
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import `in`.relaysms.v2.config.AndroidInstanceConfigStore
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.config.AppMode
import `in`.relaysms.v2.receiver.Notifications
import `in`.relaysms.v2.receiver.ReceiverRuntime
import `in`.relaysms.v2.receiver.RelaySyncWorker
import `in`.relaysms.v2.receiver.RuntimePhase
import `in`.relaysms.v2.receiver.WindowForegroundService
import `in`.relaysms.v2.sender.RelaySenderFlushWorker
import `in`.relaysms.v2.sender.RelaySenderRuntime
import `in`.relaysms.v2.sender.SenderPhase
import relay.ReceiverErrorCode

/**
 * Unified data-only FCM wake handler dispatching to Sender or Receiver runtime
 * according to [AndroidRoleStore].
 * Never logs message content, sender identifiers, push tokens, or credentials.
 */
class MessagingService : FirebaseMessagingService() {

    override fun onCreate() {
        super.onCreate()
        AndroidInstanceConfigStore.ensureFirebaseInitialized(applicationContext)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        when (AndroidRoleStore(applicationContext).mode()) {
            AppMode.SENDER -> handleSenderWake()
            AppMode.RECEIVER -> handleReceiverWake()
            AppMode.BOTH -> {
                runCatching { handleSenderWake() }
                runCatching { handleReceiverWake() }
            }
            AppMode.UNCONFIGURED -> Unit
        }
    }

    private fun handleSenderWake() {
        val runtime = RelaySenderRuntime.getInstance(applicationContext)
        runtime.statusTracker.incrementFcmWake()
        if (runtime.reloadHealthCheck() != SenderPhase.READY) return
        val outcome = runtime.syncAndFlushNow(syncControlsFirst = true, flushOutbox = true)
        if (outcome.outboxDeferred > 0 && !outcome.protocolFailed) {
            RelaySenderFlushWorker.enqueueExpedited(applicationContext)
        }
    }

    private fun handleReceiverWake() {
        val runtime = ReceiverRuntime.getInstance(applicationContext)
        runtime.setOnCodeClearedListener {
            Notifications.cancelCodeNotification(applicationContext)
        }
        val phase = runtime.reloadHealthCheck()
        if (phase == RuntimePhase.READY || phase == RuntimePhase.BIOMETRIC_BLOCKED) {
            WindowForegroundService.syncServiceForOpenWindows(
                applicationContext,
                runtime.consentSnapshot()
            )
        }
        if (phase != RuntimePhase.READY) return

        val outcome = runtime.syncNow(fromPushWake = true)
        WindowForegroundService.syncServiceForOpenWindows(
            applicationContext,
            runtime.consentSnapshot()
        )
        if (outcome.deliveredOtp) {
            val newest = runtime.currentFeed().firstOrNull()
            val ttl = newest?.let { maxOf(1_000L, it.expiresAtMs - System.currentTimeMillis()) }
            Notifications.postGenericCodeNotification(applicationContext, newest, ttl)
        } else {
            runtime.feedModel().pruneExpired()
        }
        val needsRetry = outcome.syncResult.deferred > 0 ||
            runtime.hasPendingWindowSignals() ||
            outcome.errorCode in setOf(
                ReceiverErrorCode.RELAY_NETWORK_IO,
                ReceiverErrorCode.RELAY_HTTP_5XX,
                ReceiverErrorCode.RELAY_HTTP_429
            )
        if (needsRetry) {
            RelaySyncWorker.scheduleOneShotRetry(applicationContext)
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onNewToken(token: String) {
        handleTokenUpdate(token)
    }

    override fun onRegistered(token: String) {
        handleTokenUpdate(token)
    }

    private fun handleTokenUpdate(token: String) {
        Log.i("RelayFcm", "FCM onNewToken len=${token.length}")
        AndroidInstanceConfigStore.ensureFirebaseInitialized(applicationContext)
        val mode = AndroidRoleStore(applicationContext).mode()
        if (mode.includesSender()) {
            runCatching {
                val rt = RelaySenderRuntime.getInstance(applicationContext)
                if (!rt.registerPushToken(token)) {
                    RelaySenderFlushWorker.enqueueExpedited(applicationContext)
                }
            }
        }
        if (mode.includesReceiver()) {
            runCatching {
                val rt = ReceiverRuntime.getInstance(applicationContext)
                if (!rt.registerPushToken(token)) {
                    RelaySyncWorker.scheduleOneShotRetry(applicationContext)
                }
            }
        }
    }
}
