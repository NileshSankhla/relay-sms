package `in`.relaysms.v2.sender

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import `in`.relaysms.v2.crypto.AndroidCrypto
import `in`.relaysms.v2.crypto.AndroidKeystoreKeyWrapper
import `in`.relaysms.v2.crypto.WrappedKeyRole
import `in`.relaysms.v2.sender.SenderTestHarness.deleteKeystoreAliases
import java.io.File
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import relay.KeyMissingException
import relay.Peer
import relay.generateIdentity

@RunWith(AndroidJUnit4::class)
class WrappedKeyProcessDeathTest {
    private fun bindProbe(hostCtx: Context, testCtx: Context): Pair<ServiceConnection, IBinder> {
        val intent = Intent(testCtx, KeyWrapProbeService::class.java)
        val latch = CountDownLatch(1)
        val ref = AtomicReference<IBinder?>()
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                ref.set(service)
                latch.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        assertTrue(hostCtx.bindService(intent, conn, Context.BIND_AUTO_CREATE))
        assertTrue("Probe service bound within 10s", latch.await(10, TimeUnit.SECONDS))
        return conn to ref.get()!!
    }

    private fun awaitBinderDeath(binder: IBinder, blockAfterLink: () -> Unit) {
        val died = CountDownLatch(1)
        val recipient = IBinder.DeathRecipient { died.countDown() }
        binder.linkToDeath(recipient, 0)
        try {
            blockAfterLink()
            assertTrue("Secondary process binder death not observed within 5s", died.await(5, TimeUnit.SECONDS))
        } finally {
            runCatching { binder.unlinkToDeath(recipient, 0) }
        }
    }

    @Test
    fun senderWrappedKeysSurviveProcessDeathAndMissingAliasThrowsKeyMissingWithoutRecreating() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val hostCtx = instrumentation.targetContext
        val testCtx = instrumentation.context
        val suffix = System.nanoTime().toString()
        val dirName = "keywrap_test_$suffix"
        val aliasPrefix = "relaysms.v2.testwrap.$suffix"
        val peerId = "10".repeat(16)
        val challenge1 = "first-process-challenge".toByteArray(Charsets.UTF_8)
        val challenge2 = "second-process-challenge".toByteArray(Charsets.UTF_8)

        try {
            // 1. Bind secondary Linux process :keywrap_probe, generate & wrap sender keys in AndroidKeyStore.
            val (conn1, binder1) = bindProbe(hostCtx, testCtx)
            val genBundle: Bundle = Parcel.obtain().let { data ->
                val reply = Parcel.obtain()
                try {
                    data.writeBundle(Bundle().apply {
                        putString("dirName", dirName)
                        putString("aliasPrefix", aliasPrefix)
                        putString("peerId", peerId)
                        putByteArray("challenge", challenge1)
                    })
                    assertTrue(binder1.transact(KeyWrapProbeService.TX_GENERATE, data, reply, 0))
                    reply.readException()
                    reply.readBundle(javaClass.classLoader)!!
                } finally {
                    data.recycle()
                    reply.recycle()
                }
            }
            val pid1 = genBundle.getInt("pid")
            val peer = Peer(
                genBundle.getString("id")!!,
                genBundle.getString("role")!!,
                genBundle.getString("signPk")!!,
                genBundle.getString("boxPk")!!
            )
            assertTrue(AndroidCrypto.verifyDetached(genBundle.getByteArray("sig")!!, challenge1, peer.signPk.hexBytes()))

            awaitBinderDeath(binder1) {
                Parcel.obtain().let { data ->
                    val reply = Parcel.obtain()
                    try {
                        assertTrue(binder1.transact(KeyWrapProbeService.TX_KILL_SELF, data, reply, 0))
                        reply.readException()
                    } finally {
                        data.recycle()
                        reply.recycle()
                    }
                }
                hostCtx.unbindService(conn1)
            }

            // 2. Fresh secondary OS process unwraps both separate keys cleanly.
            val secretPlain = "AFTER_PROCESS_DEATH_SECRET".toByteArray(Charsets.UTF_8)
            val sealedForPeer = AndroidCrypto.boxSeal(secretPlain, peer.boxPk.hexBytes())
            val (conn2, binder2) = bindProbe(hostCtx, testCtx)
            try {
                val res2: Bundle = Parcel.obtain().let { data ->
                    val reply = Parcel.obtain()
                    try {
                        data.writeBundle(Bundle().apply {
                            putString("dirName", dirName)
                            putString("aliasPrefix", aliasPrefix)
                            putString("id", peer.id)
                            putString("role", peer.role)
                            putString("signPk", peer.signPk)
                            putString("boxPk", peer.boxPk)
                            putByteArray("challenge2", challenge2)
                            putByteArray("sealed", sealedForPeer)
                        })
                        assertTrue(binder2.transact(KeyWrapProbeService.TX_UNWRAP_AND_VERIFY, data, reply, 0))
                        reply.readException()
                        reply.readBundle(javaClass.classLoader)!!
                    } finally {
                        data.recycle()
                        reply.recycle()
                    }
                }
                assertNotEquals("Must run in a freshly spawned OS process", pid1, res2.getInt("pid"))
                assertTrue(AndroidCrypto.verifyDetached(res2.getByteArray("sig2")!!, challenge2, peer.signPk.hexBytes()))
                assertEquals(secretPlain.toHex(), res2.getString("openedHex"))

                Parcel.obtain().let { data ->
                    val reply = Parcel.obtain()
                    try {
                        data.writeBundle(Bundle().apply {
                            putString("dirName", dirName)
                            putString("aliasPrefix", aliasPrefix)
                            putString("peerId", peerId)
                        })
                        assertTrue(binder2.transact(KeyWrapProbeService.TX_CLEANUP, data, reply, 0))
                        reply.readException()
                    } finally {
                        data.recycle()
                        reply.recycle()
                    }
                }
            } finally {
                runCatching { hostCtx.unbindService(conn2) }
            }

            // 3. Sender policy Q2 + K1 + K2: separate aliases, zero auth requirement on sender,
            //    public binding verified before unwrapping, buffers zeroed, and missing alias throws KeyMissingException
            //    WITHOUT silently creating a new Keystore key.
            val localAliasPrefix = "$aliasPrefix.local"
            val localWrapper = AndroidKeystoreKeyWrapper(hostCtx, "${dirName}_local", localAliasPrefix)
            val localPeer = generateIdentity(peerId, "sender", localWrapper, AndroidCrypto)
            val signMeta = localWrapper.metadataFor(peerId, WrappedKeyRole.SIGNING)!!
            val boxMeta = localWrapper.metadataFor(peerId, WrappedKeyRole.BOX)!!
            assertFalse(signMeta.userAuthRequired)
            assertFalse(boxMeta.userAuthRequired)
            assertFalse(signMeta.invalidatedByBiometricEnrollment)
            assertFalse(signMeta.unlockedDeviceRequired)

            val wrongPeer = localPeer.copy(boxPk = "ff".repeat(32))
            assertThrows(IllegalStateException::class.java) {
                localWrapper.useSigning(wrongPeer) { throw AssertionError("must not unwrap") }
            }
            var capturedSignRef: ByteArray? = null
            var capturedBoxRef: ByteArray? = null
            localWrapper.useSigning(localPeer) { signSk ->
                capturedSignRef = signSk
                assertTrue(signSk.any { it != 0.toByte() })
            }
            localWrapper.useBox(localPeer) { boxSk ->
                capturedBoxRef = boxSk
                assertTrue(boxSk.any { it != 0.toByte() })
            }
            assertTrue(capturedSignRef!!.all { it == 0.toByte() })
            assertTrue(capturedBoxRef!!.all { it == 0.toByte() })

            // K2: Delete signing Keystore alias -> useSigning throws KeyMissingException, does NOT recreate alias,
            //     while box alias still unwraps cleanly.
            val signAlias = "$localAliasPrefix.sign.$peerId"
            deleteKeystoreAliases(signAlias)
            assertThrows(KeyMissingException::class.java) {
                localWrapper.useSigning(localPeer) { throw AssertionError("must fail with KeyMissingException") }
            }
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            assertFalse("Unwrap must NEVER recreate missing Keystore alias", ks.containsAlias(signAlias))
            assertEquals(32, localWrapper.useBox(localPeer) { it.size })
        } finally {
            deleteKeystoreAliases("$aliasPrefix.local.sign.$peerId", "$aliasPrefix.local.box.$peerId")
            File(hostCtx.noBackupFilesDir, "${dirName}_local").deleteRecursively()
            File(testCtx.noBackupFilesDir, dirName).deleteRecursively()
        }
    }
}
