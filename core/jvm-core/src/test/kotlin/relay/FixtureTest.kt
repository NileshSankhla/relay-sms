package relay

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

internal val fixtures: JsonObject by lazy {
    JsonParser.parseString(Files.readString(Path.of(System.getProperty("fixture.path")))).asJsonObject
}
internal const val T=1700000000000L
internal class TestClock(var now: ClockSample): Clock {
    override fun sample()=now
    fun at(time: Long) { now=now.copy(elapsed=now.elapsed+time-now.wall,wall=time) }
}
internal class FakeVault: KeyWrapper {
    private val secrets=mutableMapOf<Peer,Pair<ByteArray,ByteArray>>()
    override fun install(peer: Peer,signingSecret: ByteArray,boxSecret: ByteArray) {
        require(secrets.keys.none { it.id == peer.id })
        secrets[peer]=signingSecret.copyOf() to boxSecret.copyOf()
    }
    override fun <V> useSigning(peer: Peer, operation: (ByteArray) -> V): V {
        val (sign, _) = secrets.getValue(peer)
        val a = sign.copyOf()
        try { return operation(a) } finally { a.fill(0) }
    }
    override fun <V> useBox(peer: Peer, operation: (ByteArray) -> V): V {
        val (_, box) = secrets.getValue(peer)
        val b = box.copyOf()
        try { return operation(b) } finally { b.fill(0) }
    }
}
internal class Memory: StateStore {
    var values=mapOf<String,String>()
    var failCommit=false
    @Synchronized override fun <V> atomic(operation: (MutableMap<String,String>)->V): V {
        val next=values.toMutableMap()
        val result=operation(next)
        if(failCommit)throw java.io.IOException("fixture failure")
        values=next.toMap()
        return result
    }
}
internal fun obj(name:String): JsonObject =
    (fixtures["objects"].asJsonObject[name]?:fixtures["must_reject"].asJsonObject[name]).asJsonObject
internal fun blob(name:String)=obj(name)["mailbox_blob_hex"].asString.bytes()

internal class Rig(val store:StateStore=Memory(),val who:String="R") {
    val vault=FakeVault()
    val peers=listOf("A","R","B").mapIndexed { index,name ->
        val j=fixtures["peers"].asJsonObject[name].asJsonObject
        val (signing, boxing, _) = LazysodiumCrypto.seedKeypairs(index)
        val (signPk, signSk) = signing
        val (boxPk, boxSk) = boxing
        assertEquals(j["sign_pk_hex"].asString,signPk.hex());assertEquals(j["box_pk_hex"].asString,boxPk.hex())
        val peer=Peer(j["id_hex"].asString,if(name=="R")"receiver" else "sender",signPk.hex(),boxPk.hex())
        assertEquals(j["fp_hex"].asString,peer.fingerprint)
        vault.install(peer,signSk,boxSk)
        name to peer
    }.toMap()
    val clock=TestClock(ClockSample(T,10000,"boot-1",true,true))
    val local=peers.getValue(who)
    val core=Protocol(local,vault,store,clock,LazysodiumCrypto)
    init {
        store.atomic { s -> peers.values.filter { it.role!=local.role }.forEach {
            s["pin/${it.id}"]="${it.role}:${it.signPk}:${it.boxPk}"
        } }
    }
    fun ledger(asOf: Long=T+300000) {
        for(entry in fixtures["receiver_grants"].asJsonArray){
            val g=entry.asJsonObject
            val closed=g["closed_at_ms"].takeUnless { it.isJsonNull }?.asLong?.takeIf { it<=asOf }
            GrantLedger(store).record(Grant(g["id"].asString,g["sender"].asString,g["receiver"].asString,
                g["seq"].asLong.toULong(),g["issued_at_ms"].asLong,g["expires_at_ms"].asLong,closed))
        }
    }
}
@RunWith(Parameterized::class)
class FixtureTest(private val name:String) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name="{0}") fun cases():List<String> =
            listOf("objects","must_reject").flatMap { fixtures[it].asJsonObject.keySet() }.also { check(it.size==24) }
    }
    @Test fun completeSealedObjectHasExpectedResult(){
        val json=obj(name)
        val kind=json["kind"].asString
        val r=Rig(who=if(kind=="window")"A" else "R")
        val time=when(kind){
            "window" -> java.nio.ByteBuffer.wrap(json["payload_hex"].asString.bytes()).getLong(58)
            "ack" -> T+250
            else -> T+300000
        }
        r.clock.at(time)
        r.ledger(time)
        json["drop_before_verification"]?.let { id -> r.store.atomic { it.remove("grant/${id.asString}") } }
        assertEquals(json["expect"].asString,r.core.verify(kind,blob(name)))
    }
}
