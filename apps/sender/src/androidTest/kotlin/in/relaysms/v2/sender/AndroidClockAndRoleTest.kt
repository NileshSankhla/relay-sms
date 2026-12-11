package `in`.relaysms.v2.sender

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import `in`.relaysms.v2.crypto.AndroidCrypto
import `in`.relaysms.v2.sender.SenderTestHarness.cleanupStorage
import `in`.relaysms.v2.sender.SenderTestHarness.createPairedSenderAndSimulatedReceiver
import `in`.relaysms.v2.sender.SenderTestHarness.shell
import `in`.relaysms.v2.platform.AndroidClock
import `in`.relaysms.v2.platform.AndroidSmsRoleObserver
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import relay.MessageBuilder
import relay.Outbox
import relay.Protocol
import relay.ReceiverWindows

@RunWith(AndroidJUnit4::class)
class AndroidClockAndRoleTest {
    @Test
    fun clockDetectsAutomaticTimeChangeAndBootCountChangeAndRoleLossClosesWindow() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = System.nanoTime().toString()
        val origAuto = shell("settings get global auto_time")
        val origBoot = shell("settings get global boot_count")
        val sStoreName = "clk_s_$suffix"
        val wrapDir = "clk_wrap_$suffix"
        val aliasPrefix = "relaysms.v2.clk.$suffix"
        val sId = "10".repeat(16)
        val rId = "20".repeat(16)

        try {
            shell("settings put global auto_time 1")
            val roleHeld = AtomicBoolean(true)
            val clock = AndroidClock(ctx) { roleHeld.get() }
            val initialSample = clock.sample()
            val authAt = initialSample.wall
            assertTrue(initialSample.automatic)
            assertTrue(initialSample.boot.startsWith("boot-"))
            assertTrue(initialSample.hasRole)

            // Real RoleManager observer returns false safely when app does not hold ROLE_SMS.
            assertFalse(AndroidSmsRoleObserver(ctx).isSmsRoleHeld())

            val paired = createPairedSenderAndSimulatedReceiver(ctx, wrapDir, aliasPrefix, sStoreName, sId, rId)
            val sCore = Protocol(paired.sPeer, paired.sWrapper, paired.sStore, clock, AndroidCrypto)
            Protocol(paired.rPeer, paired.rVault, paired.rStore, clock, AndroidCrypto)
            val outbox = Outbox(
                paired.sPeer,
                MessageBuilder(paired.sPeer, paired.sWrapper, paired.sStore, sCore, clock, AndroidCrypto),
                paired.sStore,
                sCore
            )
            val windows = ReceiverWindows(
                paired.rPeer,
                paired.rVault,
                paired.rStore,
                clock,
                AndroidCrypto,
                { authAt }
            )

            // 1. Open grant -> active window opens -> auto_time toggled off closes window immediately.
            val g1 = windows.openOrExtend(paired.sPeer.id, 300_000L)
            assertEquals("accept", sCore.verify("window", g1.blobHex.hexBytes()))
            assertTrue(sCore.ready(paired.rPeer.id))

            shell("settings put global auto_time 0")
            assertFalse(clock.sample().automatic)
            assertFalse(sCore.ready(paired.rPeer.id))

            // 2. Restore auto_time=1 -> open seq 2 -> queue SMS -> boot_count increment closes window & purges outbox.
            shell("settings put global auto_time 1")
            val g2 = windows.openOrExtend(paired.sPeer.id, 300_000L)
            assertEquals("accept", sCore.verify("window", g2.blobHex.hexBytes()))
            assertTrue(sCore.ready(paired.rPeer.id))
            assertTrue(outbox.capture(paired.rPeer.id, "DEMO", "BOOT-PURGE-CHECK").accepted)
            assertEquals(1, outbox.status(paired.rPeer.id).queued)

            val nextBoot = (origBoot.toIntOrNull() ?: 1) + 1
            shell("settings put global boot_count $nextBoot")
            assertEquals("boot-$nextBoot", clock.sample().boot)
            assertFalse(sCore.ready(paired.rPeer.id))
            assertEquals(0, outbox.status(paired.rPeer.id).queued)

            // 3. Re-open seq 3 -> role loss closes window & purges outbox.
            val g3 = windows.openOrExtend(paired.sPeer.id, 300_000L)
            assertEquals("accept", sCore.verify("window", g3.blobHex.hexBytes()))
            assertTrue(sCore.ready(paired.rPeer.id))
            assertTrue(outbox.capture(paired.rPeer.id, "DEMO", "ROLE-LOSS-CHECK").accepted)
            roleHeld.set(false)
            assertFalse(sCore.ready(paired.rPeer.id))
            assertEquals(0, outbox.status(paired.rPeer.id).queued)
        } finally {
            shell("settings put global auto_time ${origAuto.ifEmpty { "1" }}")
            if (origBoot.toIntOrNull() != null) {
                shell("settings put global boot_count $origBoot")
            }
            cleanupStorage(ctx, aliasPrefix, listOf(sId), listOf(sStoreName), wrapDir)
        }
    }
}
