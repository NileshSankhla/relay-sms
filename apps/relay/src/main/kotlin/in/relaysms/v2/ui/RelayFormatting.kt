package `in`.relaysms.v2.ui

import android.content.Context
import android.content.res.ColorStateList
import android.text.format.DateFormat
import android.view.View
import android.widget.ImageView
import com.google.android.material.button.MaterialButton
import java.util.Date
import org.fossify.commons.extensions.adjustAlpha
import org.fossify.commons.extensions.applyColorFilter
import org.fossify.commons.extensions.getContrastColor
import org.fossify.messages.R
import relay.ReceiverErrorCode

/**
 * Formats a remaining duration in milliseconds as `Xh XXm` when >= 1 hour, otherwise `MM:SS`.
 */
fun formatRemainingDuration(remainingMs: Long): String {
    val totalSec = maxOf(0L, remainingMs / 1000L)
    val hours = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return when {
        hours > 0L -> "%dh %02dm".format(hours, mins)
        else -> "%02d:%02d".format(mins, secs)
    }
}

internal fun formatRelayedTime(context: Context, timestampMs: Long): String =
    DateFormat.getTimeFormat(context).format(Date(timestampMs))

internal fun formatRelayError(context: Context, code: ReceiverErrorCode): String = when (code) {
    ReceiverErrorCode.NONE -> ""
    ReceiverErrorCode.BIOMETRIC_STRONG_UNAVAILABLE -> context.getString(R.string.relay_err_biometric_unavailable)
    ReceiverErrorCode.BIOMETRIC_CANCELLED -> context.getString(R.string.relay_err_biometric_cancelled)
    ReceiverErrorCode.KEY_INVALIDATED -> context.getString(R.string.relay_err_key_invalidated)
    ReceiverErrorCode.KEY_MISSING -> context.getString(R.string.relay_err_key_missing)
    ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE -> context.getString(R.string.relay_err_rollback)
    ReceiverErrorCode.AUTH_REQUIRED -> context.getString(R.string.relay_err_auth_required)
    ReceiverErrorCode.CLOCK_OR_AUTOMATIC_TIME,
    ReceiverErrorCode.CLOCK_JUMP -> context.getString(R.string.relay_err_clock)
    ReceiverErrorCode.INVITE_INVALID_FORMAT -> context.getString(R.string.relay_err_invite)
    ReceiverErrorCode.RELAY_HTTP_401,
    ReceiverErrorCode.RELAY_HTTP_403 -> context.getString(R.string.relay_err_http_auth)
    ReceiverErrorCode.RELAY_HTTP_429 -> context.getString(R.string.relay_err_rate_limit)
    ReceiverErrorCode.RELAY_HTTP_5XX -> context.getString(R.string.relay_err_server)
    ReceiverErrorCode.RELAY_NETWORK_IO -> context.getString(R.string.relay_err_network)
    ReceiverErrorCode.QR_INVALID -> context.getString(R.string.relay_err_qr_invalid)
    ReceiverErrorCode.QR_WRONG_ORIGIN -> context.getString(R.string.relay_err_qr_origin)
    ReceiverErrorCode.QR_WRONG_ROLE -> context.getString(R.string.relay_err_qr_role)
    ReceiverErrorCode.QR_SELF_ID -> context.getString(R.string.relay_err_qr_self)
    ReceiverErrorCode.PEER_RETIRED -> context.getString(R.string.relay_err_peer_retired)
    ReceiverErrorCode.QR_STALE_OR_MISMATCH -> context.getString(R.string.relay_err_qr_stale)
    ReceiverErrorCode.SESSION_CAP_REACHED -> context.getString(R.string.relay_err_session_cap)
    ReceiverErrorCode.UNKNOWN_INTERNAL -> context.getString(R.string.relay_err_unknown, code.name)
}

internal fun MaterialButton.applyFossifyPrimaryStyle(primaryColor: Int) {
    backgroundTintList = ColorStateList.valueOf(primaryColor)
    val fg = primaryColor.getContrastColor()
    setTextColor(fg)
    iconTint = ColorStateList.valueOf(fg)
}

internal fun MaterialButton.applyFossifyOutlinedStyle(primaryColor: Int) {
    strokeColor = ColorStateList.valueOf(primaryColor)
    setTextColor(primaryColor)
    iconTint = ColorStateList.valueOf(primaryColor)
}

internal fun View.applyFossifyCardBorder(textColor: Int) {
    background?.mutate()?.let { bg ->
        if (bg is android.graphics.drawable.GradientDrawable) {
            bg.setStroke(
                (resources.displayMetrics.density * 1f).toInt().coerceAtLeast(1),
                textColor.adjustAlpha(0.18f)
            )
        }
    }
}

internal fun ImageView.applyFossifyIconTint(color: Int) {
    drawable?.mutate()?.applyColorFilter(color)
}
