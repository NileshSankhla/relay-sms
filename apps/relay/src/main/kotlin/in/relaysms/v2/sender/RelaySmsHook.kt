package `in`.relaysms.v2.sender

import android.content.Context
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.config.AppMode

/**
 * Single narrow forwarding hook invoked from SmsReceiver strictly AFTER local Telephony
 * insertion and user notification, and ONLY when AndroidRoleStore.mode() == AppMode.SENDER.
 * Failure inside this hook never delays, modifies, or drops the local SMS.
 */
object RelaySmsHook {
    fun onSmsPersisted(
        context: Context,
        address: String,
        body: String,
        subscriptionId: Int,
        timestampMs: Long
    ) {
        if (AndroidRoleStore(context).mode() != AppMode.SENDER) return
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
