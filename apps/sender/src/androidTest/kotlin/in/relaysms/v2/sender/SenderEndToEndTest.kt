package `in`.relaysms.v2.sender

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import `in`.relaysms.v2.crypto.AndroidCrypto
import `in`.relaysms.v2.sender.SenderTestHarness.cleanupStorage
import `in`.relaysms.v2.sender.SenderTestHarness.createPairedSenderAndSimulatedReceiver
import `in`.relaysms.v2.sender.SenderTestHarness.newClock
import `in`.relaysms.v2.sender.SenderTestHarness.shell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import relay.MemoryRelay
import relay.MessageBuilder
import relay.Outbox
import relay.Protocol
import relay.ReceivedMessage
import relay.ReceiverPipeline
import relay.ReceiverWindows

@RunWith(AndroidJUnit4::class)
class SenderEndToEndTest {
    @Test
    fun senderProtocolAndOutboxWorkEndToEndAgainstMemoryRelayOnDevice() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = System.nanoTime().toString()
        val origAuto = shell("settings get global auto_time")
        val sStoreName = "e2e_s_$suffix"
        val wrapDir = "e2e_wrap_$suffix"
        val aliasPrefix = "relaysms.v2.e2e.$suffix"
        var sId = ""
        var rId = ""

        try {
            shell("settings put global auto_time 1")
            val (clock, authAt) = newClock(ctx) { true }
            val relay = MemoryRelay { clock.sample().wall }
            val sClient = relay.Client()
            val rClient = relay.Client()
            sId = sClient.enroll(relay.invitation("sender"), "10".repeat(32))
            rId = rClient.enroll(relay.invitation("receiver"), "20".repeat(32))

            val paired = createPairedSenderAndSimulatedReceiver(ctx, wrapDir, aliasPrefix, sStoreName, sId, rId)
            rClient.confirm(sId, paired.rConfirm)
            sClient.confirm(rId, paired.sConfirm)
            relay.approve(sId, rId)

            val sCore = Protocol(paired.sPeer, paired.sWrapper, paired.sStore, clock, AndroidCrypto)
            val rCore = Protocol(paired.rPeer, paired.rVault, paired.rStore, clock, AndroidCrypto)
            val windows = ReceiverWindows(paired.rPeer, paired.rVault, paired.rStore, clock, AndroidCrypto, { authAt })
            val outbox = Outbox(
                paired.sPeer,
                MessageBuilder(paired.sPeer, paired.sWrapper, paired.sStore, sCore, clock, AndroidCrypto),
                paired.sStore,
                sCore
            )

            // 1. Receiver opens window, sender accepts & replies with readiness ack.
            rClient.send(windows.openOrExtend(paired.sPeer.id, 300_000L))
            sClient.list().blobs.single().let { meta ->
                assertEquals("accept", sCore.verify("window", sClient.fetch(meta).blobHex.hexBytes()))
                sClient.ack(meta.id)
            }
            sClient.send(sCore.readinessSignal(paired.rPeer.id)!!)

            // 2. Capture synthetic SMS on sender outbox and flush to MemoryRelay.
            val cap = outbox.capture(paired.rPeer.id, "SYNTHETIC-BANK", "Your test code is 482910")
            assertTrue(cap.accepted)
            assertEquals(1, outbox.status(paired.rPeer.id).queued)
            val flushRes = outbox.syncAndFlush(sClient)
            assertEquals(1, flushRes.sent)
            assertEquals(0, flushRes.deferred)
            assertFalse(flushRes.failedStorage)
            assertEquals(0, outbox.status(paired.rPeer.id).queued)

            // 3. Receiver pipeline delivers once and zeroes plaintext buffers.
            val deliveredBodies = mutableListOf<String>()
            var deliveredRef: ReceivedMessage? = null
            val syncRes = ReceiverPipeline(rClient, rCore).sync { msg ->
                deliveredRef = msg
                deliveredBodies.add(msg.body.decodeToString())
            }
            assertEquals(1, syncRes.delivered)
            assertEquals(1, syncRes.acksAccepted)
            assertEquals(listOf("Your test code is 482910"), deliveredBodies)
            val ref = deliveredRef!!
            assertTrue(ref.address.all { it == 0.toByte() })
            assertTrue(ref.body.all { it == 0.toByte() })

            // 4. Unpair on relay -> sender syncAndFlush purges outbox and closes window.
            assertTrue(outbox.capture(paired.rPeer.id, "SYNTHETIC-BANK", "Blocked after unpair").accepted)
            relay.unpair(sId, rId)
            val flushAfterUnpair = outbox.syncAndFlush(sClient)
            assertEquals(0, flushAfterUnpair.sent)
            assertEquals(0, outbox.status(paired.rPeer.id).queued)
            assertFalse(sCore.ready(paired.rPeer.id))
        } finally {
            shell("settings put global auto_time ${origAuto.ifEmpty { "1" }}")
            cleanupStorage(ctx, aliasPrefix, listOf(sId), listOf(sStoreName), wrapDir)
        }
    }
}
