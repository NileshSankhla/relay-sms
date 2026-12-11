package `in`.relaysms.v2.sender

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import org.fossify.messages.R
import relay.ForwardingPauseReason
import relay.ReceiverErrorCode

private val RelayLightColors = lightColorScheme(
    primary = Color(0xFF1565C0),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFE3F2FD),
    onPrimaryContainer = Color(0xFF0D47A1),
    secondary = Color(0xFF00695C),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE0F2F1),
    onSecondaryContainer = Color(0xFF004D40),
    error = Color(0xFFB3261E),
    onError = Color.White,
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B)
)

@Composable
fun RelaySenderTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = RelayLightColors,
        content = content
    )
}

fun pauseReasonStringRes(reason: ForwardingPauseReason): Int = when (reason) {
    ForwardingPauseReason.NONE -> R.string.pause_none
    ForwardingPauseReason.DISABLED_BY_OWNER -> R.string.pause_disabled
    ForwardingPauseReason.NOT_ENROLLED -> R.string.pause_not_enrolled
    ForwardingPauseReason.NO_PAIRED_RECEIVER -> R.string.pause_no_peer
    ForwardingPauseReason.SMS_ROLE_LOST -> R.string.pause_role_lost
    ForwardingPauseReason.AUTOMATIC_TIME_OFF -> R.string.pause_auto_time
    ForwardingPauseReason.CLOCK_JUMP_DETECTED -> R.string.pause_clock_jump
    ForwardingPauseReason.KEY_MISSING_REPAIR -> R.string.pause_key_missing
    ForwardingPauseReason.STATE_CORRUPT_OR_ROLLBACK -> R.string.pause_state_corrupt
    ForwardingPauseReason.OUTBOX_CAP_REACHED -> R.string.pause_outbox_cap
    ForwardingPauseReason.RELAY_UNREACHABLE -> R.string.pause_relay_unreachable
    ForwardingPauseReason.RELAY_AUTH_ERROR -> R.string.pause_relay_auth
    ForwardingPauseReason.NO_ACTIVE_WINDOW -> R.string.pause_no_window
}

fun senderErrorStringRes(code: ReceiverErrorCode): Int = when (code) {
    ReceiverErrorCode.NONE -> R.string.err_none
    ReceiverErrorCode.KEY_MISSING,
    ReceiverErrorCode.KEY_INVALIDATED -> R.string.err_key_missing
    ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE -> R.string.err_rollback
    ReceiverErrorCode.CLOCK_OR_AUTOMATIC_TIME -> R.string.err_clock_auto
    ReceiverErrorCode.CLOCK_JUMP -> R.string.err_clock_jump
    ReceiverErrorCode.INVITE_INVALID_FORMAT -> R.string.err_invite
    ReceiverErrorCode.RELAY_HTTP_401 -> R.string.err_http_401
    ReceiverErrorCode.RELAY_HTTP_403 -> R.string.err_http_403
    ReceiverErrorCode.RELAY_HTTP_429 -> R.string.err_http_429
    ReceiverErrorCode.RELAY_HTTP_5XX -> R.string.err_http_5xx
    ReceiverErrorCode.RELAY_NETWORK_IO -> R.string.err_network
    ReceiverErrorCode.QR_INVALID -> R.string.err_qr_invalid
    ReceiverErrorCode.QR_WRONG_ORIGIN -> R.string.err_qr_origin
    ReceiverErrorCode.QR_WRONG_ROLE -> R.string.err_qr_role
    ReceiverErrorCode.QR_SELF_ID -> R.string.err_qr_self
    ReceiverErrorCode.PEER_RETIRED -> R.string.err_peer_retired
    ReceiverErrorCode.QR_STALE_OR_MISMATCH -> R.string.err_qr_stale
    ReceiverErrorCode.BIOMETRIC_STRONG_UNAVAILABLE,
    ReceiverErrorCode.BIOMETRIC_CANCELLED,
    ReceiverErrorCode.AUTH_REQUIRED,
    ReceiverErrorCode.SESSION_CAP_REACHED,
    ReceiverErrorCode.UNKNOWN_INTERNAL -> R.string.err_unknown
}
