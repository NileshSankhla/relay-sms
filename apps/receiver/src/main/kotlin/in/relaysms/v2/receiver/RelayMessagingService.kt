package `in`.relaysms.v2.receiver

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import relay.ReceiverErrorCode

/**
 * Data-only FCM wake handler (R4).
 * Never logs message fields, sender identifiers, push tokens, or credentials.
 */
class RelayMessagingService : FirebaseMessagingService() {

    override fun onCreate() {
        super.onCreate()
        ReceiverRuntime.getInstance(applicationContext).ensureFirebaseInitialized()
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val runtime = ReceiverRuntime.getInstance(applicationContext)
        runtime.setOnCodeClearedListener {
            Notifications.cancelCodeNotification(applicationContext)
        }
        val phase = runtime.reloadHealthCheck()
        // FIX-3: restore non-dismissible window indicator & 15s poll on every FCM wake whenever
        // the durable ledger has an open window and the service is not running (e.g. process death).
        if (phase == RuntimePhase.READY || phase == RuntimePhase.BIOMETRIC_BLOCKED) {
            WindowForegroundService.syncServiceForOpenWindows(
                applicationContext,
                runtime.consentSnapshot().openCount
            )
        }
        if (phase != RuntimePhase.READY) return

        val outcome = runtime.syncNow(fromPushWake = true)
        WindowForegroundService.syncServiceForOpenWindows(
            applicationContext,
            outcome.openWindowsCount
        )
        if (outcome.deliveredOtp) {
            Notifications.postGenericCodeNotification(
                applicationContext,
                runtime.otpModel().unviewedRemainingMs()
            )
        } else {
            runtime.otpModel().pruneExpired()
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
        android.util.Log.i("RelayFcm", "FCM onNewToken len=${token.length}")
        val runtime = ReceiverRuntime.getInstance(applicationContext)
        runtime.ensureFirebaseInitialized()
        val ok = runtime.registerPushToken(token)
        if (!ok) {
            RelaySyncWorker.scheduleOneShotRetry(applicationContext)
        }
    }
}
