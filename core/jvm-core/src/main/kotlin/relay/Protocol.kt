package relay

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

const val CLOCK_TOLERANCE_MS = 2_000L
const val MIN_MSG_LIFETIME_MS = 2 * 60 * 1000L
const val DEFAULT_MSG_LIFETIME_MS = 15 * 60 * 1000L
const val MAX_MSG_LIFETIME_MS = 15 * 60 * 1000L
private const val WINDOW_FRESHNESS_PAST_MS = 30 * 60 * 1000L
private const val ACTIVE_GRANT_PREFIX = "active-grant/"

/** Read wall and elapsed clocks back to back. The boot identifier changes at every reboot. */
data class ClockSample(val wall: Long,val elapsed: Long,val boot: String,val automatic: Boolean,val hasRole: Boolean)
fun interface Clock { fun sample(): ClockSample }
data class Control(val id: String,val type: String,val peer: String,val issuedAt: Long)

/** Validated message delivered at most once. Plaintext arrays are cleared when the sink returns. */
class ReceivedMessage internal constructor(
    val senderId: String,
    val messageId: String,
    val grantId: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val flags: Int,
    val address: ByteArray,
    val body: ByteArray
) {
    internal fun clear() {
        address.fill(0)
        body.fill(0)
    }
}

fun interface PlaintextSink {
    fun accept(message: ReceivedMessage)
}

internal class Rejected(val causeName: String): Exception()
private fun demand(value: Boolean,cause: String) { if (!value) throw Rejected(cause) }
private fun ByteBuffer.id() = ByteArray(16).also { get(it) }.hex()
private fun ByteBuffer.time() = long.also { demand(it in 0 until MAX_TIME,"time") }
private data class Active(
    val id: String,
    val seq: ULong,
    val opened: ClockSample,
    val deadline: Long,
    val expiry: Long,
    val alwaysOn: Boolean,
    val closeGeneration: String?
) {
    fun encode(): String {
        val bootHex = opened.boot.toByteArray(Charsets.UTF_8).hex()
        val closedGenHex = closeGeneration?.toByteArray(Charsets.UTF_8)?.hex() ?: ""
        val alwaysOnFlag = if (alwaysOn) "1" else "0"
        return listOf(id, seq.toString(), opened.wall, bootHex, opened.elapsed, expiry, alwaysOnFlag, closedGenHex)
            .joinToString(":")
    }

    override fun toString(): String = "Active(id=${id.take(8)}, seq=$seq, alwaysOn=$alwaysOn)"

    companion object {
        fun decode(encoded: String): Active {
            val p = encoded.split(':')
            require(p.size == 8)
            val grantId = p[0].also { require(hexField(it, 16)) }
            val seq = p[1].toULong().also { require(it > 0uL) }
            val openedWall = p[2].toLong().also { require(it in 0 until MAX_TIME) }
            val bootId = strictText(p[3].bytes()).also { require(it.isNotEmpty()) }
            val openedElapsed = p[4].toLong().also { require(it >= 0L) }
            val expiry = p[5].toLong().also { require(it in 0 until MAX_TIME) }
            val alwaysOn = when (p[6]) {
                "1" -> true
                "0" -> false
                else -> throw IllegalArgumentException("Invalid alwaysOn flag")
            }
            val closeGeneration = p[7].takeIf { it.isNotEmpty() }?.let { strictText(it.bytes()) }
            val deadline = if (alwaysOn) {
                require(expiry == ALWAYS_ON_EXPIRY && openedWall < expiry)
                Long.MAX_VALUE
            } else {
                require(expiry != ALWAYS_ON_EXPIRY && expiry > openedWall)
                Math.addExact(openedElapsed, expiry - openedWall)
            }
            val opened = ClockSample(openedWall, openedElapsed, bootId, automatic = true, hasRole = true)
            return Active(grantId, seq, opened, deadline, expiry, alwaysOn, closeGeneration)
        }
    }
}
internal fun pin(state: Map<String,String>,id: String): Peer {
    val parts=state["pin/$id"]?.split(':') ?: throw Rejected("pin")
    check(parts.size==3)
    return Peer(id,parts[0],parts[1],parts[2])
}

/** Verification and message pipeline. Plaintext is only handed once to PlaintextSink and cleared. */
class Protocol(private val self: Peer,private val vault: KeyWrapper,private val store: StateStore,private val clock: Clock,private val crypto: Crypto) {
    private val active=mutableMapOf<String,Active>()
    private var last: ClockSample?=null
    @Volatile private var failed=false
    @Volatile private var repairRequired=false
    val isFailed: Boolean get() = failed
    val isRepairRequired: Boolean get() = repairRequired
    private val localFingerprint = self.fingerprint(crypto)
    init {
        store.atomic { s ->
            val installation="${self.id}/${self.role}/$localFingerprint"
            require(s["installation"]==null || s["installation"]==installation)
            s["installation"]=installation
            if (self.role == "sender") {
                loadActiveGrantsIn(s)
            }
        }
    }
    private fun purgeOutboxIn(s: MutableMap<String,String>, peerId: String? = null) {
        if (peerId == null) s.keys.removeIf { it.startsWith("outbox/") }
        else s.keys.removeIf { it.startsWith("outbox/$peerId/") }
    }
    private fun stillActiveIn(receiver: String, s: Map<String,String>, window: Active): Boolean =
        "pin/$receiver" in s &&
            s["seq/$receiver"] == window.seq.toString() &&
            s["closed-generation/$receiver"] == window.closeGeneration

    private fun stillActive(receiver: String, s: Map<String,String>): Boolean =
        active[receiver]?.let { stillActiveIn(receiver, s, it) } ?: false

    private fun loadActiveGrantsIn(s: MutableMap<String,String>) {
        val iter = s.entries.iterator()
        while (iter.hasNext()) {
            val (key, value) = iter.next()
            if (!key.startsWith(ACTIVE_GRANT_PREFIX)) continue
            val receiverId = key.removePrefix(ACTIVE_GRANT_PREFIX)
            require(hexField(receiverId, 16))
            val loaded = Active.decode(value)
            if (stillActiveIn(receiverId, s, loaded)) {
                active[receiverId] = loaded
            } else {
                iter.remove()
            }
        }
    }

    private fun isClockOutOfTolerance(reference: ClockSample, current: ClockSample): Boolean {
        if (reference.boot != current.boot) return true
        val wallDelta = current.wall - reference.wall
        val elapsedDelta = current.elapsed - reference.elapsed
        val tolerated = (wallDelta - CLOCK_TOLERANCE_MS)..(wallDelta + CLOCK_TOLERANCE_MS)
        return elapsedDelta < 0 || elapsedDelta !in tolerated
    }

    private fun observe(): ClockSample {
        check(!failed)
        val c=clock.sample()
        val roleLost = self.role=="sender" && !c.hasRole
        if (!c.automatic || c.wall !in 0 until MAX_TIME || c.elapsed<0 || c.boot.isEmpty() || roleLost) {
            // Pause without destroying persisted active grants or outbox entries.
            last=null
            throw Rejected("clock_or_role")
        }
        val old=last
        last=c
        val jumpedSinceLast = old != null && isClockOutOfTolerance(old, c)

        val expiredPeers = mutableListOf<String>()
        val jumpedTimedPeers = mutableListOf<String>()
        val iter = active.entries.iterator()
        while (iter.hasNext()) {
            val (peerId, entry) = iter.next()
            if (entry.alwaysOn) {
                if (c.wall >= entry.expiry) {
                    iter.remove()
                    expiredPeers.add(peerId)
                }
            } else {
                if (jumpedSinceLast || isClockOutOfTolerance(entry.opened, c)) {
                    iter.remove()
                    jumpedTimedPeers.add(peerId)
                } else if (c.elapsed >= entry.deadline || c.wall >= entry.expiry) {
                    iter.remove()
                    expiredPeers.add(peerId)
                }
            }
        }

        val hasActiveAlwaysOn = active.values.any { it.alwaysOn }
        val throwClockJump = jumpedTimedPeers.isNotEmpty() || (jumpedSinceLast && !hasActiveAlwaysOn)
        val purgeAllOutbox = self.role == "sender" && jumpedSinceLast && !hasActiveAlwaysOn
        val staleGrantPeers = expiredPeers + jumpedTimedPeers

        if (staleGrantPeers.isNotEmpty() || purgeAllOutbox || (self.role == "sender" && jumpedTimedPeers.isNotEmpty())) {
            store.atomic { s ->
                for (peerId in staleGrantPeers) {
                    s.remove("$ACTIVE_GRANT_PREFIX$peerId")
                }
                if (purgeAllOutbox) {
                    purgeOutboxIn(s)
                } else if (self.role == "sender") {
                    for (peerId in jumpedTimedPeers) {
                        purgeOutboxIn(s, peerId)
                    }
                }
            }
        }
        if (throwClockJump) {
            throw Rejected("clock_jump")
        }
        return c
    }
    @Synchronized fun ready(peer: String): Boolean = try {
        observe()
        store.atomic { s -> stillActive(peer,s) }
    } catch (_: Rejected) { false } catch (_: Exception) { failed=true; active.clear(); false }

    @Synchronized fun verify(kind: String,blob: ByteArray): String = verifyInternal(kind,blob,null)

    @Synchronized fun receiveMessage(blob: ByteArray, sink: PlaintextSink): String = verifyInternal("msg",blob,sink)

    private fun verifyInternal(kind: String, blob: ByteArray, sink: PlaintextSink?): String {
        var delivered: ReceivedMessage? = null
        try {
            val c=observe()
            val limit=when(kind) {"msg"->8474; "window","ack"->187; else->throw Rejected("family")}
            demand(if(kind=="msg") blob.size in 218..limit else blob.size==limit,"size")
            demand(blob[0].toInt()==2,"version")
            val sealed=blob.copyOfRange(1,blob.size)
            var inner: ByteArray? = null
            try {
                inner = vault.useBox(self) { sk -> crypto.boxSealOpen(sealed,self.boxPk.bytes(),sk) } ?: throw Rejected("seal")
                val length=inner.size-64
                val offset=when(kind) {"msg"->2; "window"->18; else->26}
                demand(length>=offset+16,"length")
                val peerId=inner.copyOfRange(offset,offset+16).hex()
                // Select exactly one pinned key; never try other pins or domains on a failure.
                val outcome=store.atomic { s ->
                    val peer=pin(s,peerId)
                    val signed=domain(kind)+inner.copyOfRange(0,length)
                    val sig=inner.copyOfRange(length,inner.size)
                    try { demand(crypto.verifyDetached(sig,signed,peer.signPk.bytes()),"signature") }
                    finally { signed.fill(0) }
                    val p=ByteBuffer.wrap(inner,0,length).slice()
                    demand(p.get().toInt()==2,"version")
                    val type=p.get().toInt()
                    when(kind) {
                        "msg" -> { delivered = checkMessage(s,p,type,peer,c,sink!=null); null }
                        "ack" -> { checkAck(s,p,type,peer,c); null }
                        else -> checkWindow(s,p,type,peer,c)
                    }
                }
                if (kind=="window") {
                    val nextWindow = outcome
                    if (nextWindow==null) active.remove(peerId) else active[peerId]=nextWindow
                }
            } finally {
                inner?.fill(0)
            }
        } catch(e: Rejected) {
            delivered?.clear()
            return e.causeName
        } catch(_: KeyMissingException) {
            delivered?.clear()
            failed=true
            repairRequired=true
            active.clear()
            return "storage_or_key"
        } catch(_: KeyInvalidatedException) {
            delivered?.clear()
            failed=true
            repairRequired=true
            active.clear()
            return "storage_or_key"
        } catch(_: Exception) {
            delivered?.clear()
            failed=true
            active.clear()
            return "storage_or_key"
        }
        if (kind=="msg" && sink!=null && delivered!=null) {
            val fired = AtomicBoolean(false)
            var sinkThrew = false
            try {
                if (fired.compareAndSet(false,true)) sink.accept(delivered!!)
            } catch (_: Throwable) {
                // F2: Delivery is at most once after replay commit; never log exception message.
                sinkThrew = true
            } finally {
                delivered!!.clear()
            }
            if (sinkThrew) return "sink_failed"
        } else {
            delivered?.clear()
        }
        return "accept"
    }

    private fun checkMessage(s: MutableMap<String,String>,p: ByteBuffer,type: Int,peer: Peer,c: ClockSample,extract: Boolean): ReceivedMessage? {
        demand(type==1 && self.role=="receiver" && peer.role=="sender","family")
        demand(p.remaining()>=103,"length")
        val sender=p.id();val receiver=p.id();val msg=p.id();val grant=p.id()
        val created=p.time();val expiry=p.time()
        demand(receiver==self.id && p.id()==localFingerprint,"recipient")
        val flags=p.get().toInt() and 255
        demand(flags and 3==flags,"flags")
        demand(expiry-created in 1..900000,"lifetime")
        demand(created<=c.wall+120000 && c.wall<=expiry+120000,"freshness")
        val a=p.short.toInt() and 65535
        demand(a<=64 && p.remaining()>=a+4,"address_length")
        fun text(n: Int): ByteArray? {
            val pos=p.position()
            val slice=p.slice().also { it.limit(n) }
            val copy = if (extract) ByteArray(n).also { slice.get(it) } else null
            try {
                if (copy != null) decodeStrictUtf8(copy,0,n)
                else Charsets.UTF_8.newDecoder().decode(slice)
            } catch(_: java.nio.charset.CharacterCodingException) {
                copy?.fill(0)
                throw Rejected("utf8")
            }
            p.position(pos+n)
            return copy
        }
        val addressBytes = text(a)
        try {
            val b=p.int
            demand(b in 0..8192,"body_length")
            demand(p.remaining()==b,"length")
            val bodyBytes = text(b)
            try {
                val g=Grant.unpack(grant,s["grant/$grant"]?:throw Rejected("grant"))
                demand(g.sender==sender && g.receiver==receiver,"grant_pair")
                demand(created in g.issued..minOf(g.expires,g.closed?:g.expires),"consent")
                demand("seen/$msg" !in s,"replay")
                s["seen/$msg"]=(expiry+120000).toString()
                return if (extract) ReceivedMessage(sender,msg,grant,created,expiry,flags,addressBytes!!,bodyBytes!!) else null
            } catch (t: Throwable) {
                bodyBytes?.fill(0)
                throw t
            }
        } catch (t: Throwable) {
            addressBytes?.fill(0)
            throw t
        }
    }

    private fun checkWindow(s: MutableMap<String,String>,p: ByteBuffer,type: Int,peer: Peer,c: ClockSample): Active? {
        demand(p.remaining()==72,"length")
        demand(self.role=="sender" && peer.role=="receiver" && type in 1..3,"family")
        val grant=p.id();val receiver=p.id();val sender=p.id();val seq=p.long.toULong()
        val issued=p.time();val expiry=p.time()
        demand(sender==self.id && receiver==peer.id,"pair_or_seq")
        if(type==2)demand(expiry==issued,"close_expiry")
        val high="seq/$receiver"
        demand(seq>(s[high]?.toULong()?:0uL),"old_seq")
        if(type==2){
            purgeOutboxIn(s,peer.id)
            s.remove("$ACTIVE_GRANT_PREFIX$receiver")
            s[high]=seq.toString()
            return null
        }
        val alwaysOn = type == 3
        if (alwaysOn) {
            demand(expiry == ALWAYS_ON_EXPIRY && issued < expiry && c.wall < expiry, "grant_span")
        } else {
            demand(expiry-issued in 1..MAX_TIMED_GRANT_MS,"grant_span")
            demand(issued in (c.wall-WINDOW_FRESHNESS_PAST_MS)..(c.wall+120000) && expiry>c.wall,"freshness")
        }
        demand(issued>=(s["cutoff/$receiver"]?.toLong()?:0),"cutoff")
        val deadline = if (alwaysOn) Long.MAX_VALUE else Math.addExact(c.elapsed,expiry-c.wall)
        val nextActive = Active(grant,seq,c,deadline,expiry,alwaysOn,s["closed-generation/$receiver"])
        s[high]=seq.toString()
        s["$ACTIVE_GRANT_PREFIX$receiver"] = nextActive.encode()
        return nextActive
    }

    private fun checkAck(s: MutableMap<String,String>,p: ByteBuffer,type: Int,peer: Peer,c: ClockSample) {
        demand(p.remaining()==72,"length")
        demand(self.role=="receiver" && peer.role=="sender" && type==3,"family")
        val gid=p.id();val seq=p.long.toULong();val sender=p.id();val receiver=p.id()
        val accepted=p.time();val until=p.time()
        val g=Grant.unpack(gid,s["grant/$gid"]?:throw Rejected("grant"))
        demand(sender==g.sender && receiver==self.id && receiver==g.receiver && g.seq==seq,"ack")
        demand(g.closed==null && c.wall<=g.expires && accepted<=c.wall+120000 &&
                accepted in g.issued..until && until<=g.expires,"ack")
        val key="ack/$sender/$gid/$seq"
        demand(key !in s,"replay");s[key]=until.toString()
    }

    /** A readiness acknowledgement is display metadata. It never authorizes a window. */
    @Synchronized fun acknowledgement(receiver: String): ByteArray? = try {
        observe()
        val grant=active[receiver]
        if(grant==null) null else store.atomic { s ->
            if(!stillActive(receiver,s))return@atomic null
            val peer=pin(s,receiver)
            val bytes=ByteBuffer.allocate(74).put(2).put(3).put(grant.id.bytes()).putLong(grant.seq.toLong())
                .put(self.id.bytes()).put(receiver.bytes()).putLong(grant.opened.wall).putLong(grant.expiry).array()
            signControlEnvelope(self,peer,vault,crypto,"ack",bytes)
        }
    } catch(_: Rejected){null} catch(_: KeyMissingException){failed=true;repairRequired=true;active.clear();null} catch(_: KeyInvalidatedException){failed=true;repairRequired=true;active.clear();null} catch(_: Exception){failed=true;active.clear();null}

    /** Keep the returned immutable request for retries. */
    fun readinessSignal(receiver: String): SignalRequest? {
        val blob = acknowledgement(receiver) ?: return null
        val clientId = ByteArray(16).also(SecureRandom()::nextBytes).hex()
        return SignalRequest(receiver,SignalKind.ACK,clientId,blob.hex())
    }

    /** Internal synchronized sender helpers used by MessageBuilder and Outbox. */
    internal data class SealPrepared(val clock: ClockSample, val grantId: String, val peer: Peer)

    @Synchronized internal fun <T> withOutboxContext(
        requireActiveFor: String? = null,
        block: (ClockSample, GrantCheck?) -> T
    ): T {
        val c = observe()
        val check = if (requireActiveFor == null) null else GrantCheck(requireActiveFor) { s ->
            if (!stillActive(requireActiveFor, s)) null
            else active[requireActiveFor]!!.id to pin(s, requireActiveFor).also { require(it.role == "receiver") }
        }
        return block(c, check)
    }

    internal class GrantCheck(val receiverId: String, val resolve: (MutableMap<String,String>) -> Pair<String, Peer>?)

    @Synchronized internal fun noteUnexpectedError() {
        failed = true
        active.clear()
    }

    @Synchronized fun noteRepairError() {
        failed = true
        repairRequired = true
        active.clear()
    }

    /** Locally unpair peer: remove pin, revoke outbox entries, and advance cutoff. */
    @Synchronized fun unpair(peerId: String): Boolean {
        if (!hexField(peerId, 16)) return false
        return try {
            val now = observe().wall
            store.atomic { s ->
                s.remove("pin/$peerId")
                s.keys.removeIf { it.startsWith("ack/$peerId/") }
                if (self.role == "receiver") {
                    s.entries.removeIf { (key, value) ->
                        key.startsWith("grant/") && Grant.unpack(key.substringAfter('/'), value).sender == peerId
                    }
                }
                if (self.role == "sender") {
                    s["cutoff/$peerId"] = maxOf(now, s["cutoff/$peerId"]?.toLong() ?: 0).toString()
                    purgeOutboxIn(s, peerId)
                    s.remove("$ACTIVE_GRANT_PREFIX$peerId")
                }
                s["closed-generation/$peerId"] = "local-unpair-$now"
            }
            active.remove(peerId)
            true
        } catch (_: Rejected) { false } catch (_: Exception) { failed = true; active.clear(); false }
    }

    /** Return true (acknowledgeable) only after commit. Re-delivery preserves the first local cutoff. */
    @Synchronized fun control(record: Control): Boolean {
        if(!hexField(record.id,16) || !hexField(record.peer,16) || record.issuedAt !in 0 until MAX_TIME ||
            record.type !in setOf("close","peer_revoked"))return false
        return try {
            val now=observe().wall
            val applied=store.atomic { s ->
                val marker="control/${record.id}"
                val value="${record.type}:${record.peer}:${record.issuedAt}"
                if(marker in s){demand(s[marker]==value,"control_conflict");return@atomic false}
                val id=record.peer
                if(record.type=="peer_revoked"){
                    if(s.remove("pin/$id")!=null)s["retired/$id"]="1"
                    s.keys.removeIf { it.startsWith("ack/$id/") }
                }
                if (self.role=="receiver") {
                    if (record.type=="close") GrantLedger.closeIn(s,id,now)
                    else s.entries.removeIf { (key,value) ->
                        key.startsWith("grant/") && Grant.unpack(key.substringAfter('/'),value).sender==id
                    }
                }
                if(self.role=="sender") {
                    s["cutoff/$id"]=maxOf(now,s["cutoff/$id"]?.toLong()?:0).toString()
                    purgeOutboxIn(s,id)
                    s.remove("$ACTIVE_GRANT_PREFIX$id")
                }
                s["closed-generation/$id"]=record.id
                s[marker]=value
                true
            }
            if(applied)active.remove(record.peer)
            true
        } catch(_: Rejected){false} catch(_: Exception){failed=true;active.clear();false}
    }
}
