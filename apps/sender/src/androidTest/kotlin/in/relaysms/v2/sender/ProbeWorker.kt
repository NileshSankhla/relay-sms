package `in`.relaysms.v2.sender

import android.content.Context
import android.os.Bundle
import android.os.Process
import `in`.relaysms.v2.crypto.AndroidCrypto
import `in`.relaysms.v2.crypto.AndroidKeystoreKeyWrapper
import `in`.relaysms.v2.crypto.WrappedKeyRole
import java.io.File
import java.security.KeyStore
import relay.Peer
import relay.generateIdentity

object ProbeWorker {
    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    private fun String.hexBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @JvmStatic
    fun handle(ctx: Context, code: Int, args: Bundle): Bundle {
        val dirName = args.getString("dirName")!!
        val aliasPrefix = args.getString("aliasPrefix")!!
        return when (code) {
            KeyWrapProbeService.TX_GENERATE -> {
                val peerId = args.getString("peerId")!!
                val challenge = args.getByteArray("challenge")!!
                val wrapper = AndroidKeystoreKeyWrapper(ctx, dirName, aliasPrefix)
                val peer = generateIdentity(peerId, "sender", wrapper, AndroidCrypto)
                val meta = wrapper.metadataFor(peerId, WrappedKeyRole.SIGNING)!!
                val sig = wrapper.useSigning(peer) { signSk -> AndroidCrypto.signDetached(challenge, signSk) }
                Bundle().apply {
                    putInt("pid", Process.myPid())
                    putString("id", peer.id)
                    putString("role", peer.role)
                    putString("signPk", peer.signPk)
                    putString("boxPk", peer.boxPk)
                    putByteArray("sig", sig)
                    putString("backing", meta.backing.name)
                    putBoolean("fallback", meta.strongBoxFallbackUsed)
                }
            }
            KeyWrapProbeService.TX_UNWRAP_AND_VERIFY -> {
                val peer = Peer(
                    args.getString("id")!!,
                    args.getString("role")!!,
                    args.getString("signPk")!!,
                    args.getString("boxPk")!!
                )
                val challenge2 = args.getByteArray("challenge2")!!
                val sealedForPeer = args.getByteArray("sealed")!!
                val wrapper = AndroidKeystoreKeyWrapper(ctx, dirName, aliasPrefix)
                val sig2 = wrapper.useSigning(peer) { signSk -> AndroidCrypto.signDetached(challenge2, signSk) }
                val opened = wrapper.useBox(peer) { boxSk ->
                    AndroidCrypto.boxSealOpen(sealedForPeer, peer.boxPk.hexBytes(), boxSk)
                }
                Bundle().apply {
                    putInt("pid", Process.myPid())
                    putByteArray("sig2", sig2)
                    putString("openedHex", opened?.toHex())
                }
            }
            KeyWrapProbeService.TX_CLEANUP -> {
                val peerId = args.getString("peerId")!!
                val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                listOf("$aliasPrefix.sign.$peerId", "$aliasPrefix.box.$peerId").forEach { alias ->
                    if (ks.containsAlias(alias)) ks.deleteEntry(alias)
                }
                File(ctx.noBackupFilesDir, dirName).deleteRecursively()
                Bundle()
            }
            else -> throw IllegalArgumentException("Unsupported tx code: $code")
        }
    }
}
