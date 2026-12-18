package `in`.relaysms.v2.ui

import android.content.Context
import `in`.relaysms.v2.config.AndroidInstanceConfigStore
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.receiver.Notifications
import `in`.relaysms.v2.receiver.ReceiverRuntime
import `in`.relaysms.v2.receiver.RuntimePhase
import `in`.relaysms.v2.receiver.WindowForegroundService
import `in`.relaysms.v2.sender.RelaySenderRuntime
import org.fossify.commons.extensions.baseConfig
import org.fossify.commons.helpers.SIDELOADING_FALSE

/**
 * Initializes Relay SMS background runtimes, notification channels, and Firebase options
 * cleanly from `org.fossify.messages.App.onCreate`.
 */
object RelayRuntimeBootstrap {
    fun initialize(context: Context) {
        val appContext = context.applicationContext ?: context
        appContext.baseConfig.appSideloadingStatus = SIDELOADING_FALSE
        Notifications.ensureChannels(appContext)
        AndroidInstanceConfigStore.ensureFirebaseInitialized(appContext)

        val mode = AndroidRoleStore(appContext).mode()
        if (mode.includesSender()) {
            RelaySenderRuntime.initializeApp(appContext)
        }
        if (mode.includesReceiver()) {
            val runtime = ReceiverRuntime.getInstance(appContext)
            runtime.ensureFirebaseInitialized()
            runtime.setOnCodeClearedListener {
                Notifications.cancelCodeNotification(appContext)
            }
            val phase = runtime.reloadHealthCheck()
            if (phase == RuntimePhase.READY) {
                runtime.clearFeedIfNoOpenWindows()
            }
            if (runtime.currentFeed().isEmpty()) {
                Notifications.cancelCodeNotification(appContext)
            }
            if (phase == RuntimePhase.READY || phase == RuntimePhase.BIOMETRIC_BLOCKED) {
                WindowForegroundService.syncServiceForOpenWindows(appContext, runtime.consentSnapshot())
            }
        } else {
            WindowForegroundService.syncServiceForOpenWindows(
                appContext,
                openWindowsCount = 0,
                hasTimedOpen = false,
                isAlwaysOnActive = false
            )
            Notifications.cancelCodeNotification(appContext)
        }
    }
}
