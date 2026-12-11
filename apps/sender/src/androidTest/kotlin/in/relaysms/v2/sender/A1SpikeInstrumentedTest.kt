package `in`.relaysms.v2.sender

import androidx.test.ext.junit.runners.AndroidJUnit4
import `in`.relaysms.v2.crypto.AndroidCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class A1SpikeInstrumentedTest {
    @Test
    fun lazysodiumOpensSealedBoxAndVerifiesSignatureOnAndroid() {
        val (signPk, signSk) = AndroidCrypto.signKeypair()
        val (boxPk, boxSk) = AndroidCrypto.boxKeypair()
        val digest = AndroidCrypto.blake2b256("relaysms-a1-spike".toByteArray(Charsets.UTF_8))
        assertTrue(digest.size == 32)

        val payload = "A1_SPIKE_PAYLOAD_VERIFIED".toByteArray(Charsets.UTF_8)
        val sig = AndroidCrypto.signDetached(payload, signSk)
        assertTrue(AndroidCrypto.verifyDetached(sig, payload, signPk))

        val tampered = payload.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }
        assertFalse(AndroidCrypto.verifyDetached(sig, tampered, signPk))

        val sealed = AndroidCrypto.boxSeal(payload + sig, boxPk)
        val opened = AndroidCrypto.boxSealOpen(sealed, boxPk, boxSk)
        assertNotNull(opened)
        assertArrayEquals(payload + sig, opened)

        val wrongKeySealed = sealed.copyOf().apply { this[0] = (this[0].toInt() xor 1).toByte() }
        assertNull(AndroidCrypto.boxSealOpen(wrongKeySealed, boxPk, boxSk))

        signSk.fill(0)
        boxSk.fill(0)
    }
}
