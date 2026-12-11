package `in`.relaysms.v2.receiver

import android.app.Application

/**
 * Receiver application entry point (FIX-2 / FIX-3).
 * Restores the persistent open-window foreground indicator/poller on cold start when the durable
 * ledger holds an active grant, and ensures stale unviewed notifications are cleared cleanly.
 */
class ReceiverApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifications.ensureChannels(this)
        val runtime = ReceiverRuntime.getInstance(this)
        runtime.ensureFirebaseInitialized()
        runtime.setOnCodeClearedListener {
            Notifications.cancelCodeNotification(applicationContext)
        }
        if (!runtime.otpModel().hasPendingOrVisible()) {
            Notifications.cancelCodeNotification(this)
        }
        val phase = runtime.reloadHealthCheck()
        if (phase == RuntimePhase.READY || phase == RuntimePhase.BIOMETRIC_BLOCKED) {
            val openCount = runtime.consentSnapshot().openCount
            WindowForegroundService.syncServiceForOpenWindows(this, openCount)
        }
    }
}
