package relay

import com.google.gson.Gson
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.StringReader
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import java.util.Base64

interface ControlApi {
    fun listControls(): List<Control>
    fun acknowledge(ids: List<String>)
}

enum class SignalKind(val wire: String) { MSG("msg"), WINDOW("window"), ACK("ack") }
data class MailMetadata(val id: String, val from: String, val kind: String)
data class MailList(val blobs: List<MailMetadata>, val controls: List<Control>)
data class Signal(val metadata: MailMetadata, val blobHex: String)
/** Repeat the same request after a transport failure so the relay can deduplicate it. */
class SignalRequest internal constructor(val to: String, val kind: SignalKind, val clientMsgId: String, val blobHex: String) {
    init {
        require(hexField(to,16) && hexField(clientMsgId,16))
        requireBlobHex(kind.wire,blobHex)
    }
}

interface DeviceApi : ControlApi {
    fun enroll(invite: String, credentialHash: String): String
    fun pushToken(token: String)
    fun confirm(peerId: String, confirmation: Confirmation)
    fun list(): MailList
    fun fetch(metadata: MailMetadata): Signal
    fun ack(id: String)
    fun send(signal: SignalRequest)
    fun checkHealth(): Boolean = true
    override fun listControls() = list().controls
}

/** A successful acknowledgement means every listed record was durably applied first. */
fun syncControls(api: ControlApi, core: Protocol) {
    for (batch in api.listControls().chunked(50)) {
        val applied = batch.filter { core.control(it) }.map { it.id }
        if (applied.isNotEmpty()) api.acknowledge(applied)
    }
}

class RelayHttpError(val status: Int) : IOException("Relay request failed with HTTP $status")

internal fun requireBlobHex(kind: String, hex: String) {
    require(hex.length % 2 == 0 && hex.all { it in '0'..'9' || it in 'a'..'f' } && hex.startsWith("02"))
    val byteLength = hex.length / 2
    when (kind) {
        "msg" -> require(byteLength in 218..8474)
        "window", "ack" -> require(byteLength == 187)
        else -> throw IllegalArgumentException("Unsupported kind: $kind")
    }
}
internal fun validToken(token: String) = token.length in 1..2048 && token.all { it in '!'..'~' }

class HttpsControlApi(private val mount: URI, private val credential: () -> ByteArray) : DeviceApi {
    init {
        require(mount.scheme == "https" && mount.host != null && mount.userInfo == null &&
            mount.query == null && mount.fragment == null && mount.path.endsWith("/"))
    }

    private fun request(path: String, params: Map<String,Any>, authenticated: Boolean = true): ByteArray {
        val body = Gson().toJson(params).toByteArray(Charsets.UTF_8)
        require(body.size <= if (path=="mailbox/send") 17500 else 4096)
        val conn = mount.resolve("v2/$path").toURL().openConnection() as HttpsURLConnection
        try {
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.requestMethod = "POST"
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(body.size)
            conn.setRequestProperty("Content-Type","application/json")
            if (authenticated) {
                val raw=credential()
                try {
                    require(raw.size==32)
                    conn.setRequestProperty("Authorization","Bearer "+Base64.getUrlEncoder().withoutPadding().encodeToString(raw))
                } finally { raw.fill(0) }
            }
            conn.outputStream.use { it.write(body) }
            val status = conn.responseCode
            if (status != 200) throw RelayHttpError(status)
            require(conn.contentType?.substringBefore(';')?.trim()?.equals("application/json",true)==true)
            return conn.inputStream.use { input -> readBoundedBytes(input, 1_048_576) }
        } finally { conn.disconnect() }
    }

    private fun ok(path: String, fields: Map<String,Any>) = parse(request(path,fields)) {
        beginObject()
        require(nextName()=="ok" && peek()==JsonToken.BOOLEAN && nextBoolean())
        endObject()
    }

    override fun enroll(invite: String, credentialHash: String): String {
        require(hexField(invite,32) && hexField(credentialHash,32))
        return parse(request("enroll", mapOf("invite" to invite,"credential_hash" to credentialHash),false)) {
            fields(setOf("id")).getValue("id").also { require(hexField(it,16)) }
        }
    }
    override fun pushToken(token: String) {
        require(validToken(token))
        ok("push-token",mapOf("token" to token))
    }
    override fun confirm(peerId: String, confirmation: Confirmation) {
        require(hexField(peerId,16) && hexField(confirmation.nonceHash,32) &&
            hexField(confirmation.selfFp,16) && hexField(confirmation.peerFp,16))
        ok("pair/confirm",mapOf("peer_id" to peerId,"nonce_hash" to confirmation.nonceHash,
            "self_fp" to confirmation.selfFp,"peer_fp" to confirmation.peerFp))
    }
    override fun list() = parseList(request("mailbox/list",emptyMap()))
    override fun ack(id: String) {
        require(hexField(id,16))
        ok("mailbox/ack",mapOf("id" to id))
    }
    override fun acknowledge(ids: List<String>) {
        require(ids.size<=50 && ids.all { hexField(it,16) })
        ok("mailbox/control-ack",mapOf("ids" to ids))
    }
    override fun send(signal: SignalRequest) = ok("mailbox/send",mapOf("to" to signal.to,"kind" to signal.kind.wire,
        "client_msg_id" to signal.clientMsgId,"blob" to signal.blobHex))

    override fun checkHealth(): Boolean {
        val conn = mount.resolve("health").toURL().openConnection() as HttpsURLConnection
        return try {
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.requestMethod = "GET"
            conn.connectTimeout = 5000
            conn.readTimeout = 5000
            if (conn.responseCode != 200) return false
            val bytes = conn.inputStream.use { input -> readBoundedBytes(input, 4096) }
            parse(bytes) {
                beginObject()
                require(nextName() == "ok" && peek() == JsonToken.BOOLEAN && nextBoolean())
                endObject()
                true
            }
        } finally {
            conn.disconnect()
        }
    }

    override fun fetch(metadata: MailMetadata): Signal {
        require(SignalKind.entries.any { it.wire==metadata.kind } && hexField(metadata.id,16) && hexField(metadata.from,16))
        return parse(request("mailbox/fetch",mapOf("id" to metadata.id))) {
            val values = fields(setOf("id","from","kind","blob"))
            require(metadata == metadataFrom(values))
            Signal(metadata,values.getValue("blob").also { requireBlobHex(metadata.kind, it) })
        }
    }

    internal companion object {
        private fun <T> parse(bytes: ByteArray, read: JsonReader.() -> T): T {
            try {
                return JsonReader(StringReader(strictText(bytes))).use { r ->
                    r.strictness=Strictness.STRICT
                    val result = r.read()
                    require(r.peek()==JsonToken.END_DOCUMENT)
                    result
                }
            } catch (_: Exception) { throw IOException("Invalid relay response") }
        }

        private fun JsonReader.fields(required: Set<String>): Map<String,String> {
            val values = mutableMapOf<String,String>()
            beginObject()
            while (hasNext()) {
                val key = nextName()
                require(key in required && key !in values)
                require(peek() == if (key=="issued_at_ms") JsonToken.NUMBER else JsonToken.STRING)
                values[key]=nextString()
            }
            endObject()
            require(values.keys==required)
            return values
        }
        private fun metadataFrom(values: Map<String,String>): MailMetadata {
            val row = MailMetadata(values.getValue("id"),values.getValue("from"),values.getValue("kind"))
            require(hexField(row.id,16) && hexField(row.from,16) && row.kind in setOf("msg","window","ack"))
            return row
        }
        internal fun parseControls(bytes: ByteArray) = parseList(bytes).controls
        internal fun parseList(bytes: ByteArray): MailList = parse(bytes) {
            val blobs = mutableListOf<MailMetadata>()
            val controls = mutableListOf<Control>()
            val seen = mutableSetOf<String>()
            beginObject()
            while (hasNext()) {
                val key = nextName()
                require(key in setOf("blobs","control") && seen.add(key))
                beginArray()
                while (hasNext()) {
                    if (key=="blobs") {
                        blobs.add(metadataFrom(fields(setOf("id","from","kind"))))
                    } else {
                        val values = fields(setOf("id","type","peer","issued_at_ms"))
                        val record = Control(values.getValue("id"),values.getValue("type"),values.getValue("peer"),
                            values.getValue("issued_at_ms").toLong())
                        require(hexField(record.id,16) && hexField(record.peer,16) &&
                            record.type in setOf("close","peer_revoked") && record.issuedAt in 0 until MAX_TIME)
                        controls.add(record)
                    }
                }
                endArray()
            }
            endObject()
            require(seen.size==2 && blobs.size<=200)
            require(blobs.map { it.id }.toSet().size==blobs.size)
            require(controls.map { it.id }.toSet().size==controls.size)
            MailList(blobs,controls)
        }
    }
}
