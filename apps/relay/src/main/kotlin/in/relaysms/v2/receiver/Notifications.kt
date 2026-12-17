package `in`.relaysms.v2.receiver

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.ui.RelaySectionActivity
import org.fossify.messages.R

object Notifications {
    const val CHANNEL_WINDOW = "relaysms_consent_window"
    const val CHANNEL_CODE = "relaysms_code_ready"
    const val NOTIF_ID_WINDOW = 2001
    const val NOTIF_ID_CODE = 2002

    const val EXTRA_OPEN_TAB = "extra_open_tab"
    const val TAB_FEED = "feed"
    const val ACTION_CLOSE_ALL_WINDOWS = "in.relaysms.v2.receiver.ACTION_CLOSE_ALL_WINDOWS"

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val windowChannel = NotificationChannel(
            CHANNEL_WINDOW,
            context.getString(R.string.channel_window_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.channel_window_desc)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
            setShowBadge(false)
        }
        val codeChannel = NotificationChannel(
            CHANNEL_CODE,
            context.getString(R.string.channel_code_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.channel_code_desc)
            lockscreenVisibility = Notification.VISIBILITY_SECRET
            setShowBadge(true)
        }
        nm.createNotificationChannel(windowChannel)
        nm.createNotificationChannel(codeChannel)
    }

    fun buildWindowNotification(
        context: Context,
        openWindowsCount: Int,
        isAlwaysOnActive: Boolean = false,
        hasTimedOpen: Boolean = false
    ): Notification {
        ensureChannels(context)
        val launchIntent = Intent(context, RelaySectionActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            context,
            101,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val closeIntent = Intent(context, WindowForegroundService::class.java).apply {
            action = ACTION_CLOSE_ALL_WINDOWS
        }
        val closePi = PendingIntent.getService(
            context,
            102,
            closeIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val title = context.getString(
            if (isAlwaysOnActive) R.string.notif_window_title_always_on
            else R.string.notif_window_title_timed
        )
        val body = if (isAlwaysOnActive && !hasTimedOpen) {
            context.getString(R.string.notif_window_always_on_body)
        } else {
            context.resources.getQuantityString(R.plurals.notif_window_body, openWindowsCount, openWindowsCount)
        }
        return NotificationCompat.Builder(context, CHANNEL_WINDOW)
            .setSmallIcon(R.drawable.ic_relay_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(contentPi)
            .addAction(0, context.getString(R.string.notif_window_close_action), closePi)
            .build()
    }

    /** Generic alert carrying ZERO message content, sender label, or address; hidden from lock screen. */
    fun postGenericCodeNotification(context: Context, timeoutAfterMs: Long? = null) {
        if (!AndroidRoleStore(context).mode().includesReceiver()) return
        if (timeoutAfterMs != null && timeoutAfterMs <= 0L) {
            cancelCodeNotification(context)
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        ensureChannels(context)
        val launchIntent = Intent(context, RelaySectionActivity::class.java).apply {
            putExtra(EXTRA_OPEN_TAB, TAB_FEED)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            103,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = NotificationCompat.Builder(context, CHANNEL_CODE)
            .setSmallIcon(R.drawable.ic_relay_notification)
            .setContentTitle(context.getString(R.string.notif_code_title))
            .setContentText(context.getString(R.string.notif_code_body))
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentIntent(pi)
        if (timeoutAfterMs != null) {
            builder.setTimeoutAfter(timeoutAfterMs)
        }
        context.getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID_CODE, builder.build())
    }

    fun cancelCodeNotification(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID_CODE)
    }
}
