package relay

import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.SecureRandom
import org.junit.Assert.*
import org.junit.Test

class ReceiverWindowTest {
    private val senderId get() = fixtures["peers"].asJsonObject["A"].asJsonObject["id_hex"].asString

    private fun receiver(rig: Rig, vararg fixtureNames: String): ReceiverWindows {
        val random = object : SecureRandom() {
            var call = 0
            override fun nextBytes(bytes: ByteArray) {
                val index = call++ / 2
                if (call % 2 == 1 && index < fixtureNames.size) {
                    obj(fixtureNames[index])["payload_hex"].asString.bytes().copyInto(bytes,0,2,18)
                } else super.nextBytes(bytes)
            }
        }
        return ReceiverWindows(rig.local,rig.vault,rig.store,rig.clock,LazysodiumCrypto,{T},random)
    }

    private fun openEnvelope(rig: Rig, envelope: SignalRequest): ByteArray {
        val cipher = envelope.blobHex.bytes().copyOfRange(1,187)
        return rig.vault.useBox(rig.local) { secret ->
            assertNotNull(LazysodiumCrypto.boxSealOpen(cipher,rig.local.boxPk.bytes(),secret)).let {
                LazysodiumCrypto.boxSealOpen(cipher,rig.local.boxPk.bytes(),secret)!!
            }
        }
    }

    @Test fun openExtendAndCloseMatchFixtureBytesAndPassSenderVerification() {
        val r = Rig()
        val s = Rig(who="A")
        val issuer = receiver(r,"open","extend","close")
        for ((name,at) in listOf("open" to T,"extend" to T+240000,"close" to T+270000)) {
            r.clock.at(at)
            s.clock.at(at)
            val grant = if (name=="close") issuer.close(senderId) else issuer.openOrExtend(senderId,300000)
            val vector = obj(name)
            assertEquals(vector["payload_hex"].asString+vector["sig_hex"].asString,openEnvelope(s,grant).hex())
            assertEquals("accept",s.core.verify("window",grant.blobHex.bytes()))
            assertEquals(name!="close",s.core.ready(r.local.id))
        }
    }

    @Test fun localCloseEnforcesInclusiveBoundaryWithoutRelayControl() {
        val r = Rig()
        val s = Rig(who="A")
        val issuer = receiver(r,"open","close")
        assertEquals("accept",s.core.verify("window",issuer.openOrExtend(senderId,300000).blobHex.bytes()))
        r.clock.at(T+270000)
        issuer.close(senderId)
        s.clock.at(T+270001)
        r.clock.at(T+270001)
        assertTrue(s.core.ready(r.local.id))
        assertEquals("accept",r.core.verify("msg",blob("at_close")))
        assertEquals("consent",r.core.verify("msg",blob("after_close")))
    }

    @Test fun sealingFailureDoesNotUndoLocalClose() {
        val r = Rig()
        receiver(r,"open").openOrExtend(senderId,300000)
        val unavailableKeys = object : KeyWrapper by r.vault {
            override fun <V> useSigning(peer: Peer, operation: (ByteArray)->V): V =
                throw IllegalStateException("Simulated locked key")
        }
        r.clock.at(T+270000)
        val windows = ReceiverWindows(r.local,unavailableKeys,r.store,r.clock,LazysodiumCrypto,{T})
        assertThrows(IllegalStateException::class.java) { windows.close(senderId) }
        r.clock.at(T+270001)
        assertEquals("consent",r.core.verify("msg",blob("after_close")))
    }

    @Test fun sequenceSurvivesRestartAndMissingStateRefusesIssue() {
        val root = Files.createTempDirectory("relay-receiver")
        try {
            val r = Rig(FileState(root,true))
            val s = Rig(who="A")
            val first = receiver(r).openOrExtend(senderId,300000)
            assertEquals(1L,ByteBuffer.wrap(openEnvelope(s,first)).getLong(50))
            val restarted = ReceiverWindows(r.local,r.vault,FileState(root),r.clock,LazysodiumCrypto,{T})
            r.clock.at(T+240000)
            assertEquals(2L,ByteBuffer.wrap(openEnvelope(s,restarted.openOrExtend(senderId,300000))).getLong(50))
            assertEquals(3L,ByteBuffer.wrap(openEnvelope(s,restarted.close(senderId))).getLong(50))
            Files.delete(root.resolve("state.properties"))
            assertThrows(Exception::class.java) { restarted.openOrExtend(senderId,300000) }
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun sessionPolicyRequiresAuthenticationAndAllowsUpTo24hWithout30mCap() {
        assertNull(sessionDeadline(T,null))
        assertNull(sessionDeadline(T,T+1))
        assertNotNull(sessionDeadline(T+1800000,T))
        val r = Rig()
        val unauthed = ReceiverWindows(r.local,r.vault,r.store,r.clock,LazysodiumCrypto,{null})
        assertThrows(IllegalStateException::class.java) { unauthed.openOrExtend(senderId,300_000L) }
        assertThrows(IllegalStateException::class.java) { unauthed.openAlwaysOn(senderId) }

        val issuer = receiver(r)
        assertThrows(IllegalArgumentException::class.java) { issuer.openOrExtend(senderId,0L) }
        assertThrows(IllegalArgumentException::class.java) { issuer.openOrExtend(senderId,MAX_TIMED_GRANT_MS+1L) }
        r.clock.at(T+1800000)
        // Extending past old 30m cap succeeds up to 24h!
        issuer.openOrExtend(senderId,MAX_TIMED_GRANT_MS)
        issuer.close(senderId)
    }

    @Test fun openAlwaysOnProducesType3EnvelopeAndSurvivesSenderReboot() {
        val dir = Files.createTempDirectory("relay-always-on-win")
        try {
            val r = Rig()
            val s = Rig(FileState(dir,true), who="A")
            val issuer = receiver(r)
            val req = issuer.openAlwaysOn(senderId)
            val plain = openEnvelope(s,req)
            assertEquals(74+64,plain.size)
            assertEquals(3,plain[1].toInt())
            assertEquals(ALWAYS_ON_EXPIRY,ByteBuffer.wrap(plain).getLong(66))

            assertEquals("accept",s.core.verify("window",req.blobHex.bytes()))
            assertTrue(s.core.ready(r.local.id))

            // Sender survives reboot under Always-On and builds accepted messages.
            val rebootStore = FileState(dir)
            val rebootClock = TestClock(ClockSample(T+600_000L,100L,"boot-2",true,true))
            val rebootedSender = Protocol(s.local,s.vault,rebootStore,rebootClock,LazysodiumCrypto)
            assertTrue(rebootedSender.ready(r.local.id))
            val builder = MessageBuilder(s.local,s.vault,rebootStore,rebootedSender,rebootClock,LazysodiumCrypto)
            val msg = builder.build(r.local.id,"BANK","Code 778899").request!!
            r.clock.at(T+600_000L)
            assertEquals("accept",r.core.verify("msg",msg.blobHex.bytes()))

            // Local close rejects subsequent Always-On message; signed close stops Sender across restarts.
            issuer.closeLocal(senderId)
            rebootClock.at(T+600_001L); r.clock.at(T+600_001L)
            val afterLocalClose = builder.build(r.local.id,"BANK","LATE").request!!
            assertEquals("consent",r.core.verify("msg",afterLocalClose.blobHex.bytes()))

            val closeReq = issuer.close(senderId)
            assertEquals("accept",rebootedSender.verify("window",closeReq.blobHex.bytes()))
            assertFalse(rebootedSender.ready(r.local.id))
            assertFalse(Protocol(s.local,s.vault,FileState(dir),rebootClock,LazysodiumCrypto).ready(r.local.id))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test fun clockToleranceIsInclusiveInBothDirections() {
        for (direction in listOf(-1,1)) for (difference in listOf(2000L,2001L)) {
            val a = Rig(who="A")
            assertEquals("accept",a.core.verify("window",blob("open")))
            a.clock.now = a.clock.now.copy(wall=T+5000+direction*difference,elapsed=15000)
            assertEquals(difference==2000L,a.core.ready(a.peers.getValue("R").id))
        }
    }

    @Test fun closeLocalFollowedByBestEffortSignedCloseStopsWindowAndNotifiesSender() {
        val r = Rig()
        val s = Rig(who = "A")
        val issuer = receiver(r, "open", "close")
        assertEquals("accept", s.core.verify("window", issuer.openOrExtend(senderId, 300000).blobHex.bytes()))
        assertTrue(s.core.ready(r.local.id))

        r.clock.at(T + 10000)
        s.clock.at(T + 10000)
        // Step 1: local ledger closure with no key required.
        val noKeyIssuer = ReceiverWindows(r.local, object : KeyWrapper by r.vault {
            override fun <V> useSigning(peer: Peer, operation: (ByteArray) -> V): V =
                throw SigningAuthRequiredException("Locked")
        }, r.store, r.clock, LazysodiumCrypto, { T })
        noKeyIssuer.closeLocal(senderId)

        // Locally closed immediately even before signed close reaches sender.
        val late = r.core.verify("msg", s.peers.let {
            val builder = MessageBuilder(s.local, s.vault, s.store, s.core, s.clock, LazysodiumCrypto)
            s.clock.at(T + 10001)
            r.clock.at(T + 10001)
            builder.build(r.local.id, "BANK", "AFTER-LOCAL-CLOSE").request!!.blobHex.bytes()
        })
        assertEquals("consent", late)

        // Step 2: best-effort signed close succeeds when user unlocks signing key afterward and closes sender.
        val signedClose = issuer.close(senderId)
        assertEquals("accept", s.core.verify("window", signedClose.blobHex.bytes()))
        assertFalse(s.core.ready(r.local.id))
    }

    @Test fun shorterTimedGrantClosesSupersededLongerTimedGrantAcrossPurge() {
        val r = Rig()
        val s = Rig(who = "A")
        val issuer = receiver(r)
        val grant24h = issuer.openOrExtend(senderId, MAX_TIMED_GRANT_MS)
        assertEquals("accept", s.core.verify("window", grant24h.blobHex.bytes()))

        // Replace 24h grant (seq=1) with 5m grant (seq=2) at T+1s; do not deliver seq=2 to s.
        r.clock.at(T + 1_000L)
        issuer.openOrExtend(senderId, 300_000L)

        // Purge past seq=2 expiry + 20m grace window (T + 26m).
        val afterPurge = T + 26 * 60_000L
        r.clock.at(afterPurge)
        s.clock.at(afterPurge)
        GrantLedger(r.store).purge(afterPurge)

        val msgUnderSeq1 = MessageBuilder(s.local, s.vault, s.store, s.core, s.clock, LazysodiumCrypto)
            .build(r.local.id, "BANK", "RESURRECTED").request!!
        assertEquals("consent", r.core.verify("msg", msgUnderSeq1.blobHex.bytes()))
    }
}
