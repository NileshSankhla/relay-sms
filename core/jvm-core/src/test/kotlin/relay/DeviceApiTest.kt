package relay

import org.junit.Assert.*
import org.junit.Test

class DeviceApiTest {
    private fun id(n: Int) = n.toString(16).padStart(32,'0')
    private class PairingFixture(var now: Long = T) {
        val relay = MemoryRelay { now }
        val receiver = relay.Client()
        val sender = relay.Client()
        val other = relay.Client()
        val receiverId = receiver.enroll(relay.invitation("receiver"),"ab".repeat(32))
        val senderId = sender.enroll(relay.invitation("sender"),"cd".repeat(32))
        init { other.enroll(relay.invitation("sender"),"ef".repeat(32)) }
        fun approve() {
            receiver.confirm(senderId,Confirmation("ad".repeat(32),"ab".repeat(16),"cd".repeat(16)))
            sender.confirm(receiverId,Confirmation("ad".repeat(32),"cd".repeat(16),"ab".repeat(16)))
            relay.approve(senderId,receiverId)
        }
    }

    @Test fun approvedDirectionSizeOwnershipAndRetryAfterAcknowledgement() {
        val f = PairingFixture()
        val req = SignalRequest(f.senderId,SignalKind.WINDOW,id(100),blob("open").hex())
        assertEquals(403,assertThrows(RelayHttpError::class.java) { f.receiver.send(req) }.status)
        f.approve()
        assertEquals(403,assertThrows(RelayHttpError::class.java) {
            f.sender.send(SignalRequest(f.receiverId,SignalKind.WINDOW,id(100),req.blobHex))
        }.status)
        for (invalid in listOf(req.blobHex.dropLast(2),req.blobHex+"00","00"+req.blobHex.drop(2))) {
            assertThrows(IllegalArgumentException::class.java) {
                SignalRequest(f.senderId,SignalKind.WINDOW,id(100),invalid)
            }
        }
        repeat(2) { f.receiver.send(req) }
        val row = f.sender.list().blobs.single()
        assertEquals(404,assertThrows(RelayHttpError::class.java) { f.other.fetch(row) }.status)
        f.other.ack(row.id)
        assertEquals(req.blobHex,f.sender.fetch(row).blobHex)
        f.sender.ack(row.id)
        f.receiver.send(req)
        assertTrue(f.sender.list().blobs.isEmpty())
        val ack = SignalRequest(f.receiverId,SignalKind.ACK,id(100),blob("ack").hex())
        f.sender.send(ack)
        assertEquals(ack.blobHex,f.receiver.fetch(f.receiver.list().blobs.single()).blobHex)
        f.receiver.ack(f.receiver.list().blobs.single().id)
        val msg = SignalRequest(f.receiverId,SignalKind.MSG,id(101),blob("msg").hex())
        f.sender.send(msg)
        assertEquals(msg.blobHex,f.receiver.fetch(f.receiver.list().blobs.single()).blobHex)
        for (invalid in listOf(
            "02" + "00".repeat(216),
            "02" + "00".repeat(8474),
            "01" + "00".repeat(299)
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                SignalRequest(f.receiverId,SignalKind.MSG,id(102),invalid)
            }
        }
    }

    @Test fun msgExpiresAt60MinutesWhileWindowAndAckExpireAt30Minutes() {
        val f = PairingFixture()
        f.approve()
        f.sender.send(SignalRequest(f.receiverId,SignalKind.MSG,id(1),blob("msg").hex()))
        f.sender.send(SignalRequest(f.receiverId,SignalKind.ACK,id(2),blob("ack").hex()))
        f.receiver.send(SignalRequest(f.senderId,SignalKind.WINDOW,id(3),blob("open").hex()))
        f.now += 1_799_999 // 1 ms before 30m: all blobs live
        assertEquals(2,f.receiver.list().blobs.size)
        assertEquals(1,f.sender.list().blobs.size)
        f.now += 1 // 1_800_000 ms (30m) elapsed: window & ack expired, msg still live
        assertEquals(listOf("msg"),f.receiver.list().blobs.map { it.kind })
        assertTrue(f.sender.list().blobs.isEmpty())
        f.now += 1_799_999 // 3_599_999 ms elapsed (1 ms before 60m): msg still live
        assertEquals(listOf("msg"),f.receiver.list().blobs.map { it.kind })
        f.now += 1 // 3_600_000 ms (60m) elapsed: all expired
        assertTrue(f.receiver.list().blobs.isEmpty())
        assertTrue(f.sender.list().blobs.isEmpty())
    }

    @Test fun dedupePersistsFor3HoursAcrossMsgAndWindowExpiry() {
        val f = PairingFixture()
        f.approve()
        val req = SignalRequest(f.receiverId,SignalKind.MSG,id(99),blob("msg").hex())
        f.sender.send(req)
        val row = f.receiver.list().blobs.single()
        f.receiver.ack(row.id)

        f.now += 10_799_999L // 1 ms before 3h dedupe TTL
        f.relay.cleanup()
        f.sender.send(req)
        assertTrue(f.receiver.list().blobs.isEmpty())

        f.now += 1L // 10_800_000 ms (3h) elapsed
        f.relay.cleanup()
        f.sender.send(req)
        assertEquals(1,f.receiver.list().blobs.size)
    }

    @Test fun recipientCapAndCleanupFreeCapacity() {
        val f = PairingFixture()
        f.approve()
        fun request(n: Int) = SignalRequest(f.senderId,SignalKind.WINDOW,id(n),blob("open").hex())
        for (n in 1..200) f.receiver.send(request(n))
        assertEquals(200,f.sender.list().blobs.size)
        assertEquals(429,assertThrows(RelayHttpError::class.java) { f.receiver.send(request(201)) }.status)
        f.now+=1800000
        assertTrue(f.sender.list().blobs.isEmpty())
        assertEquals(429,assertThrows(RelayHttpError::class.java) { f.receiver.send(request(201)) }.status)
        f.relay.cleanup()
        f.receiver.send(request(201))
        assertEquals(1,f.sender.list().blobs.size)
    }

    @Test fun inviteAndControlsAreScopedAndSingleUse() {
        val f = PairingFixture()
        val invite = f.relay.invitation("sender")
        f.relay.Client().enroll(invite,"00".repeat(32))
        assertEquals(403,assertThrows(RelayHttpError::class.java) { f.relay.Client().enroll(invite,"11".repeat(32)) }.status)
        f.sender.pushToken("fixture-token")
        val notice = Control(id(5),"close",f.receiverId,T)
        f.relay.notice(f.senderId,notice)
        f.other.acknowledge(listOf(notice.id))
        assertEquals(listOf(notice),f.sender.listControls())
        f.sender.acknowledge(listOf(notice.id))
        assertTrue(f.sender.listControls().isEmpty())
    }

    @Test fun strictListChecksMetadataEvenWhenOnlyControlsAreConsumed() {
        for (kind in listOf("msg","window","ack")) {
            val base = """{"control":[],"blobs":[{"id":"${id(1)}","from":"${id(2)}","kind":"$kind"}]}"""
            assertEquals(MailMetadata(id(1),id(2),kind),HttpsControlApi.parseList(base.toByteArray()).blobs.single())
        }
        val base = """{"control":[],"blobs":[{"id":"${id(1)}","from":"${id(2)}","kind":"window"}]}"""
        for (bad in listOf(base.replace("window","control"),base.replace(id(2),"invalid"),
            base.replace("\"kind\":","\"blob\":0,\"kind\":"),base.replace("\"id\":","\"id\":null,\"id\":"))) {
            assertThrows(java.io.IOException::class.java) { HttpsControlApi.parseList(bad.toByteArray()) }
        }
    }
}
