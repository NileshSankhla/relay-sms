package `in`.relaysms.v2.sender

import android.content.Context

/**
 * Single narrow forwarding hook invoked from upstream SmsReceiver strictly AFTER
 * Telephony insertion, local Room database persistence, and user notification.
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
        try {
            val runtime = RelaySenderRuntime.getInstance(context.applicationContext)
            runtime.onIncomingSmsPersisted(
                address = address,
                body = body,
                subscriptionId = subscriptionId,
                timestampMs = timestampMs
            )
        } catch (_: Throwable) {
            // Fail closed without ever touching the upstream SMS pipeline or logging SMS text/address.
        }
    }
}
