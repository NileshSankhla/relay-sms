package `in`.relaysms.v2.sender

import android.content.Context
import android.content.SharedPreferences

data class ForwardingSettingsSnapshot(
    val forwardingEnabled: Boolean,
    val enabledWatermarkMs: Long,
    val simScopeSubId: Int?,
    val allSmsNoticeAccepted: Boolean,
    val rcsDisabledConfirmed: Boolean,
    val lastForwardedAtMs: Long,
    val hookAttemptCount: Long,
    val hookFailureCount: Long,
    val disabledReceivers: Set<String> = emptySet()
)

internal fun filterEnabledReceivers(
    readyIds: List<String>,
    disabledReceivers: Set<String>
): List<String> = readyIds.filter { it !in disabledReceivers }

internal fun resolveEligibleReadyReceivers(
    totalPairedCount: Int,
    readyIds: List<String>,
    disabledReceivers: Set<String>
): List<String> = if (totalPairedCount <= 1) readyIds else filterEnabledReceivers(readyIds, disabledReceivers)

/**
 * Local-only owner preferences for SMS forwarding.
 * Never synced to the relay and never stores SMS content, phone numbers, keys, or tokens.
 */
class RelayForwardingSettings(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun snapshot(): ForwardingSettingsSnapshot = ForwardingSettingsSnapshot(
        forwardingEnabled = prefs.getBoolean(KEY_FORWARDING_ENABLED, false),
        enabledWatermarkMs = prefs.getLong(KEY_ENABLED_WATERMARK_MS, 0L),
        simScopeSubId = prefs.getInt(KEY_SIM_SCOPE_SUB_ID, SIM_ALL).let { if (it < 0) null else it },
        allSmsNoticeAccepted = prefs.getBoolean(KEY_ALL_SMS_NOTICE_ACCEPTED, false),
        rcsDisabledConfirmed = prefs.getBoolean(KEY_RCS_DISABLED_CONFIRMED, false),
        lastForwardedAtMs = prefs.getLong(KEY_LAST_FORWARDED_MS, 0L),
        hookAttemptCount = prefs.getLong(KEY_HOOK_ATTEMPTS, 0L),
        hookFailureCount = prefs.getLong(KEY_HOOK_FAILURES, 0L),
        disabledReceivers = disabledReceivers()
    )

    fun isForwardingEnabled(): Boolean = prefs.getBoolean(KEY_FORWARDING_ENABLED, false)

    fun setForwardingEnabled(enabled: Boolean, nowMs: Long = System.currentTimeMillis()) {
        val editor = prefs.edit().putBoolean(KEY_FORWARDING_ENABLED, enabled)
        if (enabled) {
            // Bump watermark so existing inbox SMS can never be forwarded when forwarding turns on.
            val prev = prefs.getLong(KEY_ENABLED_WATERMARK_MS, 0L)
            editor.putLong(KEY_ENABLED_WATERMARK_MS, maxOf(prev, nowMs))
            editor.putBoolean(KEY_ALL_SMS_NOTICE_ACCEPTED, true)
        }
        editor.apply()
    }

    fun setSimScopeSubId(subId: Int?) {
        prefs.edit().putInt(KEY_SIM_SCOPE_SUB_ID, subId ?: SIM_ALL).apply()
    }

    fun setRcsDisabledConfirmed(confirmed: Boolean) {
        prefs.edit().putBoolean(KEY_RCS_DISABLED_CONFIRMED, confirmed).apply()
    }

    fun disabledReceivers(): Set<String> = synchronized(counterLock) {
        HashSet(prefs.getStringSet(KEY_DISABLED_RECEIVERS, emptySet()) ?: emptySet())
    }

    fun isReceiverForwardingEnabled(receiverId: String): Boolean = synchronized(counterLock) {
        val disabled = prefs.getStringSet(KEY_DISABLED_RECEIVERS, emptySet()) ?: emptySet()
        receiverId !in disabled
    }

    fun setReceiverForwardingEnabled(receiverId: String, enabled: Boolean) {
        synchronized(counterLock) {
            val updated = HashSet(prefs.getStringSet(KEY_DISABLED_RECEIVERS, emptySet()) ?: emptySet())
            if (enabled) {
                updated.remove(receiverId)
            } else {
                updated.add(receiverId)
            }
            prefs.edit().putStringSet(KEY_DISABLED_RECEIVERS, updated).apply()
        }
    }

    fun clearDisabledReceivers() {
        synchronized(counterLock) {
            prefs.edit().remove(KEY_DISABLED_RECEIVERS).apply()
        }
    }

    fun recordLastForwarded(nowMs: Long = System.currentTimeMillis()) {
        prefs.edit().putLong(KEY_LAST_FORWARDED_MS, nowMs).apply()
    }

    fun incrementHookAttempt() {
        synchronized(counterLock) {
            val next = prefs.getLong(KEY_HOOK_ATTEMPTS, 0L) + 1L
            prefs.edit().putLong(KEY_HOOK_ATTEMPTS, next).apply()
        }
    }

    fun incrementHookFailure() {
        synchronized(counterLock) {
            val next = prefs.getLong(KEY_HOOK_FAILURES, 0L) + 1L
            prefs.edit().putLong(KEY_HOOK_FAILURES, next).apply()
        }
    }

    fun clearAll() {
        synchronized(counterLock) {
            prefs.edit().clear().apply()
        }
    }

    companion object {
        private const val PREFS_NAME = "relay_sender_prefs_v2"
        private const val SIM_ALL = -1
        private const val KEY_FORWARDING_ENABLED = "forwarding_enabled"
        private const val KEY_ENABLED_WATERMARK_MS = "enabled_watermark_ms"
        private const val KEY_SIM_SCOPE_SUB_ID = "sim_scope_sub_id"
        private const val KEY_ALL_SMS_NOTICE_ACCEPTED = "all_sms_notice_accepted"
        private const val KEY_RCS_DISABLED_CONFIRMED = "rcs_disabled_confirmed"
        private const val KEY_LAST_FORWARDED_MS = "last_forwarded_ms"
        private const val KEY_HOOK_ATTEMPTS = "hook_attempts"
        private const val KEY_HOOK_FAILURES = "hook_failures"
        private const val KEY_DISABLED_RECEIVERS = "disabled_receivers"
        private val counterLock = Any()
    }
}
