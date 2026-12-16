package `in`.relaysms.v2.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import `in`.relaysms.v2.R
import relay.ForwardingPauseReason
import relay.ReceiverErrorCode

private val LightColorScheme = lightColorScheme(
    primary = Color(0xFF124E78),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD3E7F9),
    onPrimaryContainer = Color(0xFF072B47),
    secondary = Color(0xFF0D7A67),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCBF3EA),
    onSecondaryContainer = Color(0xFF05382E),
    tertiary = Color(0xFF8C4A00),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFE0B2),
    onTertiaryContainer = Color(0xFF472300),
    background = Color(0xFFF6F8FA),
    onBackground = Color(0xFF121820),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF121820),
    surfaceVariant = Color(0xFFE9EEF4),
    onSurfaceVariant = Color(0xFF475569),
    outline = Color(0xFFCBD5E1),
    error = Color(0xFFB3261E),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFCE8E6),
    onErrorContainer = Color(0xFF5F110B)
)

private val DarkColorScheme = darkColorScheme(
    primary = Color(0xFF82C4F8),
    onPrimary = Color(0xFF04263D),
    primaryContainer = Color(0xFF0F3B5C),
    onPrimaryContainer = Color(0xFFD3E7F9),
    secondary = Color(0xFF5FD4BE),
    onSecondary = Color(0xFF00382E),
    secondaryContainer = Color(0xFF094E41),
    onSecondaryContainer = Color(0xFFCBF3EA),
    tertiary = Color(0xFFFFB74D),
    onTertiary = Color(0xFF3E2000),
    tertiaryContainer = Color(0xFF5C3200),
    onTertiaryContainer = Color(0xFFFFE0B2),
    background = Color(0xFF0D1117),
    onBackground = Color(0xFFE6EDF3),
    surface = Color(0xFF151B23),
    onSurface = Color(0xFFE6EDF3),
    surfaceVariant = Color(0xFF1F2833),
    onSurfaceVariant = Color(0xFF9FB0C3),
    outline = Color(0xFF324152),
    error = Color(0xFFF28B82),
    onError = Color(0xFF560D08),
    errorContainer = Color(0xFF70140E),
    onErrorContainer = Color(0xFFFCDAD7)
)

private val RelayTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 30.sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 23.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp
    )
)

@Composable
fun RelayTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme,
        typography = RelayTypography,
        content = content
    )
}

@Composable
fun ResetRoleConfirmDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.reset_switch_role_title)) },
        text = { Text(stringResource(R.string.reset_switch_role_body)) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
            ) {
                Text(stringResource(R.string.reset_switch_role_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    )
}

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

@Composable
fun pauseReasonText(reason: ForwardingPauseReason): String = stringResource(
    when (reason) {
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
)

@Composable
fun errorCodeText(code: ReceiverErrorCode): String = stringResource(
    when (code) {
        ReceiverErrorCode.NONE -> R.string.err_none
        ReceiverErrorCode.BIOMETRIC_STRONG_UNAVAILABLE -> R.string.err_biometric_unavailable
        ReceiverErrorCode.BIOMETRIC_CANCELLED -> R.string.err_biometric_cancelled
        ReceiverErrorCode.KEY_INVALIDATED -> R.string.err_key_invalidated
        ReceiverErrorCode.KEY_MISSING -> R.string.err_key_missing
        ReceiverErrorCode.ROLLBACK_OR_CORRUPT_STATE -> R.string.err_rollback
        ReceiverErrorCode.AUTH_REQUIRED -> R.string.err_auth_required
        ReceiverErrorCode.CLOCK_OR_AUTOMATIC_TIME -> R.string.err_clock_auto
        ReceiverErrorCode.CLOCK_JUMP -> R.string.err_clock_jump
        ReceiverErrorCode.INVITE_INVALID_FORMAT -> R.string.err_invite_format
        ReceiverErrorCode.RELAY_HTTP_401 -> R.string.err_http_401
        ReceiverErrorCode.RELAY_HTTP_403 -> R.string.err_http_403
        ReceiverErrorCode.RELAY_HTTP_429 -> R.string.err_http_429
        ReceiverErrorCode.RELAY_HTTP_5XX -> R.string.err_http_5xx
        ReceiverErrorCode.RELAY_NETWORK_IO -> R.string.err_network_io
        ReceiverErrorCode.QR_INVALID -> R.string.err_qr_invalid
        ReceiverErrorCode.QR_WRONG_ORIGIN -> R.string.err_qr_origin
        ReceiverErrorCode.QR_WRONG_ROLE -> R.string.err_qr_role
        ReceiverErrorCode.QR_SELF_ID -> R.string.err_qr_self
        ReceiverErrorCode.PEER_RETIRED -> R.string.err_peer_retired
        ReceiverErrorCode.QR_STALE_OR_MISMATCH -> R.string.err_qr_mismatch
        ReceiverErrorCode.SESSION_CAP_REACHED -> R.string.err_session_cap
        ReceiverErrorCode.UNKNOWN_INTERNAL -> R.string.err_unknown
    }
)
