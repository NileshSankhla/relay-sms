package relay

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class StateTest {
    private fun open(r: Rig) {
        assertEquals("accept",r.core.verify("window",blob("open")))
        assertTrue(r.core.ready(r.peers.getValue("R").id))
    }
    @Test fun rebootClosesWindowAndRejectsReplayedGrant(){
        val r=Rig(who="A");open(r)
        r.clock.now=r.clock.now.copy(boot="boot-2",elapsed=0)
        assertFalse(r.core.ready(r.peers.getValue("R").id))
        assertEquals("old_seq",r.core.verify("window",blob("open")))
    }
    @Test fun clockJumpClosesWindow(){
        val r=Rig(who="A");open(r)
        r.clock.now=r.clock.now.copy(wall=T+2001)
        assertFalse(r.core.ready(r.peers.getValue("R").id))
        assertFalse(r.core.ready(r.peers.getValue("R").id))
    }
    @Test fun roleLossPausesGrantUntilRoleReturns(){
        val dir=Files.createTempDirectory("relay-role-pause")
        try{
            val r=Rig(FileState(dir,true),who="A");open(r)
            val peer=r.peers.getValue("R").id
            r.clock.now=r.clock.now.copy(hasRole=false)
            assertFalse(r.core.ready(peer))
            r.clock.now=r.clock.now.copy(hasRole=true)
            assertTrue(r.core.ready(peer))

            r.clock.now=r.clock.now.copy(automatic=false)
            assertFalse(r.core.ready(peer))
            r.clock.now=r.clock.now.copy(automatic=true)
            assertTrue(r.core.ready(peer))

            val restarted=Protocol(r.local,r.vault,FileState(dir),r.clock,LazysodiumCrypto)
            assertTrue(restarted.ready(peer))
        }finally{dir.toFile().deleteRecursively()}
    }
    @Test fun exactMonotonicDeadline(){
        val r=Rig(who="A");open(r)
        r.clock.at(T+299999);assertTrue(r.core.ready(r.peers.getValue("R").id))
        r.clock.at(T+300000);assertFalse(r.core.ready(r.peers.getValue("R").id))
    }
    @Test fun unsignedClosePreventsEarlierOpen(){
        val r=Rig(who="A"); val peer=r.peers.getValue("R").id
        r.clock.at(T+1)
        assertTrue(r.core.control(Control("1".repeat(32),"close",peer,T)))
        assertEquals("cutoff",r.core.verify("window",blob("open")))
    }
    @Test fun closeRedeliveryDoesNotCloseNewGrant(){
        val r=Rig(who="A");open(r)
        val peer=r.peers.getValue("R").id
        val record=Control("2".repeat(32),"close",peer,T)
        r.clock.at(T+1)
        assertTrue(r.core.control(record));assertFalse(r.core.ready(peer))
        r.clock.at(T+240000)
        assertEquals("accept",r.core.verify("window",blob("extend")))
        assertTrue(r.core.control(record));assertTrue(r.core.ready(peer))
    }
    @Test fun receiverDiscardsMessageAfterCloseUnknownToSender(){
        val sender=Rig(who="A");open(sender)
        val receiver=Rig()
        receiver.ledger(T);receiver.clock.at(T+270000)
        assertTrue(receiver.core.control(Control("3".repeat(32),"close",receiver.peers.getValue("A").id,T)))
        sender.clock.at(T+270001)
        assertTrue(sender.core.ready(sender.peers.getValue("R").id))
        receiver.clock.at(T+270001)
        assertEquals("consent",receiver.core.verify("msg",blob("after_close")))
    }
    @Test fun missingLedgerRejectsEvenIfAnotherIntervalMatches(){
        val r=Rig();r.ledger()
        val grant=fixtures["receiver_grants"].asJsonArray[0].asJsonObject["id"].asString
        r.store.atomic { it.remove("grant/$grant") }
        assertEquals("grant",r.core.verify("msg",blob("msg")))
    }
    @Test fun fileStoreRejectsReplayAfterReopen(){
        val dir=Files.createTempDirectory("relay-ledger-test")
        try{
            val r=Rig(FileState(dir,true));r.ledger()
            r.clock.at(T+300000)
            assertEquals("accept",r.core.verify("msg",blob("msg")))
            val second=Protocol(r.local,r.vault,FileState(dir),r.clock,LazysodiumCrypto)
            assertEquals("replay",second.verify("msg",blob("msg")))
            Files.delete(dir.resolve("state.properties"))
            assertEquals("storage_or_key",second.verify("msg",blob("msg_b")))
        }finally{dir.toFile().deleteRecursively()}
    }
    @Test fun stateCommitFailureNeverAcknowledgesControl(){
        val store=Memory();val rig=Rig(store)
        val record=Control("4".repeat(32),"close",rig.peers.getValue("A").id,T)
        val batches=mutableListOf<List<String>>()
        val api=object:ControlApi{
            override fun listControls()=listOf(record)
            override fun acknowledge(ids:List<String>){batches.add(ids)}
        }
        store.failCommit=true
        syncControls(api,rig.core)
        assertTrue(batches.isEmpty());assertFalse("control/${record.id}" in store.values)
        store.failCommit=false
        syncControls(api,Protocol(rig.local,rig.vault,store,rig.clock,LazysodiumCrypto))
        assertEquals(listOf(listOf(record.id)),batches)
    }
    @Test fun peerRevocationOnlyPurgesNamedPeer(){
        val r=Rig();r.ledger()
        assertTrue(r.core.control(Control("5".repeat(32),"peer_revoked",r.peers.getValue("A").id,T)))
        r.clock.at(T+300000)
        assertEquals("pin",r.core.verify("msg",blob("msg")))
        assertEquals("accept",r.core.verify("msg",blob("msg_b")))
    }
    @Test fun ackRoundTripAndReplay(){
        val sender=Rig(who="A");sender.clock.at(T+250);open(sender)
        val receiver=Rig();receiver.ledger(T);receiver.clock.at(T+250)
        val ack=sender.core.acknowledgement(receiver.local.id)!!
        assertEquals(187,ack.size)
        assertEquals("accept",receiver.core.verify("ack",ack))
        assertEquals("replay",receiver.core.verify("ack",ack))
        val sealed=ack.copyOfRange(1,ack.size)
        val plain=receiver.vault.useBox(receiver.local){sk->
            LazysodiumCrypto.boxSealOpen(sealed,receiver.local.boxPk.bytes(),sk)!!
        }
        val committed=obj("ack")
        assertEquals(committed["payload_hex"].asString+committed["sig_hex"].asString,plain.hex())
    }
    @Test fun strictQrAndBilateralPins(){
        val a=Rig(who="A");val r=Rig()
        fun qr(peer:Peer)=PairQr(peer,"https://fixture.invalid","Fixture","0".repeat(32))
        val sender=Pairing(qr(a.local),Memory(),LazysodiumCrypto);val receiver=Pairing(qr(r.local),Memory(),LazysodiumCrypto)
        val request=sender.start()
        val scanned=receiver.inspect(request.encode())
        val (response,left)=receiver.confirm(scanned.peer.fingerprint)
        assertThrows(IllegalArgumentException::class.java){sender.inspect(response.copy(nonce="0".repeat(32)).encode())}
        sender.inspect(response.encode())
        val (_,right)=sender.confirm(r.local.fingerprint)
        assertTrue(left.matches(right))
        val changed=request.copy(peer=a.local.copy(signPk=r.local.signPk))
        receiver.inspect(changed.encode())
        assertThrows(IllegalArgumentException::class.java){receiver.confirm(changed.peer.fingerprint)}
        val body=request.encode().decodeToString()
        for(bad in listOf(body.replaceFirst("{","{\"v\":2,"),body.replaceFirst("{","{\"x\":0,"),body+"{}",body.replace("https://","http://"),body.replace("\"v\":2","\"v\":2.0"))){
            assertThrows(Exception::class.java){PairQr.decode(bad.toByteArray())}
        }
    }
    @Test fun tamperAndWrongRecipientFailBeforeParsing(){
        val r=Rig();val bad=blob("msg")
        bad[bad.lastIndex]=(bad.last().toInt() xor 1).toByte()
        assertEquals("seal",r.core.verify("msg",bad))
        assertEquals("seal",Rig(who="A").core.verify("msg",blob("msg")))
    }
    @Test fun freshIdentityIsWrappedAndFingerprintChanges(){
        val store=FakeVault()
        val one=generateIdentity("1".repeat(32),"sender",store,LazysodiumCrypto)
        val two=generateIdentity("2".repeat(32),"receiver",store,LazysodiumCrypto)
        assertNotEquals(one.fingerprint,two.fingerprint)
        assertThrows(IllegalArgumentException::class.java){generateIdentity(one.id,"sender",store,LazysodiumCrypto)}
        store.useSigning(one){sk->assertEquals(64,sk.size)}
        store.useBox(one){box->assertEquals(32,box.size)}
    }
    @Test fun corruptedSnapshotFailsClosed(){
        val dir=Files.createTempDirectory("relay-state-integrity")
        try{
            val r=Rig(FileState(dir,true));r.ledger()
            val path=dir.resolve("state.properties")
            val data=Files.readAllBytes(path)
            data[data.lastIndex]=(data.last().toInt() xor 1).toByte()
            Files.write(path,data)
            assertEquals("storage_or_key",r.core.verify("msg",blob("msg")))
        }finally{dir.toFile().deleteRecursively()}
    }
    @Test fun corruptedOutboxFailsClosed(){
        val dir=Files.createTempDirectory("relay-outbox-integrity")
        try{
            val r=Rig(FileState(dir,true));r.ledger()
            r.store.atomic { it["outbox/${"20".repeat(16)}/${"11".repeat(16)}"]="1:2:626f6f74:00:0:0:02" }
            val outboxPath=dir.resolve("outbox.properties")
            val data=Files.readAllBytes(outboxPath)
            data[data.lastIndex]=(data.last().toInt() xor 1).toByte()
            Files.write(outboxPath,data)
            assertThrows(IllegalStateException::class.java) {
                r.store.atomic { it.entries.size }
            }
        }finally{dir.toFile().deleteRecursively()}
    }
    @Test fun concurrentDuplicateAcceptedOnceAcrossFileHandles(){
        val dir=Files.createTempDirectory("relay-state-race")
        val pool=java.util.concurrent.Executors.newFixedThreadPool(2)
        try{
            val r=Rig(FileState(dir,true));r.ledger();r.clock.at(T+300000)
            val other=Protocol(r.local,r.vault,FileState(dir),r.clock,LazysodiumCrypto)
            val start=java.util.concurrent.CountDownLatch(1)
            val result=listOf(r.core,other).map { core -> pool.submit<String> {
                start.await()
                core.verify("msg",blob("msg"))
            }}
            start.countDown()
            assertEquals(listOf("accept","replay"),result.map { it.get(5,java.util.concurrent.TimeUnit.SECONDS) }.sorted())
        }finally{pool.shutdownNow();dir.toFile().deleteRecursively()}
    }
    // Q1/O2 (Rule 2 exception recorded in REPORT.md): acks are display-only; accept for any unexpired, unclosed grant of sender+pair.
    @Test fun openExtendLateAckForFirstGrantAcceptedAndInvalidAcksRejected(){
        val receiver=Rig();val sender=Rig(who="A")
        val windows=ReceiverWindows(receiver.local,receiver.vault,receiver.store,receiver.clock,LazysodiumCrypto,{T})
        val firstGrant=windows.openOrExtend(sender.local.id,300000)
        assertEquals("accept",sender.core.verify("window",firstGrant.blobHex.bytes()))
        sender.clock.at(T+250)
        val firstAck=sender.core.acknowledgement(receiver.local.id)!!

        // Receiver extends window before late ack for first grant arrives.
        receiver.clock.at(T+1000)
        val extendGrant=windows.openOrExtend(sender.local.id,300000)
        assertEquals("accept",sender.core.verify("window",extendGrant.blobHex.bytes()))

        // Late ack for first grant is accepted once and replay is rejected.
        assertEquals("accept",receiver.core.verify("ack",firstAck))
        assertEquals("replay",receiver.core.verify("ack",firstAck))

        // Closed grant ack rejected.
        val closedReceiver=Rig();val closedSender=Rig(who="A")
        val closedWindows=ReceiverWindows(closedReceiver.local,closedReceiver.vault,closedReceiver.store,closedReceiver.clock,LazysodiumCrypto,{T})
        val openG=closedWindows.openOrExtend(closedSender.local.id,300000)
        assertEquals("accept",closedSender.core.verify("window",openG.blobHex.bytes()))
        val ackForClosed=closedSender.core.acknowledgement(closedReceiver.local.id)!!
        closedReceiver.clock.at(T+1000)
        closedWindows.close(closedSender.local.id)
        assertEquals("ack",closedReceiver.core.verify("ack",ackForClosed))

        // Expired grant ack rejected.
        val expiredReceiver=Rig();val expiredSender=Rig(who="A")
        val expiredWindows=ReceiverWindows(expiredReceiver.local,expiredReceiver.vault,expiredReceiver.store,expiredReceiver.clock,LazysodiumCrypto,{T})
        val expG=expiredWindows.openOrExtend(expiredSender.local.id,300000)
        assertEquals("accept",expiredSender.core.verify("window",expG.blobHex.bytes()))
        val ackForExpired=expiredSender.core.acknowledgement(expiredReceiver.local.id)!!
        expiredReceiver.clock.at(T+300001)
        assertEquals("ack",expiredReceiver.core.verify("ack",ackForExpired))

        // Mismatched seq ack rejected.
        val badSeqReceiver=Rig();badSeqReceiver.ledger(T);badSeqReceiver.clock.at(T+250)
        val ackPlain=LazysodiumCrypto.boxSealOpen(blob("ack").copyOfRange(1,187),badSeqReceiver.local.boxPk.bytes(),
            badSeqReceiver.vault.useBox(badSeqReceiver.local){sk->sk.copyOf()})!!.copyOfRange(0,74)
        java.nio.ByteBuffer.wrap(ackPlain).putLong(18,99L)
        val badSeqBlob=signControlEnvelope(badSeqReceiver.peers.getValue("A"),badSeqReceiver.local,badSeqReceiver.vault,LazysodiumCrypto,"ack",ackPlain)
        assertEquals("ack",badSeqReceiver.core.verify("ack",badSeqBlob))
    }

    @Test fun openWindowSurvivesMalformedWrongRecipientUnknownPeerAndBadSignature(){
        val r=Rig(who="A");open(r)
        val receiverId=r.peers.getValue("R").id

        // Junk blob (size/version).
        assertEquals("size",r.core.verify("window",ByteArray(10)))
        assertEquals("version",r.core.verify("window",ByteArray(187)))
        assertTrue(r.core.ready(receiverId))

        // Wrong-recipient 187-byte blob (ack sealed for R instead of A -> fails seal).
        assertEquals("seal",r.core.verify("window",blob("ack")))
        assertTrue(r.core.ready(receiverId))

        // Unknown peer pinned signer -> "pin".
        val unknownVault=FakeVault()
        val stranger=generateIdentity("9".repeat(32),"receiver",unknownVault,LazysodiumCrypto)
        val unknownGrantPayload=java.nio.ByteBuffer.allocate(74).put(2).put(1)
            .put("1".repeat(32).bytes()).put(stranger.id.bytes()).put(r.local.id.bytes())
            .putLong(5L).putLong(T).putLong(T+300000).array()
        val unknownBlob=signControlEnvelope(stranger,r.local,unknownVault,LazysodiumCrypto,"window",unknownGrantPayload)
        assertEquals("pin",r.core.verify("window",unknownBlob))
        assertTrue(r.core.ready(receiverId))

        // Pinned peer key mismatch / bad signature -> "signature".
        val badSigPayload=java.nio.ByteBuffer.allocate(74).put(2).put(1)
            .put("2".repeat(32).bytes()).put(receiverId.bytes()).put(r.local.id.bytes())
            .putLong(5L).putLong(T).putLong(T+300000).array()
        val wrongDomainSig=r.vault.useSigning(r.local){sk->LazysodiumCrypto.signDetached(badSigPayload,sk)}
        val badSigBlob=byteArrayOf(2)+LazysodiumCrypto.boxSeal(badSigPayload+wrongDomainSig,r.local.boxPk.bytes())
        assertEquals("signature",r.core.verify("window",badSigBlob))
        assertTrue(r.core.ready(receiverId))

        // Old sequence window -> "old_seq", window survives.
        assertEquals("old_seq",r.core.verify("window",blob("open")))
        assertTrue(r.core.ready(receiverId))
    }

    @Test fun failedStateIsPermanentUntilFreshRestartAndNetworkErrorsStayTransient(){
        val store=Memory();val r=Rig(store,who="A");open(r)
        val peer=r.peers.getValue("R").id
        assertFalse(r.core.isFailed)
        r.clock.at(T+240000)
        store.failCommit=true
        assertEquals("storage_or_key",r.core.verify("window",blob("extend")))
        assertTrue(r.core.isFailed)
        assertFalse(r.core.ready(peer))
        store.failCommit=false
        assertTrue(r.core.isFailed)
        assertFalse(r.core.ready(peer))
        assertEquals("storage_or_key",r.core.verify("window",blob("close")))
        val restarted=Protocol(r.local,r.vault,store,r.clock,LazysodiumCrypto)
        assertFalse(restarted.isFailed)
        assertTrue(restarted.ready(peer))
        r.clock.at(T+300000)
        assertFalse(restarted.ready(peer))
    }

    @Test fun oldCloseDoesNotReopenAfterProcessRestart(){
        val r=Rig(who="A");open(r)
        r.clock.at(T+270000)
        assertEquals("accept",r.core.verify("window",blob("close")))
        val again=Protocol(r.local,r.vault,r.store,r.clock,LazysodiumCrypto)
        assertEquals("old_seq",again.verify("window",blob("extend")))
        assertFalse(again.ready(r.peers.getValue("R").id))
    }
    @Test fun controlListValidatesFourFieldsBeforeAcknowledgement(){
        val id="0".repeat(32)
        val data="""{"blobs":[],"control":[{"id":"$id","type":"close","peer":"$id","issued_at_ms":1}]}"""
        assertEquals(listOf(Control(id,"close",id,1)),HttpsControlApi.parseControls(data.toByteArray()))
        for(s in listOf(data.replace("close","open"),data.replace("1}","1,\"other\":0}"),
            data.replace("1}", "1," + '"' + "issued_at_ms" + '"' + ":2}"),data+"{}")){
            assertThrows(Exception::class.java){HttpsControlApi.parseControls(s.toByteArray())}
        }
    }

    @Test fun timedGrant24hPersistsAcrossProcessRestartOnSameBootAndClosesOnReboot(){
        val dir=Files.createTempDirectory("relay-24h-persist")
        try{
            val store=FileState(dir,true)
            val s=Rig(store,who="A")
            val r=Rig()
            val windows=ReceiverWindows(r.local,r.vault,r.store,r.clock,LazysodiumCrypto,{T})
            val req=windows.openOrExtend(s.local.id,MAX_TIMED_GRANT_MS)
            assertEquals("accept",s.core.verify("window",req.blobHex.bytes()))
            assertTrue(s.core.ready(r.local.id))

            // Restart on same boot after 12 hours -> still active.
            s.clock.at(T+12*60*60*1000L)
            val restartedSameBoot=Protocol(s.local,s.vault,FileState(dir),s.clock,LazysodiumCrypto)
            assertTrue(restartedSameBoot.ready(r.local.id))

            // Restart after reboot -> timed grant fails closed.
            val rebootClock=TestClock(ClockSample(T+12*60*60*1000L+5_000L,50L,"boot-2",true,true))
            val restartedAfterReboot=Protocol(s.local,s.vault,FileState(dir),rebootClock,LazysodiumCrypto)
            assertFalse(restartedAfterReboot.ready(r.local.id))
        }finally{dir.toFile().deleteRecursively()}
    }

    @Test fun alwaysOnGrantSurvivesProcessRestartRebootAndClockJump(){
        val dir=Files.createTempDirectory("relay-always-on-persist")
        try{
            val s=Rig(FileState(dir,true),who="A")
            val r=Rig()
            val windows=ReceiverWindows(r.local,r.vault,r.store,r.clock,LazysodiumCrypto,{T})
            val alwaysOnReq=windows.openAlwaysOn(s.local.id)
            assertEquals("accept",s.core.verify("window",alwaysOnReq.blobHex.bytes()))
            assertTrue(s.core.ready(r.local.id))

            // Survives process restart + reboot + >2s NTP wall-clock shift.
            val rebootClock=TestClock(ClockSample(T+60_000L,50L,"boot-2",true,true))
            val afterReboot=Protocol(s.local,s.vault,FileState(dir),rebootClock,LazysodiumCrypto)
            assertTrue(afterReboot.ready(r.local.id))

            // In-process >2s NTP wall jump recovers immediately when automatic = true.
            rebootClock.now=rebootClock.now.copy(wall=rebootClock.now.wall+30_000L)
            assertTrue(afterReboot.ready(r.local.id))

            // Temporary loss of role/automatic time pauses without destroying, then resumes.
            rebootClock.now=rebootClock.now.copy(hasRole=false)
            assertFalse(afterReboot.ready(r.local.id))
            rebootClock.now=rebootClock.now.copy(hasRole=true)
            assertTrue(afterReboot.ready(r.local.id))

            // Signed close removes active-grant/ permanently even across restarts.
            r.clock.at(T+120_000L)
            rebootClock.at(T+120_000L)
            val closeReq=windows.close(s.local.id)
            assertEquals("accept",afterReboot.verify("window",closeReq.blobHex.bytes()))
            assertFalse(afterReboot.ready(r.local.id))
            val afterCloseRestart=Protocol(s.local,s.vault,FileState(dir),rebootClock,LazysodiumCrypto)
            assertFalse(afterCloseRestart.ready(r.local.id))
        }finally{dir.toFile().deleteRecursively()}
    }

    @Test fun checkWindowAcceptsStaleAlwaysOnAndStaleTimedWithinServerTtlWhileEnforcingSeqAndCutoff(){
        val s=Rig(who="A")
        val r=Rig()
        val windows=ReceiverWindows(r.local,r.vault,r.store,r.clock,LazysodiumCrypto,{T})

        // Always-On issued at T, received by Sender 15 minutes later -> accepted!
        val alwaysOnReq=windows.openAlwaysOn(s.local.id)
        s.clock.at(T+15*60_000L)
        assertEquals("accept",s.core.verify("window",alwaysOnReq.blobHex.bytes()))
        assertTrue(s.core.ready(r.local.id))
        assertEquals("old_seq",s.core.verify("window",alwaysOnReq.blobHex.bytes()))

        // Timed 1h grant issued at T+15m, received 20m later (inside 30m window TTL) -> accepted!
        r.clock.at(T+15*60_000L)
        val timed1h=ReceiverWindows(r.local,r.vault,r.store,r.clock,LazysodiumCrypto,{T+15*60_000L}).openOrExtend(s.local.id,60*60_000L)
        s.clock.at(T+35*60_000L)
        assertEquals("accept",s.core.verify("window",timed1h.blobHex.bytes()))

        // Timed 1h grant issued at T+15m received 31m later (> 30m TTL) -> rejected freshness.
        val tooStaleTimed=ReceiverWindows(r.local,r.vault,r.store,r.clock,LazysodiumCrypto,{T+15*60_000L}).openOrExtend(s.local.id,60*60_000L)
        s.clock.at(T+46*60_000L)
        assertEquals("freshness",s.core.verify("window",tooStaleTimed.blobHex.bytes()))

        // Cutoff blocks older Always-On issued before close control.
        val staleAlwaysOn=ReceiverWindows(r.local,r.vault,r.store,r.clock,LazysodiumCrypto,{T+15*60_000L}).openAlwaysOn(s.local.id)
        assertTrue(s.core.control(Control("6".repeat(32),"close",r.local.id,T+46*60_000L)))
        assertEquals("cutoff",s.core.verify("window",staleAlwaysOn.blobHex.bytes()))
    }

    @Test fun grantAllowsUpTo24hAndAlwaysOnAndRejectsOver24h(){
        val idA="1".repeat(32);val idB="2".repeat(32)
        val g24=Grant("3".repeat(32),idA,idB,1uL,T,T+MAX_TIMED_GRANT_MS)
        assertEquals(g24,Grant.unpack(g24.id,g24.packed()))
        assertFalse(g24.isAlwaysOn)

        val gAlways=Grant("4".repeat(32),idA,idB,2uL,T,ALWAYS_ON_EXPIRY)
        assertEquals(gAlways,Grant.unpack(gAlways.id,gAlways.packed()))
        assertTrue(gAlways.isAlwaysOn)

        assertThrows(IllegalArgumentException::class.java){
            Grant("5".repeat(32),idA,idB,3uL,T,T+MAX_TIMED_GRANT_MS+1L)
        }
    }

}
