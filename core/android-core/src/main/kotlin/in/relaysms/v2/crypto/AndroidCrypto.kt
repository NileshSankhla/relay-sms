package `in`.relaysms.v2.crypto

import com.goterl.lazysodium.SodiumAndroid
import relay.Crypto

/**
 * Android libsodium adapter implementing [relay.Crypto] via `lazysodium-android` and JNA.
 */
object AndroidCrypto : Crypto {
    private val sodium = SodiumAndroid()

    override fun blake2b256(input: ByteArray): ByteArray {
        val out = ByteArray(32)
        check(sodium.crypto_generichash(out, 32, input, input.size.toLong(), null, 0) == 0) {
            "crypto_generichash failed"
        }
        return out
    }

    override fun signKeypair(): Pair<ByteArray, ByteArray> {
        val pk = ByteArray(32)
        val sk = ByteArray(64)
        check(sodium.crypto_sign_keypair(pk, sk) == 0) { "crypto_sign_keypair failed" }
        return pk to sk
    }

    override fun boxKeypair(): Pair<ByteArray, ByteArray> {
        val pk = ByteArray(32)
        val sk = ByteArray(32)
        check(sodium.crypto_box_keypair(pk, sk) == 0) { "crypto_box_keypair failed" }
        return pk to sk
    }

    override fun signDetached(message: ByteArray, secretKey: ByteArray): ByteArray {
        require(secretKey.size == 64) { "Invalid Ed25519 secret key length" }
        val sig = ByteArray(64)
        check(sodium.crypto_sign_detached(sig, null, message, message.size.toLong(), secretKey) == 0) {
            "crypto_sign_detached failed"
        }
        return sig
    }

    override fun verifyDetached(signature: ByteArray, message: ByteArray, publicKey: ByteArray): Boolean {
        if (signature.size != 64 || publicKey.size != 32) return false
        return sodium.crypto_sign_verify_detached(signature, message, message.size.toLong(), publicKey) == 0
    }

    override fun boxSeal(plaintext: ByteArray, recipientBoxPk: ByteArray): ByteArray {
        require(recipientBoxPk.size == 32) { "Invalid X25519 public key length" }
        val sealed = ByteArray(plaintext.size + 48)
        check(sodium.crypto_box_seal(sealed, plaintext, plaintext.size.toLong(), recipientBoxPk) == 0) {
            "crypto_box_seal failed"
        }
        return sealed
    }

    override fun boxSealOpen(ciphertext: ByteArray, recipientBoxPk: ByteArray, recipientBoxSk: ByteArray): ByteArray? {
        if (ciphertext.size < 48 || recipientBoxPk.size != 32 || recipientBoxSk.size != 32) return null
        val plain = ByteArray(ciphertext.size - 48)
        return if (sodium.crypto_box_seal_open(plain, ciphertext, ciphertext.size.toLong(), recipientBoxPk, recipientBoxSk) == 0) {
            plain
        } else {
            plain.fill(0)
            null
        }
    }
}
