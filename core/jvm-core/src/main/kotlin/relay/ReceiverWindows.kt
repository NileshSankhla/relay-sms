package relay

import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * End of the local authorization horizon for the most recent biometric authentication.
 * Removes the legacy 30-minute session ceiling while still requiring valid prior authentication.
 */
fun sessionDeadline(now: Long, lastAuthenticatedAt: Long?): Long? {
    if (now !in 0 until MAX_TIME || lastAuthenticatedAt == null || lastAuthenticatedAt !in 0..now) return null
    return minOf(ALWAYS_ON_EXPIRY - 1L, now + MAX_TIMED_GRANT_MS)
}

class ReceiverWindows(private val receiver: Peer, private val keys: KeyWrapper,
                      private val state: StateStore, private val clock: Clock,
                      private val crypto: Crypto,
                      private val lastAuthenticatedAt: () -> Long?,
                      private val random: SecureRandom = SecureRandom()) {
    init { require(receiver.role=="receiver") }

    fun openOrExtend(sender: String, durationMs: Long): SignalRequest {
        val now = clock.sample()
        require(now.automatic && now.wall in 0 until MAX_TIME)
        require(durationMs in 1..MAX_TIMED_GRANT_MS)
        val end = checkNotNull(sessionDeadline(now.wall,lastAuthenticatedAt()))
        val expires = now.wall + durationMs
        require(expires <= end && expires < ALWAYS_ON_EXPIRY)
        return issue(sender,now.wall,expires,1)
    }

    fun openAlwaysOn(sender: String): SignalRequest {
        val now = clock.sample()
        require(now.automatic && now.wall in 0 until MAX_TIME)
        checkNotNull(sessionDeadline(now.wall,lastAuthenticatedAt()))
        return issue(sender,now.wall,ALWAYS_ON_EXPIRY,3)
    }

    /** Locally close the receiver ledger for [sender] without unwrapping any key (Q2). */
    fun closeLocal(sender: String) {
        val now = clock.sample().wall
        require(hexField(sender, 16) && now in 0 until MAX_TIME)
        state.atomic { values -> GrantLedger.closeIn(values, sender, now) }
    }

    fun close(sender: String): SignalRequest {
        val now = clock.sample().wall
        require(now in 0 until MAX_TIME)
        return issue(sender,now,now,2)
    }

    private fun issue(sender: String, issued: Long, expires: Long, type: Int): SignalRequest {
        require(type in 1..3)
        val next = state.atomic { values ->
            val binding = "${receiver.id}/${receiver.role}/${receiver.fingerprint(crypto)}"
            check(values["installation"] == binding)
            val peer = pin(values,sender)
            require(peer.role == "sender")
            val pair = "issued/$sender/${receiver.id}"
            val previous = values[pair]?.toULong() ?: 0uL
            check(previous != ULong.MAX_VALUE)
            val sequence = previous + 1uL
            val id = ByteArray(16).also(random::nextBytes)
            if (type == 2) {
                GrantLedger.closeIn(values,sender,issued)
                values[pair] = sequence.toString()
            } else {
                // Close any prior unclosed grant whose expiry would outlive or tie the replacement
                // (Always-On or longer/equal timed window) so GrantLedger.purge() cannot resurrect it.
                values.entries.filter { it.key.startsWith("grant/") }.forEach { entry ->
                    val existing = Grant.unpack(entry.key.substringAfter('/'), entry.value)
                    if (existing.sender == sender && existing.receiver == receiver.id &&
                        existing.closed == null && issued <= existing.expires &&
                        (existing.isAlwaysOn || expires <= existing.expires)
                    ) {
                        entry.setValue(existing.copy(closed = issued).packed())
                    }
                }
                GrantLedger.recordIn(values,Grant(id.hex(),sender,receiver.id,sequence,issued,expires))
            }
            val payload = ByteBuffer.allocate(74).put(2).put(type.toByte())
                .put(id).put(receiver.id.bytes()).put(sender.bytes()).putLong(sequence.toLong())
                .putLong(issued).putLong(expires).array()
            peer to payload
        }
        // A failed seal cannot undo a receiver's committed local close.
        val blob = signControlEnvelope(receiver,next.first,keys,crypto,"window",next.second)
        val clientId = ByteArray(16).also(random::nextBytes).hex()
        return SignalRequest(sender,SignalKind.WINDOW,clientId,blob.hex())
    }
}

internal fun signControlEnvelope(from: Peer, to: Peer, keys: KeyWrapper, crypto: Crypto, kind: String, payload: ByteArray): ByteArray {
    require(kind == "window" || kind == "ack")
    require(payload.size == 74)
    val toSign = domain(kind) + payload
    var inner: ByteArray? = null
    try {
        val signature = keys.useSigning(from) { secret ->
            crypto.signDetached(toSign,secret)
        }
        require(signature.size == 64)
        inner = payload + signature
        val sealed = crypto.boxSeal(inner,to.boxPk.bytes())
        return byteArrayOf(2) + sealed
    } finally {
        toSign.fill(0)
        inner?.fill(0)
    }
}
