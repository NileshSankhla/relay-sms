package `in`.relaysms.v2.receiver

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import `in`.relaysms.v2.config.AndroidRoleStore
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import relay.ConsentUiSnapshot

internal data class WindowServiceSyncState(
    val running: Boolean = false,
    val openWindowsCount: Int = 0,
    val hasTimedOpen: Boolean = false,
    val isAlwaysOnActive: Boolean = false
)

internal object WindowServicePolicy {
    fun hasTimedOpenWindow(snapshot: ConsentUiSnapshot): Boolean =
        snapshot.peers.any { it.isOpen && !it.isAlwaysOn }

    fun pollIntervalSeconds(hasTimedOpen: Boolean): Long =
        if (hasTimedOpen) WindowForegroundService.TIMED_POLL_INTERVAL_SECONDS
        else WindowForegroundService.ALWAYS_ON_POLL_INTERVAL_SECONDS

    fun shouldStartOrUpdate(
        current: WindowServiceSyncState,
        openWindowsCount: Int,
        hasTimedOpen: Boolean,
        isAlwaysOnActive: Boolean
    ): Boolean {
        if (openWindowsCount <= 0) return false
        return !current.running ||
            current.openWindowsCount != openWindowsCount ||
            current.hasTimedOpen != hasTimedOpen ||
            current.isAlwaysOnActive != isAlwaysOnActive
    }
}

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
        if (!AndroidRoleStore(applicationContext).mode().includesReceiver()) {
            startForegroundCompat(1, hasTimedOpen = false, isAlwaysOnActive = false)
            stopSelfCleanly()
            return START_NOT_STICKY
        }
        if (intent?.action == Notifications.ACTION_CLOSE_ALL_WINDOWS) {
            startForegroundCompat(1, hasTimedOpen = false, isAlwaysOnActive = false)
            scheduler.execute {
                runtime.setOnCodeClearedListener {
                    Notifications.cancelCodeNotification(applicationContext)
                }
                runtime.closeAllWindowsLocally()
                Notifications.cancelCodeNotification(applicationContext)
                stopSelfCleanly()
            }
            return START_NOT_STICKY
        }

        val snap = runtime.consentSnapshot()
        if (!snap.isAnyWindowOpen) {
            startForegroundCompat(1, hasTimedOpen = false, isAlwaysOnActive = false)
            stopSelfCleanly()
            return START_NOT_STICKY
        }

        val hasTimedOpen = WindowServicePolicy.hasTimedOpenWindow(snap)
        startForegroundCompat(snap.openCount, hasTimedOpen, snap.isAlwaysOnActive)
        scheduleNextPoll(WindowServicePolicy.pollIntervalSeconds(hasTimedOpen))
        return START_STICKY
    }

    private fun startForegroundCompat(openCount: Int, hasTimedOpen: Boolean, isAlwaysOnActive: Boolean) {
        val notif = Notifications.buildWindowNotification(this, openCount, isAlwaysOnActive, hasTimedOpen)
        startForeground(
            Notifications.NOTIF_ID_WINDOW,
            notif,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        )
        syncState.set(
            WindowServiceSyncState(
                running = true,
                openWindowsCount = openCount,
                hasTimedOpen = hasTimedOpen,
                isAlwaysOnActive = isAlwaysOnActive
            )
        )
    }

    private fun scheduleNextPoll(delaySeconds: Long) {
        synchronized(lock) {
            pollTask?.cancel(false)
            pollTask = scheduler.schedule(
                {
                    runCatching {
                        if (!AndroidRoleStore(applicationContext).mode().includesReceiver()) {
                            stopSelfCleanly()
                            return@runCatching
                        }
                        val count = pollCount.incrementAndGet()
                        val outcome = runtime.syncNow(fromPushWake = false)
                        Log.i(TAG, "WFS_POLL_TICK count=$count open=${outcome.openWindowsCount}")
                        if (outcome.deliveredOtp) {
                            val newest = runtime.currentFeed().firstOrNull()
                            val ttl = newest?.let { maxOf(1_000L, it.expiresAtMs - System.currentTimeMillis()) }
                            Notifications.postGenericCodeNotification(applicationContext, newest, ttl)
                        } else {
                            runtime.feedModel().pruneExpired()
                        }
                        val snap = runtime.consentSnapshot()
                        if (!snap.isAnyWindowOpen) {
                            stopSelfCleanly()
                        } else {
                            val hasTimedOpen = WindowServicePolicy.hasTimedOpenWindow(snap)
                            syncState.set(
                                WindowServiceSyncState(
                                    running = true,
                                    openWindowsCount = snap.openCount,
                                    hasTimedOpen = hasTimedOpen,
                                    isAlwaysOnActive = snap.isAlwaysOnActive
                                )
                            )
                            getSystemService(NotificationManager::class.java)?.notify(
                                Notifications.NOTIF_ID_WINDOW,
                                Notifications.buildWindowNotification(
                                    applicationContext,
                                    snap.openCount,
                                    snap.isAlwaysOnActive,
                                    hasTimedOpen
                                )
                            )
                            scheduleNextPoll(WindowServicePolicy.pollIntervalSeconds(hasTimedOpen))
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
            syncState.set(WindowServiceSyncState())
            pollTask?.cancel(false)
            pollTask = null
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        synchronized(lock) {
            syncState.set(WindowServiceSyncState())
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
        private val syncState = AtomicReference(WindowServiceSyncState())
        private val pollCount = AtomicInteger(0)

        fun isRunning(): Boolean = syncState.get().running

        fun pollTickCount(): Int = pollCount.get()

        fun syncServiceForOpenWindows(context: Context, snapshot: ConsentUiSnapshot) {
            syncServiceForOpenWindows(
                context = context,
                openWindowsCount = snapshot.openCount,
                hasTimedOpen = WindowServicePolicy.hasTimedOpenWindow(snapshot),
                isAlwaysOnActive = snapshot.isAlwaysOnActive
            )
        }

        fun syncServiceForOpenWindows(
            context: Context,
            openWindowsCount: Int,
            hasTimedOpen: Boolean = false,
            isAlwaysOnActive: Boolean = false
        ) {
            if (!AndroidRoleStore(context).mode().includesReceiver() || openWindowsCount <= 0) {
                syncState.set(WindowServiceSyncState())
                runCatching { context.stopService(Intent(context, WindowForegroundService::class.java)) }
                return
            }
            val current = syncState.get()
            if (WindowServicePolicy.shouldStartOrUpdate(current, openWindowsCount, hasTimedOpen, isAlwaysOnActive)) {
                runCatching {
                    context.startForegroundService(Intent(context, WindowForegroundService::class.java))
                }
            }
        }
    }
}
