package `in`.relaysms.v2.sender

import android.content.Context
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import `in`.relaysms.v2.crypto.AndroidCrypto
import `in`.relaysms.v2.crypto.AndroidKeystoreKeyWrapper
import `in`.relaysms.v2.platform.AndroidClock
import `in`.relaysms.v2.platform.SmsRoleObserver
import `in`.relaysms.v2.storage.AndroidStateStore
import java.io.File
import java.security.KeyStore
import relay.Confirmation
import relay.KeyWrapper
import relay.PairQr
import relay.Pairing
import relay.Peer
import relay.StateStore
import relay.generateIdentity

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
internal fun String.hexBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

internal class InMemoryTestVault : KeyWrapper {
    private val keys = mutableMapOf<String, Pair<ByteArray, ByteArray>>()
    override fun install(peer: Peer, signingSecret: ByteArray, boxSecret: ByteArray) {
        keys[peer.id] = signingSecret.copyOf() to boxSecret.copyOf()
    }
    override fun <T> useSigning(peer: Peer, operation: (ByteArray) -> T): T {
        val copy = keys.getValue(peer.id).first.copyOf()
        return try { operation(copy) } finally { copy.fill(0) }
    }
    override fun <T> useBox(peer: Peer, operation: (ByteArray) -> T): T {
        val copy = keys.getValue(peer.id).second.copyOf()
        return try { operation(copy) } finally { copy.fill(0) }
    }
}

internal class InMemoryTestStore : StateStore {
    private val map = LinkedHashMap<String, String>()
    override fun <T> atomic(operation: (MutableMap<String, String>) -> T): T {
        val next = HashMap(map)
        val res = operation(next)
        map.clear()
        map.putAll(next)
        return res
    }
}

internal object SenderTestHarness {
    fun shell(cmd: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
        return pfd.use {
            ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText().trim()
        }
    }

    fun deleteKeystoreAliases(vararg aliases: String) {
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            aliases.forEach { if (ks.containsAlias(it)) ks.deleteEntry(it) }
        }
    }

    fun cleanupStorage(
        ctx: Context,
        aliasPrefix: String,
        peerIds: List<String>,
        storeNames: List<String>,
        wrapDir: String
    ) {
        val aliases = peerIds.filter { it.isNotEmpty() }.flatMap {
            listOf("$aliasPrefix.sign.$it", "$aliasPrefix.box.$it")
        } + storeNames.flatMap {
            listOf("relaysms.v2.state.aes.$it", "relaysms.v2.hwm.aes.$it")
        }
        deleteKeystoreAliases(*aliases.toTypedArray())
        storeNames.forEach { name ->
            File(ctx.noBackupFilesDir, name).deleteRecursively()
            File(ctx.noBackupFilesDir, "${name}_hwm.bin").delete()
        }
        File(ctx.noBackupFilesDir, wrapDir).deleteRecursively()
    }

    data class PairedSenderAndSimulatedReceiver(
        val sWrapper: AndroidKeystoreKeyWrapper,
        val rVault: KeyWrapper,
        val sStore: AndroidStateStore,
        val rStore: StateStore,
        val sPeer: Peer,
        val rPeer: Peer,
        val rConfirm: Confirmation,
        val sConfirm: Confirmation
    )

    fun createPairedSenderAndSimulatedReceiver(
        ctx: Context,
        wrapDir: String,
        aliasPrefix: String,
        sStoreName: String,
        sId: String,
        rId: String
    ): PairedSenderAndSimulatedReceiver {
        val sWrapper = AndroidKeystoreKeyWrapper(ctx, wrapDir, aliasPrefix)
        val rVault = InMemoryTestVault()
        val sStore = AndroidStateStore(ctx, sStoreName, initialize = true)
        val rStore = InMemoryTestStore()
        val sPeer = generateIdentity(sId, "sender", sWrapper, AndroidCrypto)
        val rPeer = generateIdentity(rId, "receiver", rVault, AndroidCrypto)

        val origin = "https://relay.invalid"
        val sPairing = Pairing(PairQr(sPeer, origin, "Sender1", "0".repeat(32)), sStore, AndroidCrypto)
        val rPairing = Pairing(PairQr(rPeer, origin, "Receiver1", "0".repeat(32)), rStore, AndroidCrypto)
        val q1 = sPairing.start()
        val (q2, rConfirm) = rPairing.confirm(rPairing.inspect(q1.encode()).peer.fingerprint(AndroidCrypto))
        val (_, sConfirm) = sPairing.confirm(sPairing.inspect(q2.encode()).peer.fingerprint(AndroidCrypto))
        return PairedSenderAndSimulatedReceiver(sWrapper, rVault, sStore, rStore, sPeer, rPeer, rConfirm, sConfirm)
    }

    fun newClock(ctx: Context, roleObserver: SmsRoleObserver): Pair<AndroidClock, Long> {
        val clock = AndroidClock(ctx, roleObserver)
        val authAt = clock.sample().wall
        return clock to authAt
    }
}
