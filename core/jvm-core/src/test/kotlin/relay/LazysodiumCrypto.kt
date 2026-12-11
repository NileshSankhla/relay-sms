package relay

import com.goterl.lazysodium.SodiumJava

/** JVM test adapter backed by lazysodium-java 5.2.0. Never bundled in main/Android runtime. */
internal object LazysodiumCrypto : Crypto {
    private val sodium = SodiumJava()

    override fun blake2b256(input: ByteArray): ByteArray {
        val out = ByteArray(32)
        check(sodium.crypto_generichash(out, 32, input, input.size.toLong(), null, 0) == 0)
        return out
    }

    override fun signKeypair(): Pair<ByteArray, ByteArray> {
        val pk = ByteArray(32)
        val sk = ByteArray(64)
        check(sodium.crypto_sign_keypair(pk, sk) == 0)
        return pk to sk
    }

    override fun boxKeypair(): Pair<ByteArray, ByteArray> {
        val pk = ByteArray(32)
        val sk = ByteArray(32)
        check(sodium.crypto_box_keypair(pk, sk) == 0)
        return pk to sk
    }

    override fun signDetached(message: ByteArray, secretKey: ByteArray): ByteArray {
        val sig = ByteArray(64)
        check(sodium.crypto_sign_detached(sig, null, message, message.size.toLong(), secretKey) == 0)
        return sig
    }

    override fun verifyDetached(signature: ByteArray, message: ByteArray, publicKey: ByteArray): Boolean =
        sodium.crypto_sign_verify_detached(signature, message, message.size.toLong(), publicKey) == 0

    override fun boxSeal(plaintext: ByteArray, recipientBoxPk: ByteArray): ByteArray {
        val sealed = ByteArray(plaintext.size + 48)
        check(sodium.crypto_box_seal(sealed, plaintext, plaintext.size.toLong(), recipientBoxPk) == 0)
        return sealed
    }

    override fun boxSealOpen(ciphertext: ByteArray, recipientBoxPk: ByteArray, recipientBoxSk: ByteArray): ByteArray? {
        if (ciphertext.size < 48) return null
        val plain = ByteArray(ciphertext.size - 48)
        return if (sodium.crypto_box_seal_open(plain, ciphertext, ciphertext.size.toLong(), recipientBoxPk, recipientBoxSk) == 0) {
            plain
        } else {
            plain.fill(0)
            null
        }
    }

    fun seedKeypairs(index: Int): Triple<Pair<ByteArray, ByteArray>, Pair<ByteArray, ByteArray>, Pair<ByteArray, ByteArray>> {
        val signPk = ByteArray(32); val signSk = ByteArray(64)
        val boxPk = ByteArray(32); val boxSk = ByteArray(32)
        val signSeed = ByteArray(32) { (index * 64 + it).toByte() }
        val boxSeed = ByteArray(32) { (index * 64 + 32 + it).toByte() }
        check(sodium.crypto_sign_seed_keypair(signPk, signSk, signSeed) == 0)
        check(sodium.crypto_box_seed_keypair(boxPk, boxSk, boxSeed) == 0)
        return Triple(signPk to signSk, boxPk to boxSk, signSeed to boxSeed)
    }
}

internal val Peer.fingerprint: String get() = fingerprint(LazysodiumCrypto)
