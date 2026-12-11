package `in`.relaysms.v2.receiver

import android.app.Activity
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher

class BiometricProbeActivity : Activity() {
    data class AuthOutcome(
        val succeeded: Boolean,
        val errorCode: Int? = null,
        val errorText: String? = null,
        val cipherFromCallback: Cipher? = null
    )

    fun authenticateForTimeWindow(
        title: String = "Unlock window signing",
        allowDeviceCredential: Boolean = true,
        cryptoCipher: Cipher? = null,
        beforeWait: (() -> Unit)? = null
    ): AuthOutcome {
        val latch = CountDownLatch(1)
        var result = AuthOutcome(succeeded = false, errorText = "Timed out")
        val cancel = CancellationSignal()
        val authenticators = if (allowDeviceCredential) {
            BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
        } else {
            BiometricManager.Authenticators.BIOMETRIC_STRONG
        }

        runOnUiThread {
            val builder = BiometricPrompt.Builder(this)
                .setTitle(title)
                .setAllowedAuthenticators(authenticators)
            if (!allowDeviceCredential) {
                builder.setNegativeButton("Cancel", mainExecutor) { _, _ ->
                    result = AuthOutcome(succeeded = false, errorText = "Cancelled")
                    latch.countDown()
                }
            }
            val prompt = builder.build()
            val callback = object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(res: BiometricPrompt.AuthenticationResult) {
                    result = AuthOutcome(succeeded = true, cipherFromCallback = res.cryptoObject?.cipher)
                    latch.countDown()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    result = AuthOutcome(succeeded = false, errorCode = errorCode, errorText = errString.toString())
                    latch.countDown()
                }
            }
            try {
                if (cryptoCipher != null) {
                    prompt.authenticate(BiometricPrompt.CryptoObject(cryptoCipher), cancel, mainExecutor, callback)
                } else {
                    prompt.authenticate(cancel, mainExecutor, callback)
                }
            } catch (t: Throwable) {
                result = AuthOutcome(succeeded = false, errorText = "${t.javaClass.name}: ${t.message}")
                latch.countDown()
            }
        }
        beforeWait?.invoke()
        if (!latch.await(15, TimeUnit.SECONDS)) {
            runOnUiThread { cancel.cancel() }
        }
        return result
    }
}
