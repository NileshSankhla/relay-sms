package relay

import java.nio.ByteBuffer
import java.security.SecureRandom

private const val SESSION_MS = 30 * 60 * 1000L
private const val MAX_GRANT_MS = 15 * 60 * 1000L

/** End of the session authorised by the most recent local authentication. */
fun sessionDeadline(now: Long, lastAuthenticatedAt: Long?): Long? {
    if (now !in 0 until MAX_TIME || lastAuthenticatedAt == null || lastAuthenticatedAt !in 0..now) return null
    val end = lastAuthenticatedAt + SESSION_MS
    return end.takeIf { now < it && it < MAX_TIME }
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
        require(durationMs in 1..MAX_GRANT_MS)
        val end = checkNotNull(sessionDeadline(now.wall,lastAuthenticatedAt()))
        val expires = now.wall + durationMs
        require(expires <= end)
        return issue(sender,now.wall,expires,false)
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
        return issue(sender,now,now,true)
    }

    private fun issue(sender: String, issued: Long, expires: Long, close: Boolean): SignalRequest {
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
            if (close) {
                GrantLedger.closeIn(values,sender,issued)
                values[pair] = sequence.toString()
            } else {
                GrantLedger.recordIn(values,Grant(id.hex(),sender,receiver.id,sequence,issued,expires))
            }
            val payload = ByteBuffer.allocate(74).put(2).put(if (close) 2 else 1)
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
