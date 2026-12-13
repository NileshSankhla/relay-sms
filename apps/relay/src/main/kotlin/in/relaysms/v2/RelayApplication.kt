package `in`.relaysms.v2

import android.app.Application
import `in`.relaysms.v2.config.AndroidInstanceConfigStore
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.config.AppMode
import `in`.relaysms.v2.receiver.Notifications
import `in`.relaysms.v2.receiver.ReceiverRuntime
import `in`.relaysms.v2.receiver.RuntimePhase
import `in`.relaysms.v2.receiver.WindowForegroundService
import `in`.relaysms.v2.sender.RelaySenderRuntime

/**
 * Unified Relay SMS Application entry point.
 * Pure Jetpack Compose + Android-core runtime initialization routed cleanly by [AndroidRoleStore].
 */
class RelayApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Notifications.ensureChannels(this)
        AndroidInstanceConfigStore.ensureFirebaseInitialized(this)

        when (AndroidRoleStore(this).mode()) {
            AppMode.SENDER -> {
                RelaySenderRuntime.initializeApp(this)
            }
            AppMode.RECEIVER -> {
                val runtime = ReceiverRuntime.getInstance(this)
                runtime.ensureFirebaseInitialized()
                runtime.setOnCodeClearedListener {
                    Notifications.cancelCodeNotification(applicationContext)
                }
                if (runtime.currentFeed().isEmpty()) {
                    Notifications.cancelCodeNotification(this)
                }
                val phase = runtime.reloadHealthCheck()
                if (phase == RuntimePhase.READY || phase == RuntimePhase.BIOMETRIC_BLOCKED) {
                    val consent = runtime.consentSnapshot()
                    WindowForegroundService.syncServiceForOpenWindows(
                        this,
                        consent.openCount,
                        consent.isAlwaysOnActive
                    )
                }
            }
            AppMode.UNCONFIGURED -> {
                WindowForegroundService.syncServiceForOpenWindows(this, 0, false)
                Notifications.cancelCodeNotification(this)
            }
        }
    }
}
