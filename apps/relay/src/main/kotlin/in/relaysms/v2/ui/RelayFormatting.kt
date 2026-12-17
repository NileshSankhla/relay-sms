package `in`.relaysms.v2.ui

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
