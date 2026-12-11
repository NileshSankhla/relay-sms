package `in`.relaysms.v2.sender

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/**
 * Data-only FCM wake handler on Sender so window open/extend/close and peer_revoked
 * records reach the phone promptly. Never logs tokens, credentials, or message metadata.
 */
class SenderMessagingService : FirebaseMessagingService() {

    override fun onCreate() {
        super.onCreate()
        RelaySenderRuntime.getInstance(applicationContext).ensureFirebaseInitialized()
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val runtime = RelaySenderRuntime.getInstance(applicationContext)
        runtime.statusTracker.incrementFcmWake()
        if (runtime.reloadHealthCheck() != SenderPhase.READY) return
        val outcome = runtime.syncAndFlushNow(syncControlsFirst = true, flushOutbox = true)
        if (outcome.outboxDeferred > 0 && !outcome.protocolFailed) {
            RelaySenderFlushWorker.enqueueExpedited(applicationContext)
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
        android.util.Log.i("RelaySenderFcm", "FCM onNewToken len=${token.length}")
        val runtime = RelaySenderRuntime.getInstance(applicationContext)
        runtime.ensureFirebaseInitialized()
        if (!runtime.registerPushToken(token)) {
            RelaySenderFlushWorker.enqueueExpedited(applicationContext)
        }
    }
}
