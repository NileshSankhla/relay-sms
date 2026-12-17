package `in`.relaysms.v2.sender

import android.content.Context
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.config.AppMode

/**
 * Single narrow forwarding hook invoked from SmsReceiver strictly AFTER local Telephony
 * insertion and user notification, and ONLY when AndroidRoleStore.mode().includesSender().
 * Failure inside this hook never delays, modifies, or drops the local SMS.
 */
internal fun isSmsHookEligible(mode: AppMode): Boolean = mode.includesSender()

object RelaySmsHook {
    fun onSmsPersisted(
        context: Context,
        address: String,
        body: String,
        subscriptionId: Int,
        timestampMs: Long
    ) {
        if (!isSmsHookEligible(AndroidRoleStore(context).mode())) return
        try {
            val runtime = RelaySenderRuntime.getInstance(context.applicationContext)
            runtime.onIncomingSmsPersisted(
                address = address,
                body = body,
                subscriptionId = subscriptionId,
                timestampMs = timestampMs
            )
        } catch (_: Throwable) {
            // Fail closed without ever touching local SMS persistence or logging plaintext.
        }
    }
}
