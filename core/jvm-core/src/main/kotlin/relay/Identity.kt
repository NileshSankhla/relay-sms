package relay

import com.google.gson.Gson
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom

data class Peer(val id: String, val role: String, val signPk: String, val boxPk: String) {
    init {
        require(hexField(id,16) && role in setOf("sender","receiver"))
        require(hexField(signPk,32) && hexField(boxPk,32))
    }
    fun fingerprint(crypto: Crypto): String {
        val input = domain("fp") + signPk.bytes() + boxPk.bytes()
        val out = crypto.blake2b256(input)
        require(out.size == 32)
        return out.copyOf(16).hex()
    }
}

class KeyMissingException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

class KeyInvalidatedException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

class SigningAuthRequiredException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** Install once per installation ID, atomically. Verify the public binding before unwrapping.
 * Supply temporary private-key buffers only for the duration of useSigning()/useBox(), then erase them.
 */
interface KeyWrapper {
    fun install(peer: Peer, signingSecret: ByteArray, boxSecret: ByteArray)
    fun <T> useSigning(peer: Peer, operation: (ByteArray) -> T): T
    fun <T> useBox(peer: Peer, operation: (ByteArray) -> T): T
}

fun generateIdentity(id: String, role: String, wrapper: KeyWrapper, crypto: Crypto): Peer {
    val (signPk, signSk) = crypto.signKeypair()
    val (boxPk, boxSk) = crypto.boxKeypair()
    try {
        require(signPk.size == 32 && signSk.size == 64 && boxPk.size == 32 && boxSk.size == 32)
        return Peer(id,role,signPk.hex(),boxPk.hex()).also { wrapper.install(it,signSk,boxSk) }
    } finally { signSk.fill(0); boxSk.fill(0) }
}

data class PairQr(val peer: Peer, val origin: String, val label: String, val nonce: String) {
    init {
        val uri = URI(origin)
        require(uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.query == null &&
                uri.fragment == null && uri.rawPath.isEmpty() && (uri.port == -1 || uri.port in 1..65535))
        require(label.codePointCount(0,label.length) in 1..32 &&
                label.codePoints().noneMatch { Character.isISOControl(it) || it in 0xd800..0xdfff })
        require(hexField(nonce,16))
    }
    fun encode(): ByteArray {
        val obj = linkedMapOf("v" to 2, "role" to peer.role, "id" to peer.id, "sign_pk" to peer.signPk,
            "box_pk" to peer.boxPk, "origin" to origin, "label" to label, "nonce" to nonce)
        return Gson().toJson(obj).toByteArray(Charsets.UTF_8).also { require(it.size <= 1024) }
    }
    companion object {
        fun decode(bytes: ByteArray): PairQr {
            require(bytes.size <= 1024)
            val fields = mutableMapOf<String,String>()
            val keys = setOf("v","role","id","sign_pk","box_pk","origin","label","nonce")
            JsonReader(StringReader(strictText(bytes))).use { r ->
                r.strictness = Strictness.STRICT
                r.beginObject()
                while (r.hasNext()) {
                    val key = r.nextName()
                    require(key in keys && key !in fields)
                    require(r.peek() == if (key == "v") JsonToken.NUMBER else JsonToken.STRING)
                    fields[key] = r.nextString()
                }
                r.endObject()
                require(r.peek() == JsonToken.END_DOCUMENT && fields.keys == keys && fields["v"] == "2")
            }
            fun value(k: String) = fields.getValue(k)
            return PairQr(Peer(value("id"),value("role"),value("sign_pk"),value("box_pk")),
                value("origin"),value("label"),value("nonce"))
        }
    }
}

data class Confirmation(val nonceHash: String,val selfFp: String,val peerFp: String) {
    fun matches(other: Confirmation) =
        nonceHash == other.nonceHash && selfFp == other.peerFp && peerFp == other.selfFp
}

class Pairing(private val self: PairQr, private val store: StateStore, private val crypto: Crypto) {
    private var pending: PairQr? = null
    private var challenge: String? = null
    fun start(): PairQr {
        require(self.peer.role == "sender")
        pending = null
        challenge = ByteArray(16).also { SecureRandom().nextBytes(it) }.hex()
        return self.copy(nonce=challenge!!)
    }
    fun inspect(encoded: ByteArray): PairQr {
        pending = null
        val qr = PairQr.decode(encoded)
        require(qr.origin == self.origin && qr.peer.id != self.peer.id && qr.peer.role != self.peer.role)
        if (self.peer.role == "sender") require(qr.nonce == challenge)
        pending = qr
        return qr
    }
    /** Called after the human confirms the displayed fingerprint. */
    fun confirm(displayed: String): Pair<PairQr,Confirmation> {
        val qr = checkNotNull(pending)
        require(qr.peer.fingerprint(crypto) == displayed)
        store.atomic { s ->
            require("retired/${qr.peer.id}" !in s)
            val key = "pin/${qr.peer.id}"
            val binding = qr.peer.role + ":" + qr.peer.signPk + ":" + qr.peer.boxPk
            require(s[key] == null || s[key] == binding)
            s[key] = binding
        }
        pending = null; challenge = null
        return self.copy(nonce=qr.nonce) to Confirmation(
            MessageDigest.getInstance("SHA-256").digest(qr.nonce.bytes()).hex(),self.peer.fingerprint(crypto),displayed)
    }
}
