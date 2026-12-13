package `in`.relaysms.v2.sender

import android.app.Activity
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.provider.Telephony
import android.provider.Telephony.Mms
import android.provider.Telephony.Sms
import android.telephony.PhoneNumberUtils
import android.telephony.SmsManager
import android.telephony.SmsMessage
import android.telephony.SubscriptionManager
import androidx.activity.ComponentActivity
import com.klinker.android.send_message.Message
import com.klinker.android.send_message.MmsReceivedReceiver
import com.klinker.android.send_message.Settings
import com.klinker.android.send_message.Transaction
import `in`.relaysms.v2.MainActivity
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.config.AppMode
import `in`.relaysms.v2.receiver.Notifications
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

internal fun shouldProcessSmsComponent(mode: AppMode): Boolean = mode == AppMode.SENDER

/**
 * Checks whether the unified app is currently configured in SENDER mode.
 * All Telephony receivers, dispatchers, and services no-op immediately when false.
 */
internal fun isSenderModeActive(context: Context): Boolean =
    shouldProcessSmsComponent(AndroidRoleStore(context.applicationContext ?: context).mode())

/**
 * Pure intent parser for `sms:`, `smsto:`, `mms:`, `mmsto:` SENDTO/VIEW/SEND intents.
 */
object SmsIntentParser {
    internal const val ACTION_RESPOND_VIA_MESSAGE = "android.intent.action.RESPOND_VIA_MESSAGE"
    private const val TEXT_PLAIN_MIME = "text/plain"
    private val SMS_MMS_SCHEMES = setOf("sms", "smsto", "mms", "mmsto")
    private const val MAX_RECIPIENT_LENGTH = 100

    internal fun decodeUriPercentComponent(value: String): String {
        if ('%' !in value) return value
        val out = ByteArrayOutputStream(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '%' && i + 2 < value.length) {
                val hi = value[i + 1].digitToIntOrNull(16)
                val lo = value[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            if (ch.isHighSurrogate() && i + 1 < value.length && value[i + 1].isLowSurrogate()) {
                out.write(value.substring(i, i + 2).toByteArray(Charsets.UTF_8))
                i += 2
            } else {
                out.write(value.substring(i, i + 1).toByteArray(Charsets.UTF_8))
                i += 1
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    fun parseSmsUriParts(
        scheme: String?,
        schemeSpecificPart: String?,
        query: String?
    ): Pair<String, String>? {
        if (scheme == null || scheme.lowercase() !in SMS_MMS_SCHEMES) return null
        val rawRecipients = schemeSpecificPart
            ?.split("?")
            ?.firstOrNull()
            ?.replace(';', ',')
            ?.split(',')
            ?.map { decodeUriPercentComponent(it).trim() }
            ?.filter { it.isNotBlank() && it.length < MAX_RECIPIENT_LENGTH }
            ?.joinToString(";")
            .orEmpty()
        val bodyParam = query
            ?.split("&")
            ?.firstOrNull { it.startsWith("body=") }
            ?.let { decodeUriPercentComponent(it.removePrefix("body=")) }
            .orEmpty()
        return bodyParam to rawRecipients
    }

    internal fun parseIntentParts(
        action: String?,
        scheme: String?,
        schemeSpecificPart: String?,
        query: String?,
        mimeType: String?,
        extraAddress: String?,
        extraEmail: String?,
        extraSmsBody: String?,
        extraText: String?
    ): Pair<String, String>? {
        return when (action) {
            Intent.ACTION_SENDTO, Intent.ACTION_VIEW, ACTION_RESPOND_VIA_MESSAGE -> {
                val uriParsed = parseSmsUriParts(
                    scheme = scheme,
                    schemeSpecificPart = schemeSpecificPart,
                    query = query
                )
                val recipients = parseRecipientParts(extraAddress, extraEmail, uriParsed?.second)
                val allowExtraText =
                    action == ACTION_RESPOND_VIA_MESSAGE || TEXT_PLAIN_MIME.equals(mimeType, ignoreCase = true)
                val body = extractBodyParts(
                    extraSmsBody = extraSmsBody,
                    uriBodyFallback = uriParsed?.first,
                    extraText = extraText,
                    allowExtraText = allowExtraText
                ).orEmpty()
                body to recipients
            }
            Intent.ACTION_SEND -> {
                val body = extraText.orEmpty()
                val address = parseRecipientParts(extraAddress, extraEmail, fallbackUriRecipients = null)
                body to address
            }
            else -> null
        }
    }

    fun parse(intent: Intent?): Pair<String, String>? {
        if (intent == null) return null
        val uri = intent.data
        return parseIntentParts(
            action = intent.action,
            scheme = uri?.scheme,
            schemeSpecificPart = uri?.schemeSpecificPart,
            query = uri?.query,
            mimeType = intent.type,
            extraAddress = intent.getStringExtra("address"),
            extraEmail = intent.getStringExtra(Intent.EXTRA_EMAIL),
            extraSmsBody = intent.getStringExtra("sms_body"),
            extraText = intent.getStringExtra(Intent.EXTRA_TEXT)
        )
    }

    fun parseRecipients(intent: Intent, fallbackUriRecipients: String? = null): String {
        val uriFallback = fallbackUriRecipients ?: parseSmsUriParts(
            intent.data?.scheme,
            intent.data?.schemeSpecificPart,
            intent.data?.query
        )?.second
        return parseRecipientParts(
            extraAddress = intent.getStringExtra("address"),
            extraEmail = intent.getStringExtra(Intent.EXTRA_EMAIL),
            fallbackUriRecipients = uriFallback
        )
    }

    private fun parseRecipientParts(
        extraAddress: String?,
        extraEmail: String?,
        fallbackUriRecipients: String?
    ): String {
        val rawList = when {
            !extraAddress.isNullOrEmpty() -> listOf(extraAddress)
            !extraEmail.isNullOrEmpty() -> listOf(extraEmail)
            !fallbackUriRecipients.isNullOrEmpty() -> fallbackUriRecipients.split(';')
            else -> emptyList()
        }
        return rawList.filter { it.isNotBlank() && it.length < MAX_RECIPIENT_LENGTH }.joinToString(";")
    }

    private fun extractBodyParts(
        extraSmsBody: String?,
        uriBodyFallback: String?,
        extraText: String?,
        allowExtraText: Boolean
    ): String? {
        val smsBody = extraSmsBody?.takeIf { it.isNotEmpty() }
        val uriBody = uriBodyFallback?.takeIf { it.isNotEmpty() }
        val textBody = if (allowExtraText) extraText?.takeIf { it.isNotEmpty() } else null
        return smsBody ?: uriBody ?: textBody
    }
}

/**
 * Pure Kotlin SMS/MMS dispatch using Android's `SmsManager.getSmsManagerForSubscriptionId`
 * for dual-SIM multipart SMS and `org.fossify:mmslib` strictly for local group/MMS transport.
 */
object SmsDispatcher {
    const val ACTION_SMS_SENT = "in.relaysms.v2.sender.SMS_SENT"
    const val ACTION_SMS_DELIVERED = "in.relaysms.v2.sender.SMS_DELIVERED"
    const val EXTRA_SUB_ID = "subId"

    private val requestCodeSeq = AtomicInteger(1000)

    @Suppress("DEPRECATION")
    fun smsManagerFor(context: Context, subscriptionId: Int?): SmsManager {
        if (subscriptionId != null && subscriptionId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
            runCatching { return SmsManager.getSmsManagerForSubscriptionId(subscriptionId) }
        }
        return context.getSystemService(SmsManager::class.java) ?: SmsManager.getDefault()
    }

    fun sendMessage(
        context: Context,
        rawRecipients: String,
        body: String,
        subscriptionId: Int? = null,
        requireDeliveryReport: Boolean = false
    ): Result<Long> {
        val appContext = context.applicationContext ?: context
        if (!isSenderModeActive(appContext)) {
            return Result.failure(IllegalStateException("Cannot send SMS outside SENDER mode"))
        }
        val cleanBody = body.trimEnd()
        if (cleanBody.isEmpty()) {
            return Result.failure(IllegalArgumentException("Message body cannot be empty"))
        }
        val destinations = rawRecipients
            .split(';', ',')
            .map { PhoneNumberUtils.stripSeparators(it.trim()) }
            .filter { it.isNotEmpty() }
            .distinct()

        if (destinations.isEmpty()) {
            return Result.failure(IllegalArgumentException("Recipient address cannot be empty"))
        }

        val repo = TelephonyRepository(appContext)
        val effectiveSubId = subscriptionId ?: SubscriptionManager.getDefaultSmsSubscriptionId()

        if (destinations.size > 1) {
            return sendGroupMms(appContext, repo, destinations, cleanBody, effectiveSubId, requireDeliveryReport)
        }

        val dest = destinations.single()
        val threadId = repo.getOrCreateThreadId(dest)
        val messageUri = repo.insertOutgoingSms(
            address = dest,
            body = cleanBody,
            timestampMs = System.currentTimeMillis(),
            threadId = threadId,
            subscriptionId = effectiveSubId
        ) ?: return Result.failure(IllegalStateException("Failed to insert outgoing SMS in Telephony provider"))

        return try {
            val smsManager = smsManagerFor(appContext, effectiveSubId)
            val parts = smsManager.divideMessage(cleanBody)
            if (parts.isNullOrEmpty()) {
                repo.updateSmsType(messageUri, Sms.MESSAGE_TYPE_FAILED)
                return Result.failure(IllegalStateException("divideMessage returned no parts"))
            }

            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            val sentIntents = ArrayList<PendingIntent>(parts.size)
            val deliveryIntents = ArrayList<PendingIntent?>(parts.size)

            for (i in parts.indices) {
                val sentReq = requestCodeSeq.incrementAndGet()
                val sentIntent = Intent(ACTION_SMS_SENT, messageUri, appContext, SmsStatusSentReceiver::class.java).apply {
                    putExtra(EXTRA_SUB_ID, effectiveSubId)
                }
                sentIntents.add(PendingIntent.getBroadcast(appContext, sentReq, sentIntent, flags))

                if (requireDeliveryReport && i == parts.lastIndex) {
                    val delivReq = requestCodeSeq.incrementAndGet()
                    val delivIntent = Intent(
                        ACTION_SMS_DELIVERED,
                        messageUri,
                        appContext,
                        SmsStatusDeliveredReceiver::class.java
                    ).apply {
                        putExtra(EXTRA_SUB_ID, effectiveSubId)
                    }
                    deliveryIntents.add(PendingIntent.getBroadcast(appContext, delivReq, delivIntent, flags))
                } else {
                    deliveryIntents.add(null)
                }
            }

            if (parts.size == 1) {
                smsManager.sendTextMessage(dest, null, parts[0], sentIntents[0], deliveryIntents[0])
            } else {
                smsManager.sendMultipartTextMessage(dest, null, parts, sentIntents, deliveryIntents)
            }
            Result.success(threadId)
        } catch (t: Throwable) {
            repo.updateSmsType(messageUri, Sms.MESSAGE_TYPE_FAILED)
            Result.failure(t)
        }
    }

    private fun sendGroupMms(
        appContext: Context,
        repo: TelephonyRepository,
        destinations: List<String>,
        body: String,
        subId: Int,
        deliveryReports: Boolean
    ): Result<Long> = try {
        val settings = Settings().apply {
            useSystemSending = true
            this.deliveryReports = deliveryReports
            group = true
            if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                subscriptionId = subId
            }
        }
        val transaction = Transaction(appContext, settings)
        val mmsSentIntent = Intent(appContext, MmsSentReceiver::class.java)
        transaction.setExplicitBroadcastForSentMms(mmsSentIntent)
        val message = Message(body, destinations.toTypedArray())
        transaction.sendNewMessage(message)
        val threadId = repo.getOrCreateThreadId(destinations.toSet())
        repo.notifyChangedAfterDelay()
        Result.success(threadId)
    } catch (t: Throwable) {
        Result.failure(t)
    }

    private fun TelephonyRepository.notifyChangedAfterDelay() {
        TelephonyRepository.notifyChanged()
    }
}

/**
 * ROLE_SMS incoming SMS receiver (`SMS_DELIVER`).
 * Immediately no-ops in non-SENDER mode without touching Telephony or RelaySmsHook.
 */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!isSenderModeActive(context)) return
        val pending = goAsync()
        val appContext = context.applicationContext ?: context
        executor.execute {
            try {
                if (!isSenderModeActive(appContext)) return@execute
                val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent)
                if (parts.isEmpty()) return@execute

                val address = parts.last().originatingAddress.orEmpty()
                if (address.isBlank()) return@execute
                val subject = parts.last().pseudoSubject.orEmpty()
                val body = buildString { parts.forEach { append(it.messageBody.orEmpty()) } }

                val rawSub = intent.getIntExtra("subscription", SubscriptionManager.INVALID_SUBSCRIPTION_ID)
                val subscriptionId = if (rawSub != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    rawSub
                } else {
                    intent.getIntExtra(
                        "android.telephony.extra.SUBSCRIPTION_INDEX",
                        SubscriptionManager.getDefaultSmsSubscriptionId()
                    )
                }

                val nowMs = System.currentTimeMillis()
                val repo = TelephonyRepository(appContext)
                val threadId = repo.getOrCreateThreadId(address)
                repo.insertIncomingSms(
                    address = address,
                    subject = subject,
                    body = body,
                    timestampMs = nowMs,
                    threadId = threadId,
                    subscriptionId = subscriptionId
                )

                val displayName = repo.resolveContactName(address)
                Notifications.postSenderIncomingSmsNotification(
                    context = appContext,
                    threadId = threadId,
                    senderDisplay = displayName,
                    body = body
                )

                RelaySmsHook.onSmsPersisted(
                    context = appContext,
                    address = address,
                    body = body,
                    subscriptionId = subscriptionId,
                    timestampMs = nowMs
                )
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val executor = Executors.newSingleThreadExecutor()
    }
}

/**
 * ROLE_SMS WAP_PUSH MMS receiver wrapping `org.fossify:mmslib`'s `PushReceiver`.
 * Immediately no-ops in non-SENDER mode.
 */
class PushReceiver : com.android.mms.transaction.PushReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!isSenderModeActive(context)) return
        super.onReceive(context, intent)
    }
}

/**
 * Local MMS download receiver powered strictly by `org.fossify:mmslib`.
 * Immediately no-ops in non-SENDER mode; never relays MMS attachments to Supabase.
 */
class MmsReceiver : MmsReceivedReceiver() {
    override fun isAddressBlocked(context: Context, address: String): Boolean =
        !isSenderModeActive(context)

    override fun isContentBlocked(context: Context, content: String): Boolean =
        !isSenderModeActive(context)

    override fun onMessageReceived(context: Context, messageUri: Uri?) {
        if (!isSenderModeActive(context)) return
        val appContext = context.applicationContext ?: context
        val repo = TelephonyRepository(appContext)
        val mmsId = messageUri?.lastPathSegment?.toLongOrNull()
        val body = if (mmsId != null) repo.loadMmsTextBody(mmsId) else "[MMS]"
        val addr = if (mmsId != null) repo.loadMmsSenderAddress(mmsId) else ""
        val display = if (addr.isNotBlank()) repo.resolveContactName(addr) else "MMS"
        val threadId = if (addr.isNotBlank()) repo.getOrCreateThreadId(addr) else 0L
        Notifications.postSenderIncomingSmsNotification(appContext, threadId, display, body)
        TelephonyRepository.notifyChanged()
    }

    override fun onError(context: Context, error: String) {
        if (!isSenderModeActive(context)) return
    }
}

/** Updates local `Telephony.Mms` box status after MMS send completes in SENDER mode. */
class MmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!isSenderModeActive(context)) return
        val result = resultCode
        val pending = goAsync()
        val appContext = context.applicationContext ?: context
        executor.execute {
            try {
                if (!isSenderModeActive(appContext)) return@execute
                val uriStr = intent.getStringExtra("content_uri")
                if (!uriStr.isNullOrBlank()) {
                    val uri = Uri.parse(uriStr)
                    val box = if (result == Activity.RESULT_OK) Mms.MESSAGE_BOX_SENT else Mms.MESSAGE_BOX_FAILED
                    val values = android.content.ContentValues(1).apply {
                        put(Mms.MESSAGE_BOX, box)
                    }
                    runCatching { appContext.contentResolver.update(uri, values, null, null) }
                }
                intent.getStringExtra("file_path")?.let { path ->
                    runCatching { File(path).delete() }
                }
                TelephonyRepository.notifyChanged()
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val executor = Executors.newSingleThreadExecutor()
    }
}

/** Updates local `Telephony.Sms` row from OUTBOX to SENT or FAILED. */
class SmsStatusSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!isSenderModeActive(context)) return
        val result = resultCode
        val pending = goAsync()
        val appContext = context.applicationContext ?: context
        executor.execute {
            try {
                if (!isSenderModeActive(appContext)) return@execute
                val type = if (result == Activity.RESULT_OK) Sms.MESSAGE_TYPE_SENT else Sms.MESSAGE_TYPE_FAILED
                TelephonyRepository(appContext).updateSmsType(intent.data, type)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val executor = Executors.newSingleThreadExecutor()
    }
}

/** Updates local `Telephony.Sms` delivery status & timestamp from carrier delivery reports. */
class SmsStatusDeliveredReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!isSenderModeActive(context)) return
        val pending = goAsync()
        val appContext = context.applicationContext ?: context
        executor.execute {
            try {
                if (!isSenderModeActive(appContext)) return@execute
                val pdu = intent.getByteArrayExtra("pdu") ?: return@execute
                val format = intent.getStringExtra("format")
                val msg = runCatching { SmsMessage.createFromPdu(pdu, format) }.getOrNull() ?: return@execute
                var status = msg.status
                if ("3gpp2" == format) {
                    val errorClass = (status shr 24) and 0x03
                    val statusCode = (status shr 16) and 0x3f
                    status = when (errorClass) {
                        0 -> if (statusCode == 0x02) Sms.STATUS_COMPLETE else Sms.STATUS_PENDING
                        2 -> Sms.STATUS_PENDING
                        3 -> Sms.STATUS_FAILED
                        else -> Sms.STATUS_PENDING
                    }
                }
                TelephonyRepository(appContext).updateSmsDelivery(
                    messageUri = intent.data,
                    status = status,
                    dateSentMs = System.currentTimeMillis()
                )
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private val executor = Executors.newSingleThreadExecutor()
    }
}

/**
 * ROLE_SMS quick-reply service (`RESPOND_VIA_MESSAGE`).
 * Immediately stops when device mode is not SENDER.
 */
class HeadlessSmsSendService : Service() {
    private val executor = Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isSenderModeActive(applicationContext) || intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val parsed = SmsIntentParser.parse(intent)
        if (parsed == null || parsed.first.isBlank() || parsed.second.isBlank()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        executor.execute {
            try {
                SmsDispatcher.sendMessage(
                    context = applicationContext,
                    rawRecipients = parsed.second,
                    body = parsed.first
                )
            } finally {
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }
}

/**
 * ROLE_SMS external `SENDTO` / `VIEW` / `SEND` handler forwarding pre-filled compose parameters
 * into `MainActivity` when in SENDER mode.
 */
class ComposeSmsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val launch = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            if (isSenderModeActive(applicationContext)) {
                SmsIntentParser.parse(intent)?.let { (body, address) ->
                    putExtra(EXTRA_COMPOSE_ADDRESS, address)
                    putExtra(EXTRA_COMPOSE_BODY, body)
                }
            }
        }
        startActivity(launch)
        finish()
    }

    companion object {
        const val EXTRA_COMPOSE_ADDRESS = "extra_compose_address"
        const val EXTRA_COMPOSE_BODY = "extra_compose_body"
    }
}
