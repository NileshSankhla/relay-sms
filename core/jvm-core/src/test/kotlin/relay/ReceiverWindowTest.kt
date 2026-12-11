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

    @Test fun sessionPolicyRequiresAuthenticationAndCapsExtensions() {
        assertNull(sessionDeadline(T,null))
        assertNull(sessionDeadline(T,T+1))
        assertEquals(T+1800000,sessionDeadline(T+1799999,T))
        assertNull(sessionDeadline(T+1800000,T))
        val r = Rig()
        val issuer = receiver(r)
        r.clock.at(T+1700000)
        assertThrows(IllegalArgumentException::class.java) { issuer.openOrExtend(senderId,100001) }
        issuer.openOrExtend(senderId,100000)
        r.clock.at(T+1800000)
        assertThrows(IllegalStateException::class.java) { issuer.openOrExtend(senderId,1) }
        issuer.close(senderId)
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
}
