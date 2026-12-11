package `in`.relaysms.v2.receiver

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service maintaining a non-dismissible indicator while any receiver consent window
 * is open and polling the relay every 15 seconds (R3/R4) so a missed push cannot drop an OTP.
 * Declared with `android:foregroundServiceType="remoteMessaging"`.
 */
class WindowForegroundService : Service() {
    private val runtime: ReceiverRuntime by lazy {
        ReceiverRuntime.getInstance(applicationContext)
    }
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private var pollTask: ScheduledFuture<*>? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Notifications.ensureChannels(this)
        if (intent?.action == Notifications.ACTION_CLOSE_ALL_WINDOWS) {
            startForegroundCompat(1)
            scheduler.execute {
                runtime.closeAllWindowsLocally()
                stopSelfCleanly()
            }
            return START_NOT_STICKY
        }

        val openCount = runtime.consentSnapshot().openCount
        if (openCount <= 0) {
            // Android 14+ requires startForeground() before stopSelf() if started via startForegroundService().
            startForegroundCompat(1)
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        startForegroundCompat(openCount)
        ensurePollingLoopStarted()
        return START_STICKY
    }

    private fun startForegroundCompat(openCount: Int) {
        val notif = Notifications.buildWindowNotification(this, openCount)
        startForeground(
            Notifications.NOTIF_ID_WINDOW,
            notif,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        )
        running.set(true)
    }

    private fun ensurePollingLoopStarted() {
        if (pollTask != null) return
        pollTask = scheduler.scheduleWithFixedDelay(
            {
                runCatching {
                    val count = pollCount.incrementAndGet()
                    val outcome = runtime.syncNow(fromPushWake = false)
                    Log.i(TAG, "WFS_POLL_TICK count=$count open=${outcome.openWindowsCount}")
                    if (outcome.deliveredOtp) {
                        Notifications.postGenericCodeNotification(
                            applicationContext,
                            runtime.otpModel().unviewedRemainingMs()
                        )
                    } else {
                        runtime.otpModel().pruneExpired()
                    }
                    val openCount = runtime.consentSnapshot().openCount
                    if (openCount <= 0) {
                        stopSelfCleanly()
                    } else {
                        getSystemService(NotificationManager::class.java)?.notify(
                            Notifications.NOTIF_ID_WINDOW,
                            Notifications.buildWindowNotification(applicationContext, openCount)
                        )
                    }
                }
            },
            POLL_INTERVAL_SECONDS,
            POLL_INTERVAL_SECONDS,
            TimeUnit.SECONDS
        )
    }

    private fun stopSelfCleanly() {
        running.set(false)
        pollTask?.cancel(false)
        pollTask = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        running.set(false)
        pollTask?.cancel(true)
        scheduler.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RelayWindowFGS"
        const val POLL_INTERVAL_SECONDS = 15L
        private val running = AtomicBoolean(false)
        private val pollCount = AtomicInteger(0)

        fun isRunning(): Boolean = running.get()

        fun pollTickCount(): Int = pollCount.get()

        fun syncServiceForOpenWindows(context: Context, openWindowsCount: Int) {
            if (openWindowsCount > 0) {
                if (!running.get()) {
                    runCatching {
                        context.startForegroundService(Intent(context, WindowForegroundService::class.java))
                    }
                }
            } else {
                context.stopService(Intent(context, WindowForegroundService::class.java))
            }
        }
    }
}
