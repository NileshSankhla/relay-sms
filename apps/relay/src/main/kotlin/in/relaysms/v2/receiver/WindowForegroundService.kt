package `in`.relaysms.v2.receiver

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.config.AppMode
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service maintaining a non-dismissible indicator while any receiver consent window
 * or Always-On grant is active:
 * - Polls every 15s while any Timed Window is open.
 * - Polls every 60s (alongside instant FCM wakes + WorkManager) while only Always On is active.
 * Declared with `android:foregroundServiceType="remoteMessaging"`.
 */
class WindowForegroundService : Service() {
    private val runtime: ReceiverRuntime by lazy {
        ReceiverRuntime.getInstance(applicationContext)
    }
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val lock = Any()
    private var pollTask: ScheduledFuture<*>? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Notifications.ensureChannels(this)
        if (AndroidRoleStore(applicationContext).mode() != AppMode.RECEIVER) {
            startForegroundCompat(1, false)
            stopSelfCleanly()
            return START_NOT_STICKY
        }
        if (intent?.action == Notifications.ACTION_CLOSE_ALL_WINDOWS) {
            startForegroundCompat(1, false)
            scheduler.execute {
                runtime.closeAllWindowsLocally()
                stopSelfCleanly()
            }
            return START_NOT_STICKY
        }

        val snap = runtime.consentSnapshot()
        if (!snap.isAnyWindowOpen) {
            startForegroundCompat(1, false)
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        val hasTimedOpen = snap.peers.any { it.isOpen && !it.isAlwaysOn }
        startForegroundCompat(snap.openCount, snap.isAlwaysOnActive)
        scheduleNextPoll(if (hasTimedOpen) TIMED_POLL_INTERVAL_SECONDS else ALWAYS_ON_POLL_INTERVAL_SECONDS)
        return START_STICKY
    }

    private fun startForegroundCompat(openCount: Int, isAlwaysOnActive: Boolean) {
        val notif = Notifications.buildWindowNotification(this, openCount, isAlwaysOnActive)
        startForeground(
            Notifications.NOTIF_ID_WINDOW,
            notif,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        )
        running.set(true)
        lastAlwaysOnFlag.set(isAlwaysOnActive)
    }

    private fun scheduleNextPoll(delaySeconds: Long) {
        synchronized(lock) {
            pollTask?.cancel(false)
            pollTask = scheduler.schedule(
                {
                    runCatching {
                        if (AndroidRoleStore(applicationContext).mode() != AppMode.RECEIVER) {
                            stopSelfCleanly()
                            return@runCatching
                        }
                        val count = pollCount.incrementAndGet()
                        val outcome = runtime.syncNow(fromPushWake = false)
                        Log.i(TAG, "WFS_POLL_TICK count=$count open=${outcome.openWindowsCount}")
                        if (outcome.deliveredOtp) {
                            val newest = runtime.currentFeed().firstOrNull()
                            val ttl = newest?.let { maxOf(1_000L, it.expiresAtMs - System.currentTimeMillis()) }
                            Notifications.postGenericCodeNotification(applicationContext, ttl)
                        } else {
                            runtime.feedModel().pruneExpired()
                        }
                        val snap = runtime.consentSnapshot()
                        if (!snap.isAnyWindowOpen) {
                            stopSelfCleanly()
                        } else {
                            lastAlwaysOnFlag.set(snap.isAlwaysOnActive)
                            getSystemService(NotificationManager::class.java)?.notify(
                                Notifications.NOTIF_ID_WINDOW,
                                Notifications.buildWindowNotification(
                                    applicationContext,
                                    snap.openCount,
                                    snap.isAlwaysOnActive
                                )
                            )
                            val hasTimedOpen = snap.peers.any { it.isOpen && !it.isAlwaysOn }
                            scheduleNextPoll(
                                if (hasTimedOpen) TIMED_POLL_INTERVAL_SECONDS
                                else ALWAYS_ON_POLL_INTERVAL_SECONDS
                            )
                        }
                    }
                },
                delaySeconds,
                TimeUnit.SECONDS
            )
        }
    }

    private fun stopSelfCleanly() {
        synchronized(lock) {
            running.set(false)
            pollTask?.cancel(false)
            pollTask = null
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        synchronized(lock) {
            running.set(false)
            pollTask?.cancel(true)
            pollTask = null
        }
        scheduler.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "RelayWindowFGS"
        const val TIMED_POLL_INTERVAL_SECONDS = 15L
        const val ALWAYS_ON_POLL_INTERVAL_SECONDS = 60L
        private val running = AtomicBoolean(false)
        private val lastAlwaysOnFlag = AtomicBoolean(false)
        private val pollCount = AtomicInteger(0)

        fun isRunning(): Boolean = running.get()

        fun pollTickCount(): Int = pollCount.get()

        fun syncServiceForOpenWindows(
            context: Context,
            openWindowsCount: Int,
            isAlwaysOnActive: Boolean = false
        ) {
            if (AndroidRoleStore(context).mode() != AppMode.RECEIVER || openWindowsCount <= 0) {
                runCatching { context.stopService(Intent(context, WindowForegroundService::class.java)) }
                return
            }
            if (!running.get() || lastAlwaysOnFlag.get() != isAlwaysOnActive) {
                runCatching {
                    context.startForegroundService(Intent(context, WindowForegroundService::class.java))
                }
            }
        }
    }
}
