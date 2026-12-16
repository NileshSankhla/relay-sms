package `in`.relaysms.v2.sender

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Telephony.Mms
import android.provider.Telephony.MmsSms
import android.provider.Telephony.Sms
import android.provider.Telephony.Threads
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.google.android.mms.pdu_alt.PduHeaders
import `in`.relaysms.v2.config.AndroidRoleStore
import `in`.relaysms.v2.config.AppMode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

data class SimChoiceUi(
    val subscriptionId: Int,
    val slotNumber: Int,
    val displayName: String
)

data class ConversationSummary(
    val threadId: Long,
    val address: String,
    val displayName: String,
    val snippet: String,
    val timestampMs: Long,
    val unreadCount: Int,
    val isMms: Boolean
)

data class ThreadMessage(
    val id: Long,
    val threadId: Long,
    val address: String,
    val body: String,
    val timestampMs: Long,
    val isOutgoing: Boolean,
    val status: Int,
    val type: Int,
    val subscriptionId: Int,
    val isMms: Boolean,
    val isFailed: Boolean,
    val isPending: Boolean
)

data class ContactSuggestion(
    val name: String,
    val phoneNumber: String
)

/**
 * Pure Kotlin ContentResolver repository for Android Telephony SMS/MMS threads, messages,
 * ContactsContract display names, and dual-SIM subscriptions.
 * Standalone repository without third-party UI or bus frameworks.
 */
class TelephonyRepository(context: Context) {
    private val appContext: Context = context.applicationContext ?: context
    private val resolver = appContext.contentResolver
    private val contactNameCache = ConcurrentHashMap<String, String>()

    fun hasSmsPermissions(): Boolean =
        hasPerm(Manifest.permission.READ_SMS) &&
            hasPerm(Manifest.permission.RECEIVE_SMS) &&
            hasPerm(Manifest.permission.SEND_SMS)

    fun hasContactsPermission(): Boolean = hasPerm(Manifest.permission.READ_CONTACTS)

    fun hasPhoneStatePermission(): Boolean = hasPerm(Manifest.permission.READ_PHONE_STATE)

    private fun hasPerm(permission: String): Boolean =
        ContextCompat.checkSelfPermission(appContext, permission) == PackageManager.PERMISSION_GRANTED

    private fun isSenderMode(): Boolean = AndroidRoleStore(appContext).mode() == AppMode.SENDER

    @SuppressLint("MissingPermission")
    fun loadActiveSims(): List<SimChoiceUi> {
        if (!isSenderMode() || !hasPhoneStatePermission()) return emptyList()
        val mgr = appContext.getSystemService(SubscriptionManager::class.java) ?: return emptyList()
        val list: List<SubscriptionInfo> = try {
            mgr.activeSubscriptionInfoList.orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
        return list.map { info ->
            SimChoiceUi(
                subscriptionId = info.subscriptionId,
                slotNumber = info.simSlotIndex + 1,
                displayName = info.displayName?.toString()?.takeIf { it.isNotBlank() }
                    ?: info.carrierName?.toString()?.takeIf { it.isNotBlank() }
                    ?: "SIM"
            )
        }
    }

    fun loadConversations(searchQuery: String = ""): List<ConversationSummary> {
        if (!isSenderMode() || !hasPerm(Manifest.permission.READ_SMS)) return emptyList()
        val query = searchQuery.trim()
        val matchingBodyThreadIds: Set<Long>? = if (query.isNotEmpty()) {
            findThreadIdsMatchingSmsBody(query)
        } else {
            null
        }

        val uri = "${Threads.CONTENT_URI}?simple=true".toUri()
        val projection = arrayOf(
            Threads._ID,
            Threads.SNIPPET,
            Threads.DATE,
            Threads.READ,
            Threads.RECIPIENT_IDS
        )
        val unreadMap = loadUnreadCountsByThread()
        val conversations = ArrayList<ConversationSummary>()

        try {
            resolver.query(
                uri,
                projection,
                "${Threads.MESSAGE_COUNT} > 0",
                null,
                "${Threads.DATE} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndexOrThrow(Threads._ID)
                val snippetIdx = cursor.getColumnIndexOrThrow(Threads.SNIPPET)
                val dateIdx = cursor.getColumnIndexOrThrow(Threads.DATE)
                val readIdx = cursor.getColumnIndexOrThrow(Threads.READ)
                val recipIdx = cursor.getColumnIndexOrThrow(Threads.RECIPIENT_IDS)

                while (cursor.moveToNext()) {
                    val threadId = cursor.getLong(idIdx)
                    val rawRecipientIds = cursor.getString(recipIdx).orEmpty()
                    val recipientIds = rawRecipientIds.split(' ').mapNotNull { it.toIntOrNull() }
                    val addresses = recipientIds.mapNotNull { id ->
                        getAddressFromCanonicalId(id).takeIf { it.isNotBlank() }
                    }
                    if (addresses.isEmpty()) continue

                    var snippet = cursor.getString(snippetIdx).orEmpty()
                    var isMms = false
                    if (snippet.isBlank()) {
                        val fallback = loadLatestSnippet(threadId)
                        snippet = fallback.first
                        isMms = fallback.second
                    }

                    val rawDate = cursor.getLong(dateIdx)
                    val timestampMs = if (rawDate in 1L..99_999_999_999L) rawDate * 1000L else rawDate
                    val read = cursor.getInt(readIdx) == 1
                    val unreadCount = if (!read) unreadMap[threadId] ?: 1 else 0
                    val primaryAddress = addresses.joinToString(", ")
                    val displayName = addresses.joinToString(", ") { resolveContactName(it) }

                    if (query.isNotEmpty()) {
                        val matchesMeta = displayName.contains(query, ignoreCase = true) ||
                            primaryAddress.contains(query, ignoreCase = true) ||
                            snippet.contains(query, ignoreCase = true)
                        val matchesBody = matchingBodyThreadIds?.contains(threadId) == true
                        if (!matchesMeta && !matchesBody) continue
                    }

                    conversations.add(
                        ConversationSummary(
                            threadId = threadId,
                            address = addresses.first(),
                            displayName = displayName,
                            snippet = snippet,
                            timestampMs = timestampMs,
                            unreadCount = unreadCount,
                            isMms = isMms
                        )
                    )
                }
            }
        } catch (_: SecurityException) {
            return emptyList()
        } catch (_: Throwable) {
            return emptyList()
        }

        return conversations.sortedByDescending { it.timestampMs }
    }

    private fun findThreadIdsMatchingSmsBody(query: String): Set<Long> {
        val result = HashSet<Long>()
        try {
            resolver.query(
                Sms.CONTENT_URI,
                arrayOf(Sms.THREAD_ID),
                "${Sms.BODY} LIKE ?",
                arrayOf("%$query%"),
                "${Sms.DATE} DESC LIMIT 200"
            )?.use { c ->
                val idx = c.getColumnIndexOrThrow(Sms.THREAD_ID)
                while (c.moveToNext()) {
                    result.add(c.getLong(idx))
                }
            }
        } catch (_: Throwable) {
        }
        return result
    }

    fun loadThreadMessages(threadId: Long, limit: Int = 250): List<ThreadMessage> {
        if (!isSenderMode() || !hasPerm(Manifest.permission.READ_SMS)) return emptyList()
        val combined = ArrayList<ThreadMessage>()

        // 1. SMS messages
        val smsProjection = arrayOf(
            Sms._ID,
            Sms.ADDRESS,
            Sms.BODY,
            Sms.DATE,
            Sms.TYPE,
            Sms.THREAD_ID,
            Sms.SUBSCRIPTION_ID,
            Sms.STATUS
        )
        try {
            resolver.query(
                Sms.CONTENT_URI,
                smsProjection,
                "${Sms.THREAD_ID} = ?",
                arrayOf(threadId.toString()),
                "${Sms.DATE} DESC LIMIT $limit"
            )?.use { c ->
                val idIdx = c.getColumnIndexOrThrow(Sms._ID)
                val addrIdx = c.getColumnIndexOrThrow(Sms.ADDRESS)
                val bodyIdx = c.getColumnIndexOrThrow(Sms.BODY)
                val dateIdx = c.getColumnIndexOrThrow(Sms.DATE)
                val typeIdx = c.getColumnIndexOrThrow(Sms.TYPE)
                val subIdx = c.getColumnIndex(Sms.SUBSCRIPTION_ID)
                val statusIdx = c.getColumnIndexOrThrow(Sms.STATUS)

                while (c.moveToNext()) {
                    val id = c.getLong(idIdx)
                    val addr = c.getString(addrIdx).orEmpty()
                    val body = c.getString(bodyIdx).orEmpty()
                    val rawDate = c.getLong(dateIdx)
                    val ts = if (rawDate in 1L..99_999_999_999L) rawDate * 1000L else rawDate
                    val type = c.getInt(typeIdx)
                    val subId = if (subIdx >= 0) c.getInt(subIdx) else SubscriptionManager.INVALID_SUBSCRIPTION_ID
                    val status = c.getInt(statusIdx)
                    val isOutgoing = type != Sms.MESSAGE_TYPE_INBOX
                    combined.add(
                        ThreadMessage(
                            id = id,
                            threadId = threadId,
                            address = addr,
                            body = body,
                            timestampMs = ts,
                            isOutgoing = isOutgoing,
                            status = status,
                            type = type,
                            subscriptionId = subId,
                            isMms = false,
                            isFailed = type == Sms.MESSAGE_TYPE_FAILED,
                            isPending = type == Sms.MESSAGE_TYPE_OUTBOX || type == Sms.MESSAGE_TYPE_QUEUED
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }

        // 2. Local MMS messages (date in Telephony.Mms is seconds)
        val mmsProjection = arrayOf(
            Mms._ID,
            Mms.DATE,
            Mms.MESSAGE_BOX,
            Mms.SUBSCRIPTION_ID,
            Mms.STATUS
        )
        try {
            resolver.query(
                Mms.CONTENT_URI,
                mmsProjection,
                "${Mms.THREAD_ID} = ?",
                arrayOf(threadId.toString()),
                "${Mms.DATE} DESC LIMIT $limit"
            )?.use { c ->
                val idIdx = c.getColumnIndexOrThrow(Mms._ID)
                val dateIdx = c.getColumnIndexOrThrow(Mms.DATE)
                val boxIdx = c.getColumnIndexOrThrow(Mms.MESSAGE_BOX)
                val subIdx = c.getColumnIndex(Mms.SUBSCRIPTION_ID)
                val statusIdx = c.getColumnIndexOrThrow(Mms.STATUS)

                while (c.moveToNext()) {
                    val mmsId = c.getLong(idIdx)
                    val rawDate = c.getLong(dateIdx)
                    val ts = if (rawDate in 1L..99_999_999_999L) rawDate * 1000L else rawDate
                    val box = c.getInt(boxIdx)
                    val subId = if (subIdx >= 0) c.getInt(subIdx) else SubscriptionManager.INVALID_SUBSCRIPTION_ID
                    val status = c.getInt(statusIdx)
                    val isOutgoing = box != Mms.MESSAGE_BOX_INBOX
                    val senderAddr = if (isOutgoing) "" else loadMmsSenderAddress(mmsId)
                    val textBody = loadMmsTextBody(mmsId)
                    combined.add(
                        ThreadMessage(
                            id = mmsId,
                            threadId = threadId,
                            address = senderAddr,
                            body = textBody,
                            timestampMs = ts,
                            isOutgoing = isOutgoing,
                            status = status,
                            type = box,
                            subscriptionId = subId,
                            isMms = true,
                            isFailed = box == Mms.MESSAGE_BOX_FAILED,
                            isPending = box == Mms.MESSAGE_BOX_OUTBOX
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }

        return combined
            .sortedWith(compareBy<ThreadMessage> { it.timestampMs }.thenBy { it.id })
            .takeLast(limit)
    }

    fun resolveThreadRecipients(threadId: Long): List<String> {
        if (!isSenderMode() || !hasPerm(Manifest.permission.READ_SMS)) return emptyList()
        val uri = "${MmsSms.CONTENT_CONVERSATIONS_URI}?simple=true".toUri()
        try {
            resolver.query(
                uri,
                arrayOf(Threads.RECIPIENT_IDS),
                "${Threads._ID} = ?",
                arrayOf(threadId.toString()),
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val ids = c.getString(0).orEmpty().split(' ').mapNotNull { it.toIntOrNull() }
                    return ids.mapNotNull { getAddressFromCanonicalId(it).takeIf { a -> a.isNotBlank() } }
                }
            }
        } catch (_: Throwable) {
        }
        return emptyList()
    }

    fun resolveContactName(address: String): String {
        val clean = address.trim()
        if (clean.isEmpty()) return ""
        if (!hasContactsPermission()) return clean
        contactNameCache[clean]?.let { return it }

        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(clean))
        val name = try {
            resolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0).orEmpty() else ""
            }.orEmpty()
        } catch (_: Throwable) {
            ""
        }
        val resolved = name.ifBlank { clean }
        if (contactNameCache.size > 512) contactNameCache.clear()
        contactNameCache[clean] = resolved
        return resolved
    }

    fun loadContactSuggestions(query: String = "", limit: Int = 25): List<ContactSuggestion> {
        if (!isSenderMode() || !hasContactsPermission()) return emptyList()
        val list = ArrayList<ContactSuggestion>()
        val seenNumbers = HashSet<String>()
        val cleanQuery = query.trim()
        val selection = if (cleanQuery.isNotEmpty()) {
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR ${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
        } else {
            null
        }
        val args = if (cleanQuery.isNotEmpty()) arrayOf("%$cleanQuery%", "%$cleanQuery%") else null
        try {
            resolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                selection,
                args,
                "${ContactsContract.CommonDataKinds.Phone.TIMES_CONTACTED} DESC, ${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { c ->
                val nameIdx = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = c.getColumnIndexOrThrow(ContactsContract.CommonDataKinds.Phone.NUMBER)
                while (c.moveToNext() && list.size < limit) {
                    val num = c.getString(numIdx).orEmpty().trim()
                    if (num.isBlank() || !seenNumbers.add(num)) continue
                    val name = c.getString(nameIdx).orEmpty().ifBlank { num }
                    list.add(ContactSuggestion(name, num))
                }
            }
        } catch (_: Throwable) {
        }
        return list
    }

    fun getOrCreateThreadId(address: String): Long = try {
        Threads.getOrCreateThreadId(appContext, address)
    } catch (_: Throwable) {
        0L
    }

    fun getOrCreateThreadId(addresses: Set<String>): Long = try {
        Threads.getOrCreateThreadId(appContext, addresses)
    } catch (_: Throwable) {
        0L
    }

    fun insertIncomingSms(
        address: String,
        subject: String,
        body: String,
        timestampMs: Long,
        threadId: Long,
        subscriptionId: Int
    ): Long {
        if (!isSenderMode()) return 0L
        val values = ContentValues().apply {
            put(Sms.ADDRESS, address)
            if (subject.isNotEmpty()) put(Sms.SUBJECT, subject)
            put(Sms.BODY, body)
            put(Sms.DATE, timestampMs)
            put(Sms.READ, 0)
            put(Sms.SEEN, 0)
            put(Sms.TYPE, Sms.MESSAGE_TYPE_INBOX)
            if (threadId > 0L) put(Sms.THREAD_ID, threadId)
            if (subscriptionId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                put(Sms.SUBSCRIPTION_ID, subscriptionId)
            }
        }
        return try {
            val inserted = resolver.insert(Sms.CONTENT_URI, values)
            notifyChanged()
            inserted?.lastPathSegment?.toLongOrNull() ?: 0L
        } catch (_: Throwable) {
            0L
        }
    }

    fun insertOutgoingSms(
        address: String,
        body: String,
        timestampMs: Long,
        threadId: Long,
        subscriptionId: Int
    ): Uri? {
        if (!isSenderMode()) return null
        val values = ContentValues().apply {
            put(Sms.ADDRESS, address)
            put(Sms.BODY, body)
            put(Sms.DATE, timestampMs)
            put(Sms.READ, 1)
            put(Sms.SEEN, 1)
            put(Sms.TYPE, Sms.MESSAGE_TYPE_OUTBOX)
            if (threadId > 0L) put(Sms.THREAD_ID, threadId)
            if (subscriptionId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                put(Sms.SUBSCRIPTION_ID, subscriptionId)
            }
        }
        return try {
            val uri = resolver.insert(Sms.CONTENT_URI, values)
            notifyChanged()
            uri
        } catch (_: Throwable) {
            null
        }
    }

    fun updateSmsType(messageUri: Uri?, type: Int) {
        if (!isSenderMode()) return
        val values = ContentValues().apply { put(Sms.TYPE, type) }
        try {
            if (messageUri != null) {
                resolver.update(messageUri, values, null, null)
            } else {
                resolver.query(Sms.Outbox.CONTENT_URI, arrayOf(Sms._ID), null, null, "${Sms.DATE} DESC LIMIT 1")?.use { c ->
                    if (c.moveToFirst()) {
                        val id = c.getLong(0)
                        resolver.update(Sms.CONTENT_URI, values, "${Sms._ID} = ?", arrayOf(id.toString()))
                    }
                }
            }
            notifyChanged()
        } catch (_: Throwable) {
        }
    }

    fun updateSmsDelivery(messageUri: Uri?, status: Int, dateSentMs: Long) {
        if (!isSenderMode()) return
        val values = ContentValues().apply {
            if (status != Sms.STATUS_NONE) put(Sms.STATUS, status)
            put(Sms.DATE_SENT, dateSentMs)
        }
        try {
            if (messageUri != null) {
                resolver.update(messageUri, values, null, null)
            } else {
                resolver.query(Sms.Sent.CONTENT_URI, arrayOf(Sms._ID), null, null, "${Sms.DATE} DESC LIMIT 1")?.use { c ->
                    if (c.moveToFirst()) {
                        val id = c.getLong(0)
                        resolver.update(Sms.CONTENT_URI, values, "${Sms._ID} = ?", arrayOf(id.toString()))
                    }
                }
            }
            notifyChanged()
        } catch (_: Throwable) {
        }
    }

    fun markThreadRead(threadId: Long) {
        if (!isSenderMode() || !hasPerm(Manifest.permission.READ_SMS)) return
        val idArg = threadId.toString()
        val values = ContentValues().apply {
            put(Sms.READ, 1)
            put(Sms.SEEN, 1)
        }
        try {
            resolver.update(
                Sms.CONTENT_URI,
                values,
                "${Sms.THREAD_ID} = ? AND ${Sms.TYPE} = ? AND (${Sms.READ} = 0 OR ${Sms.SEEN} = 0)",
                arrayOf(idArg, Sms.MESSAGE_TYPE_INBOX.toString())
            )
            resolver.update(
                Mms.CONTENT_URI,
                values,
                "${Mms.THREAD_ID} = ? AND ${Mms.MESSAGE_BOX} = ? AND (${Mms.READ} = 0 OR ${Mms.SEEN} = 0)",
                arrayOf(idArg, Mms.MESSAGE_BOX_INBOX.toString())
            )
            notifyChanged()
        } catch (_: Throwable) {
        }
    }

    fun deleteMessage(id: Long, isMms: Boolean) {
        if (!isSenderMode()) return
        val uri = if (isMms) Mms.CONTENT_URI else Sms.CONTENT_URI
        try {
            resolver.delete(uri, "${Sms._ID} = ?", arrayOf(id.toString()))
            notifyChanged()
        } catch (_: Throwable) {
        }
    }

    fun deleteThread(threadId: Long) {
        if (!isSenderMode()) return
        val args = arrayOf(threadId.toString())
        try {
            resolver.delete(Sms.CONTENT_URI, "${Sms.THREAD_ID} = ?", args)
        } catch (_: Throwable) {
        }
        try {
            resolver.delete(Mms.CONTENT_URI, "${Mms.THREAD_ID} = ?", args)
        } catch (_: Throwable) {
        }
        notifyChanged()
    }

    private fun loadUnreadCountsByThread(): Map<Long, Int> {
        val counts = HashMap<Long, Int>()
        fun bump(tid: Long) {
            counts[tid] = (counts[tid] ?: 0) + 1
        }
        try {
            resolver.query(
                Sms.CONTENT_URI,
                arrayOf(Sms.THREAD_ID),
                "${Sms.READ} = 0 AND ${Sms.TYPE} = ${Sms.MESSAGE_TYPE_INBOX}",
                null,
                null
            )?.use { c ->
                while (c.moveToNext()) bump(c.getLong(0))
            }
            resolver.query(
                Mms.CONTENT_URI,
                arrayOf(Mms.THREAD_ID),
                "${Mms.READ} = 0 AND ${Mms.MESSAGE_BOX} = ${Mms.MESSAGE_BOX_INBOX}",
                null,
                null
            )?.use { c ->
                while (c.moveToNext()) bump(c.getLong(0))
            }
        } catch (_: Throwable) {
        }
        return counts
    }

    private fun getAddressFromCanonicalId(canonicalId: Int): String {
        val uri = Uri.withAppendedPath(MmsSms.CONTENT_URI, "canonical-addresses")
        return try {
            resolver.query(uri, arrayOf(Mms.Addr.ADDRESS), "${Mms._ID} = ?", arrayOf(canonicalId.toString()), null)?.use { c ->
                if (c.moveToFirst()) c.getString(0).orEmpty() else ""
            }.orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun loadLatestSnippet(threadId: Long): Pair<String, Boolean> {
        try {
            resolver.query(
                Sms.CONTENT_URI,
                arrayOf(Sms.BODY),
                "${Sms.THREAD_ID} = ?",
                arrayOf(threadId.toString()),
                "${Sms.DATE} DESC LIMIT 1"
            )?.use { c ->
                if (c.moveToFirst()) return c.getString(0).orEmpty() to false
            }
        } catch (_: Throwable) {
        }
        try {
            resolver.query(
                Mms.CONTENT_URI,
                arrayOf(Mms._ID),
                "${Mms.THREAD_ID} = ?",
                arrayOf(threadId.toString()),
                "${Mms.DATE} DESC LIMIT 1"
            )?.use { c ->
                if (c.moveToFirst()) {
                    val mmsId = c.getLong(0)
                    return loadMmsTextBody(mmsId) to true
                }
            }
        } catch (_: Throwable) {
        }
        return "" to false
    }

    internal fun loadMmsSenderAddress(mmsId: Long): String {
        val uri = "${Mms.CONTENT_URI}/$mmsId/addr".toUri()
        return try {
            resolver.query(
                uri,
                arrayOf(Mms.Addr.ADDRESS),
                "${Mms.Addr.TYPE} = ?",
                arrayOf(PduHeaders.FROM.toString()),
                null
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0).orEmpty() else ""
            }.orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    internal fun loadMmsTextBody(mmsId: Long): String {
        var text = ""
        var hasMedia = false
        try {
            resolver.query(
                Mms.Part.CONTENT_URI,
                arrayOf(Mms.Part.CONTENT_TYPE, Mms.Part.TEXT),
                "${Mms.Part.MSG_ID} = ?",
                arrayOf(mmsId.toString()),
                null
            )?.use { c ->
                val ctIdx = c.getColumnIndexOrThrow(Mms.Part.CONTENT_TYPE)
                val txtIdx = c.getColumnIndexOrThrow(Mms.Part.TEXT)
                while (c.moveToNext()) {
                    val ct = c.getString(ctIdx).orEmpty()
                    if (ct == "text/plain") {
                        val partText = c.getString(txtIdx).orEmpty()
                        if (partText.isNotEmpty()) text = partText
                    } else if (ct != "application/smil") {
                        hasMedia = true
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return if (text.isNotEmpty()) text else if (hasMedia) "[MMS Attachment]" else ""
    }

    companion object {
        private val changeListeners = CopyOnWriteArraySet<() -> Unit>()

        fun addChangeListener(listener: () -> Unit) {
            changeListeners.add(listener)
        }

        fun removeChangeListener(listener: () -> Unit) {
            changeListeners.remove(listener)
        }

        fun notifyChanged() {
            for (l in changeListeners) {
                runCatching { l() }
            }
        }
    }
}
