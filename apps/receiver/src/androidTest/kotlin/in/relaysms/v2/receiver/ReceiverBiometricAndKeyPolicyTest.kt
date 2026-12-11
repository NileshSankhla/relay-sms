package `in`.relaysms.v2.receiver

import android.content.Intent
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import `in`.relaysms.v2.crypto.AndroidCrypto
import `in`.relaysms.v2.crypto.AndroidKeystoreKeyWrapper
import `in`.relaysms.v2.crypto.WrappedKeyRole
import `in`.relaysms.v2.platform.AndroidClock
import `in`.relaysms.v2.storage.AndroidStateStore
import java.io.File
import java.security.KeyStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import relay.KeyMissingException
import relay.KeyWrapper
import relay.MessageBuilder
import relay.PairQr
import relay.Pairing
import relay.Peer
import relay.Protocol
import relay.ReceiverWindows
import relay.SigningAuthRequiredException
import relay.StateStore
import relay.generateIdentity

@RunWith(AndroidJUnit4::class)
class ReceiverBiometricAndKeyPolicyTest {
    private fun shell(cmd: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        return pfd.use {
            ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText().trim()
        }
    }

    private fun deleteAliases(vararg aliases: String) {
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            aliases.forEach { if (ks.containsAlias(it)) ks.deleteEntry(it) }
        }
    }

    private fun unlockWithPin() {
        val km = InstrumentationRegistry.getInstrumentation().targetContext.getSystemService(android.app.KeyguardManager::class.java)
        repeat(3) {
            shell("input keyevent 224") // KEYCODE_WAKEUP
            Thread.sleep(400)
            if (!km.isKeyguardLocked && !km.isDeviceLocked) return
            shell("input swipe 500 1800 500 400")
            Thread.sleep(600)
            shell("input text 1234")
            Thread.sleep(300)
            shell("input keyevent 66")
            Thread.sleep(800)
            if (!km.isKeyguardLocked && !km.isDeviceLocked) return
        }
    }

    @Test
    fun probeReceiverKeyPolicyBiometricPromptAndBoxSeparation() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ctx = inst.targetContext
        val suffix = System.nanoTime().toString()
        val origAuto = shell("settings get global auto_time")
        val wrapDir = "recv_wrap_$suffix"
        val aliasPrefix = "relaysms.v2.recv.$suffix"
        val rStoreName = "recv_state_$suffix"
        val rId = "20".repeat(16)
        val sId = "10".repeat(16)

        try {
            unlockWithPin()
            shell("settings put global auto_time 1")
            val wrapper = AndroidKeystoreKeyWrapper(ctx, wrapDir, aliasPrefix)
            val rStore = AndroidStateStore(ctx, rStoreName, initialize = true)

            // 1. Under D1 Option B (0s + BIOMETRIC_STRONG), unauthenticated receiver wrapping fails closed cleanly.
            val unauthedReceiver = Peer(rId, "receiver", "aa".repeat(32), "bb".repeat(32))
            assertThrows(SigningAuthRequiredException::class.java) {
                wrapper.install(unauthedReceiver, ByteArray(64) { 1 }, ByteArray(32) { 2 })
            }
            val ksInit = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            assertFalse(ksInit.containsAlias("$aliasPrefix.sign.$rId"))
            assertFalse(ksInit.containsAlias("$aliasPrefix.box.$rId"))

            // 2. While locked (unlockedDeviceRequired), even prepareReceiverSigningInstall refuses with SigningAuthRequiredException.
            val km = ctx.getSystemService(android.app.KeyguardManager::class.java)
            shell("input keyevent 223") // KEYCODE_SLEEP
            Thread.sleep(1500)
            Log.i("RelayK1Probe", "After SLEEP isDeviceLocked=${km.isDeviceLocked} isKeyguardLocked=${km.isKeyguardLocked}")
            assertThrows(SigningAuthRequiredException::class.java) {
                wrapper.prepareReceiverSigningInstall(rId)
            }
            unlockWithPin()

            // 3. When unlocked, prepareReceiverSigningInstall creates D1 Option B AES-256-GCM wrapping key metadata.
            val prep = wrapper.prepareReceiverSigningInstall(rId)
            assertTrue(prep.userAuthRequired)
            assertEquals(0, prep.authTimeoutSeconds)
            assertTrue(prep.invalidatedByBiometricEnrollment)

            // Confirm BiometricPrompt(BIOMETRIC_STRONG, CryptoObject) opens without device credential fallback and cancel aborts cleanly.
            val intent = Intent(ctx, BiometricProbeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val activity = inst.startActivitySync(intent) as BiometricProbeActivity
            try {
                val info = inst.uiAutomation.serviceInfo
                info.flags = info.flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                inst.uiAutomation.setServiceInfo(info)

                val outcomeCancelled = activity.authenticateForTimeWindow(
                    title = "Biometric Strong Probe",
                    allowDeviceCredential = false,
                    cryptoCipher = prep.cipher
                ) {
                    Thread.sleep(900)
                    val texts = mutableListOf<String>()
                    var cancelBounds: android.graphics.Rect? = null
                    fun walk(node: android.view.accessibility.AccessibilityNodeInfo?) {
                        if (node == null) return
                        val t = node.text?.toString().orEmpty()
                        val d = node.contentDescription?.toString().orEmpty()
                        if (t.isNotEmpty() || d.isNotEmpty()) {
                            val r = android.graphics.Rect().also { node.getBoundsInScreen(it) }
                            texts.add("$t|$d@$r")
                            if (t.equals("Cancel", ignoreCase = true) || d.equals("Cancel", ignoreCase = true)) {
                                if (cancelBounds == null) cancelBounds = r
                            }
                        }
                        for (i in 0 until node.childCount) walk(node.getChild(i))
                    }
                    inst.uiAutomation.windows.forEach { w -> walk(w.root) }
                    inst.uiAutomation.rootInActiveWindow?.let { walk(it) }
                    Log.i("RelayK1Probe", "BIOMETRIC_STRONG UI nodes (${texts.size}): ${texts.take(20)}")
                    assertFalse(
                        "BIOMETRIC_STRONG prompt must not allow device credential fallback: $texts",
                        texts.any { it.contains("Use PIN", ignoreCase = true) || it.contains("Use pattern", ignoreCase = true) }
                    )
                    val tapTarget = cancelBounds
                    if (tapTarget != null) {
                        shell("input tap ${tapTarget.centerX()} ${tapTarget.centerY()}")
                    } else {
                        shell("input keyevent 4")
                    }
                }
                Log.i("RelayK1Probe", "BiometricPrompt(CryptoObject, BIOMETRIC_STRONG) cancel outcome: $outcomeCancelled")
                assertFalse(outcomeCancelled.succeeded)
            } finally {
                wrapper.abortReceiverSigningInstall(prep)
                inst.runOnMainSync { activity.finish() }
            }
            assertFalse(ksInit.containsAlias(prep.alias))

            // 4. Confirm Keystore box-key unauth path works while locked (on unauth wrapper identity) & closeLocal works without signing key,
            // plus K2 missing key detection. (Full finger-1 CryptoObject + finger-2 invalidation of D1 Option B receiver key runs in
            // K1EnrollmentProbeActivity via tools/verify_k1_biometric_emulator.sh.)
            val r2Vault = object : KeyWrapper {
                private lateinit var pair: Pair<ByteArray, ByteArray>
                override fun install(peer: Peer, signingSecret: ByteArray, boxSecret: ByteArray) {
                    pair = signingSecret.copyOf() to boxSecret.copyOf()
                }
                override fun <T> useSigning(peer: Peer, operation: (ByteArray) -> T): T = operation(pair.first)
                override fun <T> useBox(peer: Peer, operation: (ByteArray) -> T): T = operation(pair.second)
            }
            val sVault = object : KeyWrapper {
                private lateinit var pair: Pair<ByteArray, ByteArray>
                override fun install(peer: Peer, signingSecret: ByteArray, boxSecret: ByteArray) {
                    pair = signingSecret.copyOf() to boxSecret.copyOf()
                }
                override fun <T> useSigning(peer: Peer, operation: (ByteArray) -> T): T = operation(pair.first)
                override fun <T> useBox(peer: Peer, operation: (ByteArray) -> T): T = operation(pair.second)
            }
            val sStore = object : StateStore {
                private val m = LinkedHashMap<String, String>()
                override fun <T> atomic(operation: (MutableMap<String, String>) -> T): T = operation(m)
            }
            val r2Peer = generateIdentity(rId, "receiver", r2Vault, AndroidCrypto)
            val sPeer = generateIdentity(sId, "sender", sVault, AndroidCrypto)
            val origin = "https://relay.invalid"
            val rPairing = Pairing(PairQr(r2Peer, origin, "Receiver1", "0".repeat(32)), rStore, AndroidCrypto)
            val sPairing = Pairing(PairQr(sPeer, origin, "Sender1", "0".repeat(32)), sStore, AndroidCrypto)
            val q1 = sPairing.start()
            val (q2, _) = rPairing.confirm(rPairing.inspect(q1.encode()).peer.fingerprint(AndroidCrypto))
            sPairing.confirm(sPairing.inspect(q2.encode()).peer.fingerprint(AndroidCrypto))

            val clock = AndroidClock(ctx) { true }
            val authAt = clock.sample().wall
            val r2Core = Protocol(r2Peer, r2Vault, rStore, clock, AndroidCrypto)
            val sCore = Protocol(sPeer, sVault, sStore, clock, AndroidCrypto)
            val windows2 = ReceiverWindows(r2Peer, r2Vault, rStore, clock, AndroidCrypto, { authAt })
            val grant = windows2.openOrExtend(sPeer.id, 300_000L)
            val builder = MessageBuilder(sPeer, sVault, sStore, sCore, clock, AndroidCrypto)
            assertEquals("accept", sCore.verify("window", grant.blobHex.hexBytes()))
            val msg = builder.build(r2Peer.id, "BANK", "D1-CLOSE-LOCAL-OK").request!!
            var bodyOut = ""
            assertEquals("accept", r2Core.receiveMessage(msg.blobHex.hexBytes()) { bodyOut = it.body.decodeToString() })
            assertEquals("D1-CLOSE-LOCAL-OK", bodyOut)

            val preCloseMsg = builder.build(r2Peer.id, "BANK", "PRE-LOCAL-CLOSE").request!!
            windows2.closeLocal(sPeer.id)
            assertEquals("accept", r2Core.verify("msg", preCloseMsg.blobHex.hexBytes()))
            val postCloseMsg2 = MessageBuilder(sPeer, sVault, sStore, sCore, object : relay.Clock {
                override fun sample(): relay.ClockSample {
                    val s = clock.sample()
                    return s.copy(wall = s.wall + 50L, elapsed = s.elapsed + 50L)
                }
            }, AndroidCrypto).build(r2Peer.id, "BANK", "AFTER-LOCAL-CLOSE").request!!
            assertEquals("consent", r2Core.verify("msg", postCloseMsg2.blobHex.hexBytes()))

            // K2 missing box/sign file on AndroidKeystoreKeyWrapper trips KeyMissingException -> isFailed & isRepairRequired.
            val rMissingCore = Protocol(r2Peer, wrapper, AndroidStateStore(ctx, "${rStoreName}_miss", initialize = true), clock, AndroidCrypto)
            assertThrows(KeyMissingException::class.java) {
                wrapper.useBox(r2Peer) { throw AssertionError("Must throw KeyMissingException") }
            }
            val msg2 = builder.build(r2Peer.id, "BANK", "MISSING-BOX").request!!
            assertEquals("storage_or_key", rMissingCore.verify("msg", msg2.blobHex.hexBytes()))
            assertTrue(rMissingCore.isFailed)
            assertTrue(rMissingCore.isRepairRequired)
            File(ctx.noBackupFilesDir, "${rStoreName}_miss").deleteRecursively()
            File(ctx.noBackupFilesDir, "${rStoreName}_miss_hwm.bin").delete()
            deleteAliases("relaysms.v2.state.aes.${rStoreName}_miss", "relaysms.v2.hwm.aes.${rStoreName}_miss")
        } finally {
            runCatching { unlockWithPin() }
            shell("settings put global auto_time ${origAuto.ifEmpty { "1" }}")
            deleteAliases(
                "$aliasPrefix.sign.$rId",
                "$aliasPrefix.box.$rId",
                "relaysms.v2.state.aes.$rStoreName",
                "relaysms.v2.hwm.aes.$rStoreName"
            )
            File(ctx.noBackupFilesDir, wrapDir).deleteRecursively()
            File(ctx.noBackupFilesDir, rStoreName).deleteRecursively()
            File(ctx.noBackupFilesDir, "${rStoreName}_hwm.bin").delete()
        }
    }

    private fun String.hexBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
