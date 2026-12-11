package relay

import java.io.IOException
import java.nio.ByteBuffer
import java.security.SecureRandom

const val OUTBOX_CAP_PER_RECEIVER = 50
private const val MAX_ADDR_BYTES = 64
private const val MAX_BODY_BYTES = 8192

data class SealedBuildResult(
    val accepted: Boolean,
    val cause: String,
    val request: SignalRequest? = null,
    val bootId: String? = null,
    val createdAtMs: Long = 0,
    val expiresAtMs: Long = 0,
    val grantId: String? = null
)

data class EnqueueResult(
    val accepted: Boolean,
    val cause: String,
    val clientMsgId: String? = null,
    val expiresAtMs: Long = 0
)

data class OutboxStatus(
    val queued: Int,
    val dropped: Long,
    val protocolFailed: Boolean,
    val permanentFailures: Long = 0L
)

data class FlushResult(
    val sent: Int,
    val deferred: Int,
    val purged: Int,
    val failedStorage: Boolean,
    val permanentFailed: Int = 0
)

/**
 * Signs (domain relaysms/v2/msg\0) and seals at most one blob per captured SMS,
 * bound to the grant open at SMS receipt. Never seals without a valid active grant.
 */
class MessageBuilder(
    private val self: Peer,
    private val vault: KeyWrapper,
    private val store: StateStore,
    private val protocol: Protocol,
    private val clock: Clock,
    private val crypto: Crypto,
    private val defaultLifetimeMs: Long = DEFAULT_MSG_LIFETIME_MS,
    private val random: SecureRandom = SecureRandom()
) {
    init {
        require(self.role == "sender")
        require(defaultLifetimeMs in MIN_MSG_LIFETIME_MS..MAX_MSG_LIFETIME_MS)
    }

    fun build(
        receiverId: String,
        address: String,
        body: String,
        lifetimeMs: Long = defaultLifetimeMs
    ): SealedBuildResult {
        require(hexField(receiverId, 16))
        require(lifetimeMs in MIN_MSG_LIFETIME_MS..MAX_MSG_LIFETIME_MS)
        val msgId = ByteArray(16).also(random::nextBytes)
        val cid = ByteArray(16).also(random::nextBytes).hex()
        return buildInternal(receiverId, address, body, lifetimeMs, msgId, cid)
    }

    internal fun buildInternal(
        receiverId: String,
        address: String,
        body: String,
        lifetimeMs: Long,
        messageId: ByteArray,
        clientMsgId: String
    ): SealedBuildResult {
        require(messageId.size == 16 && hexField(clientMsgId, 16))
        return try {
            protocol.withOutboxContext(requireActiveFor = receiverId) { c, grantCheck ->
                val resolved = store.atomic { s -> grantCheck!!.resolve(s) }
                    ?: return@withOutboxContext SealedBuildResult(false, "no_window")
                val (grantId, peer) = resolved
                sealForGrant(c, peer, grantId, address, body, lifetimeMs, messageId, clientMsgId)
            }
        } catch (e: Rejected) {
            SealedBuildResult(false, e.causeName)
        } catch (_: KeyMissingException) {
            protocol.noteRepairError()
            SealedBuildResult(false, "key_missing")
        } catch (_: KeyInvalidatedException) {
            protocol.noteRepairError()
            SealedBuildResult(false, "key_invalidated")
        } catch (_: Exception) {
            protocol.noteUnexpectedError()
            SealedBuildResult(false, "storage_or_key")
        }
    }

    internal fun sealForGrant(
        clockSample: ClockSample,
        peer: Peer,
        grantId: String,
        address: String,
        body: String,
        lifetimeMs: Long,
        messageId: ByteArray,
        clientMsgId: String
    ): SealedBuildResult {
        val created = clockSample.wall
        if (created !in 0 until MAX_TIME) return SealedBuildResult(false, "time")
        val expires = created + lifetimeMs
        if (expires !in 0 until MAX_TIME || (expires - created) !in 1..MAX_MSG_LIFETIME_MS) {
            return SealedBuildResult(false, "lifetime")
        }
        val (addrBytes, addrTruncated) = try {
            encodeTruncatedUtf8(address, MAX_ADDR_BYTES)
        } catch (_: IllegalArgumentException) {
            return SealedBuildResult(false, "utf8")
        }
        val (bodyBytes, bodyTruncated) = try {
            encodeTruncatedUtf8(body, MAX_BODY_BYTES)
        } catch (_: IllegalArgumentException) {
            addrBytes.fill(0)
            return SealedBuildResult(false, "utf8")
        }
        val flags = (if (bodyTruncated) 1 else 0) or (if (addrTruncated) 2 else 0)
        val payloadSize = 105 + addrBytes.size + bodyBytes.size
        val payload = ByteArray(payloadSize)
        var toSign: ByteArray? = null
        var inner: ByteArray? = null
        return try {
            val buf = ByteBuffer.wrap(payload)
            buf.put(2).put(1)
            buf.put(self.id.bytes())
            buf.put(peer.id.bytes())
            buf.put(messageId)
            buf.put(grantId.bytes())
            buf.putLong(created)
            buf.putLong(expires)
            buf.put(peer.fingerprint(crypto).bytes())
            buf.put(flags.toByte())
            buf.putShort(addrBytes.size.toShort())
            buf.put(addrBytes)
            buf.putInt(bodyBytes.size)
            buf.put(bodyBytes)

            val signedInput = domain("msg") + payload
            toSign = signedInput
            val sig = vault.useSigning(self) { signSk -> crypto.signDetached(signedInput, signSk) }
            require(sig.size == 64)
            val sealedInput = payload + sig
            inner = sealedInput
            val sealed = crypto.boxSeal(sealedInput, peer.boxPk.bytes())
            val blob = byteArrayOf(2) + sealed
            val req = SignalRequest(peer.id, SignalKind.MSG, clientMsgId, blob.hex())
            SealedBuildResult(true, "accept", req, clockSample.boot, created, expires, grantId)
        } finally {
            addrBytes.fill(0)
            bodyBytes.fill(0)
            payload.fill(0)
            toSign?.fill(0)
            inner?.fill(0)
        }
    }
}

private data class OutboxEntry(
    val to: String,
    val clientMsgId: String,
    val blobHex: String,
    val expiresAt: Long,
    val createdAt: Long,
    val bootIdHex: String,
    val grantId: String,
    val attempts: Int,
    val nextRetryElapsed: Long
) {
    fun encode(): String =
        listOf(expiresAt, createdAt, bootIdHex, grantId, attempts, nextRetryElapsed, blobHex).joinToString(":")

    companion object {
        fun decode(to: String, clientMsgId: String, encoded: String): OutboxEntry {
            val parts = encoded.split(':')
            require(parts.size == 7)
            return OutboxEntry(
                to = to,
                clientMsgId = clientMsgId,
                blobHex = parts[6].also { requireBlobHex("msg", it) },
                expiresAt = parts[0].toLong(),
                createdAt = parts[1].toLong(),
                bootIdHex = parts[2].also { it.bytes() },
                grantId = parts[3].also { require(hexField(it, 16)) },
                attempts = parts[4].toInt(),
                nextRetryElapsed = parts[5].toLong()
            )
        }
    }
}

/**
 * Durable sealed-only sender outbox.
 * Retries the same sealed blob and client_msg_id until expires_at, even across natural grant expiry.
 * Purges entries immediately on signed close, control close, peer revocation, unpair,
 * SMS role loss, clock-jump rejection, or boot-id change.
 */
class Outbox(
    private val self: Peer,
    private val builder: MessageBuilder,
    private val store: StateStore,
    private val protocol: Protocol,
    private val backoffMs: (Int) -> Long = { attempt -> minOf(60_000L, 1_000L shl minOf(attempt - 1, 6)) },
    private val random: SecureRandom = SecureRandom()
) {
    init {
        require(self.role == "sender")
    }

    private fun pruneIn(s: MutableMap<String, String>, nowWall: Long, currentBootHex: String): Int {
        var removed = 0
        val iter = s.entries.iterator()
        while (iter.hasNext()) {
            val (key, value) = iter.next()
            if (!key.startsWith("outbox/")) continue
            val segments = key.split('/')
            if (segments.size != 3) {
                iter.remove(); removed++; continue
            }
            val entry = try {
                OutboxEntry.decode(segments[1], segments[2], value)
            } catch (_: Exception) {
                iter.remove(); removed++; continue
            }
            if (entry.bootIdHex != currentBootHex || nowWall >= entry.expiresAt) {
                iter.remove()
                removed++
            }
        }
        return removed
    }

    fun capture(
        receiverId: String,
        address: String,
        body: String,
        lifetimeMs: Long = DEFAULT_MSG_LIFETIME_MS
    ): EnqueueResult {
        require(hexField(receiverId, 16))
        require(lifetimeMs in MIN_MSG_LIFETIME_MS..MAX_MSG_LIFETIME_MS)
        return try {
            protocol.withOutboxContext(requireActiveFor = receiverId) { c, grantCheck ->
                val bootHex = c.boot.toByteArray(Charsets.UTF_8).hex()
                var resolvedPair: Pair<String, Peer>? = null
                val precheck = store.atomic { s ->
                    pruneIn(s, c.wall, bootHex)
                    val pair = grantCheck!!.resolve(s) ?: return@atomic "no_window"
                    resolvedPair = pair
                    val count = s.keys.count { it.startsWith("outbox/$receiverId/") }
                    if (count >= OUTBOX_CAP_PER_RECEIVER) {
                        val dropKey = "outbox-dropped/$receiverId"
                        val currentDrops = s[dropKey]?.toLongOrNull() ?: 0L
                        s[dropKey] = (currentDrops + 1L).toString()
                        return@atomic "outbox_full"
                    }
                    "ok"
                }
                if (precheck != "ok") return@withOutboxContext EnqueueResult(false, precheck)

                val (grantId, peer) = resolvedPair!!
                val msgId = ByteArray(16).also(random::nextBytes)
                val cid = ByteArray(16).also(random::nextBytes).hex()
                val built = builder.sealForGrant(c, peer, grantId, address, body, lifetimeMs, msgId, cid)
                if (!built.accepted || built.request == null) {
                    return@withOutboxContext EnqueueResult(false, built.cause)
                }
                val committed = store.atomic { s ->
                    pruneIn(s, c.wall, bootHex)
                    if (grantCheck!!.resolve(s) == null) return@atomic "no_window"
                    val count = s.keys.count { it.startsWith("outbox/$receiverId/") }
                    if (count >= OUTBOX_CAP_PER_RECEIVER) {
                        val dropKey = "outbox-dropped/$receiverId"
                        s[dropKey] = ((s[dropKey]?.toLongOrNull() ?: 0L) + 1L).toString()
                        return@atomic "outbox_full"
                    }
                    val entry = OutboxEntry(
                        to = receiverId,
                        clientMsgId = built.request.clientMsgId,
                        blobHex = built.request.blobHex,
                        expiresAt = built.expiresAtMs,
                        createdAt = built.createdAtMs,
                        bootIdHex = bootHex,
                        grantId = grantId,
                        attempts = 0,
                        nextRetryElapsed = 0L
                    )
                    s["outbox/$receiverId/${built.request.clientMsgId}"] = entry.encode()
                    "accept"
                }
                if (committed == "accept") EnqueueResult(true, "accept", built.request.clientMsgId, built.expiresAtMs)
                else EnqueueResult(false, committed)
            }
        } catch (e: Rejected) {
            EnqueueResult(false, e.causeName)
        } catch (_: Exception) {
            protocol.noteUnexpectedError()
            EnqueueResult(false, "storage_or_key")
        }
    }

    private fun isTransientSendFailure(err: Throwable): Boolean = when (err) {
        is RelayHttpError -> err.status == 408 || err.status == 429 || err.status in 500..599
        is IOException -> true
        else -> false
    }

    fun flush(api: DeviceApi): FlushResult {
        if (protocol.isFailed) return FlushResult(0, 0, 0, failedStorage = true)
        var purged = 0
        val due = mutableListOf<OutboxEntry>()
        val sample = try {
            protocol.withOutboxContext { c, _ ->
                val bootHex = c.boot.toByteArray(Charsets.UTF_8).hex()
                store.atomic { s ->
                    purged += pruneIn(s, c.wall, bootHex)
                    for ((key, value) in s.entries) {
                        if (!key.startsWith("outbox/")) continue
                        val parts = key.split('/')
                        if (parts.size != 3) continue
                        val entry = OutboxEntry.decode(parts[1], parts[2], value)
                        if (c.elapsed >= entry.nextRetryElapsed) due.add(entry)
                    }
                }
                c
            }
        } catch (_: Rejected) {
            return FlushResult(0, 0, purged, failedStorage = protocol.isFailed)
        } catch (_: Exception) {
            protocol.noteUnexpectedError()
            return FlushResult(0, 0, purged, failedStorage = true)
        }

        due.sortWith(compareBy({ it.createdAt }, { it.clientMsgId }))
        var sent = 0
        var deferred = 0
        var permanentFailed = 0
        for (entry in due) {
            if (protocol.isFailed) return FlushResult(sent, deferred, purged, failedStorage = true, permanentFailed = permanentFailed)
            val key = "outbox/${entry.to}/${entry.clientMsgId}"
            val stillPresent = try {
                store.atomic { s -> key in s }
            } catch (_: Exception) {
                protocol.noteUnexpectedError()
                return FlushResult(sent, deferred, purged, failedStorage = true, permanentFailed = permanentFailed)
            }
            if (!stillPresent) continue

            val req = SignalRequest(entry.to, SignalKind.MSG, entry.clientMsgId, entry.blobHex)
            val sendError = try {
                api.send(req)
                null
            } catch (http: RelayHttpError) {
                http
            } catch (io: IOException) {
                io
            }

            if (sendError == null) {
                try {
                    store.atomic { s -> s.remove(key) }
                    sent++
                } catch (_: Exception) {
                    protocol.noteUnexpectedError()
                    return FlushResult(sent, deferred, purged, failedStorage = true, permanentFailed = permanentFailed)
                }
            } else if (isTransientSendFailure(sendError)) {
                // F1: 429, 408, 5xx, and network IO errors stay transient, back off, and keep entry until expiry.
                deferred++
                val nextAttempts = entry.attempts + 1
                val wait = backoffMs(nextAttempts).coerceAtLeast(1L)
                val updated = entry.copy(
                    attempts = nextAttempts,
                    nextRetryElapsed = sample.elapsed + wait
                )
                try {
                    store.atomic { s ->
                        if (key in s) s[key] = updated.encode()
                    }
                } catch (_: Exception) {
                    protocol.noteUnexpectedError()
                    return FlushResult(sent, deferred, purged, failedStorage = true, permanentFailed = permanentFailed)
                }
            } else {
                // F1: Permanent client errors (400, 401, 403, 404, 409, 410, 413) delete entry, count failure, never retry.
                try {
                    store.atomic { s ->
                        if (s.remove(key) != null) {
                            val permKey = "outbox-perm-failed/${entry.to}"
                            s[permKey] = ((s[permKey]?.toLongOrNull() ?: 0L) + 1L).toString()
                        }
                    }
                    permanentFailed++
                } catch (_: Exception) {
                    protocol.noteUnexpectedError()
                    return FlushResult(sent, deferred, purged, failedStorage = true, permanentFailed = permanentFailed)
                }
            }
        }
        return FlushResult(sent, deferred, purged, failedStorage = false, permanentFailed = permanentFailed)
    }

    fun syncAndFlush(api: DeviceApi): FlushResult {
        if (!protocol.isFailed) {
            try {
                syncControls(api, protocol)
            } catch (_: RelayHttpError) {
            } catch (_: IOException) {
            }
        }
        return flush(api)
    }

    fun status(receiverId: String): OutboxStatus {
        require(hexField(receiverId, 16))
        if (protocol.isFailed) {
            val (drops, perm) = runCatching {
                store.atomic {
                    (it["outbox-dropped/$receiverId"]?.toLongOrNull() ?: 0L) to
                        (it["outbox-perm-failed/$receiverId"]?.toLongOrNull() ?: 0L)
                }
            }.getOrDefault(0L to 0L)
            return OutboxStatus(0, drops, protocolFailed = true, permanentFailures = perm)
        }
        try {
            protocol.withOutboxContext { c, _ ->
                val bootHex = c.boot.toByteArray(Charsets.UTF_8).hex()
                store.atomic { s -> pruneIn(s, c.wall, bootHex) }
            }
        } catch (_: Rejected) {
        } catch (_: Exception) {
            protocol.noteUnexpectedError()
        }
        return try {
            store.atomic { s ->
                val queued = s.keys.count { it.startsWith("outbox/$receiverId/") }
                val dropped = s["outbox-dropped/$receiverId"]?.toLongOrNull() ?: 0L
                val perm = s["outbox-perm-failed/$receiverId"]?.toLongOrNull() ?: 0L
                OutboxStatus(queued, dropped, protocol.isFailed, perm)
            }
        } catch (_: Exception) {
            protocol.noteUnexpectedError()
            OutboxStatus(0, 0L, protocolFailed = true, permanentFailures = 0L)
        }
    }
}
