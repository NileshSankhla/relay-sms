package `in`.relaysms.v2

import android.app.Activity
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.util.Log
import `in`.relaysms.v2.crypto.AndroidCrypto
import `in`.relaysms.v2.crypto.AndroidKeystoreKeyWrapper
import `in`.relaysms.v2.crypto.WrappedKeyRole
import `in`.relaysms.v2.platform.AndroidClock
import `in`.relaysms.v2.platform.SmsRoleObserver
import `in`.relaysms.v2.storage.AndroidStateStore
import java.io.File
import java.security.KeyStore
import relay.KeyInvalidatedException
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

/**
 * Debug/r8Verify-only harness activity (excluded from `release` APK) driven by
 * `scripts/e2e/verify_k1_biometric_emulator.sh` to verify real fingerprint CryptoObject auth
 * and second-fingerprint invalidation against Android Keystore2 in `in.relaysms.v2`.
 */
class K1EnrollmentProbeActivity : Activity() {
    companion object {
        private const val TAG = "RelayK1Enrollment"
        private const val WRAP_DIR = "k1probe_wrap"
        private const val ALIAS_PREFIX = "relaysms.v2.k1probe"
        private const val STORE_NAME = "k1probe_state"
        private val R_ID = "20".repeat(16)
        private val S_ID = "10".repeat(16)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val phase = intent.getStringExtra("phase").orEmpty()
        try {
            when (phase) {
                "prepare" -> runPreparePhase()
                "verify_invalidated" -> runVerifyInvalidatedPhase()
                "matrix_create" -> runMatrixCreate()
                "matrix_check" -> runMatrixCheck()
                "cleanup" -> {
                    cleanupProbeState()
                    Log.i(TAG, "K1_CLEANUP_PASS")
                    finish()
                }
                else -> {
                    Log.e(TAG, "K1_FAIL unknown phase=$phase")
                    finish()
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "K1_FAIL phase=$phase: ${t.javaClass.name}: ${t.message}", t)
            finish()
        }
    }

    private fun runPreparePhase() {
        cleanupProbeState()
        val wrapper = AndroidKeystoreKeyWrapper(this, WRAP_DIR, ALIAS_PREFIX)
        val rStore = AndroidStateStore(this, STORE_NAME, initialize = true)

        // Confirm unauthenticated receiver install fails closed under D4 Option B.
        val unauthedInstall = runCatching { generateIdentity(R_ID, "receiver", wrapper, AndroidCrypto) }.exceptionOrNull()
        require(unauthedInstall is SigningAuthRequiredException) {
            "Expected SigningAuthRequiredException for unauthenticated receiver install, got ${unauthedInstall?.javaClass?.name}"
        }

        val pending = wrapper.prepareReceiverSigningInstall(R_ID)
        val cancelInstall = CancellationSignal()
        BiometricPrompt.Builder(this)
            .setTitle("K1 Lock Signing Key")
            .setSubtitle("Touch finger 1 to create receiver key")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButton("Cancel", mainExecutor) { _, _ ->
                wrapper.abortReceiverSigningInstall(pending)
                Log.e(TAG, "K1_PHASE1_FAIL install cancelled")
                finish()
            }
            .build()
            .authenticate(
                BiometricPrompt.CryptoObject(pending.cipher),
                cancelInstall,
                mainExecutor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                        try {
                            val encCipher = result.cryptoObject?.cipher ?: error("Missing encrypt cipher from callback")
                            val rPeer = wrapper.generateReceiverIdentityWithCipher(R_ID, AndroidCrypto, pending, encCipher)
                            val signMeta = wrapper.metadataFor(R_ID, WrappedKeyRole.SIGNING)!!
                            require(signMeta.userAuthRequired && signMeta.authTimeoutSeconds == 0 && signMeta.invalidatedByBiometricEnrollment) {
                                "Expected Option B receiver signing metadata (0s BIOMETRIC_STRONG, bioInvalidated=true), got $signMeta"
                            }
                            // Without a fresh per-use CryptoObject, direct useSigning MUST fail closed even when unlocked.
                            val unauthedErr = runCatching { wrapper.useSigning(rPeer) { it.size } }.exceptionOrNull()
                            require(unauthedErr is SigningAuthRequiredException) {
                                "Expected SigningAuthRequiredException without CryptoObject, got ${unauthedErr?.javaClass?.name}"
                            }
                            Log.i(TAG, "K1_INSTALL_AUTH_OK")
                            promptOpenWindowWithBiometric(wrapper, rStore, rPeer)
                        } catch (t: Throwable) {
                            wrapper.abortReceiverSigningInstall(pending)
                            Log.e(TAG, "K1_PHASE1_FAIL ${t.javaClass.name}: ${t.message}", t)
                            finish()
                        }
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                        wrapper.abortReceiverSigningInstall(pending)
                        Log.e(TAG, "K1_PHASE1_FAIL code=$errorCode err=$errString")
                        finish()
                    }
                }
            )
    }

    private fun promptOpenWindowWithBiometric(
        wrapper: AndroidKeystoreKeyWrapper,
        rStore: AndroidStateStore,
        rPeer: Peer
    ) {
        val cipher = wrapper.prepareSigningCipher(rPeer)
        val cancel = CancellationSignal()
        val prompt = BiometricPrompt.Builder(this)
            .setTitle("K1 Biometric Prepare")
            .setSubtitle("Touch finger 1 to sign window")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButton("Cancel", mainExecutor) { _, _ ->
                Log.e(TAG, "K1_PHASE1_FAIL cancelled")
                finish()
            }
            .build()

        prompt.authenticate(
            BiometricPrompt.CryptoObject(cipher),
            cancel,
            mainExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    try {
                        val cbCipher = result.cryptoObject?.cipher ?: error("Missing cipher from callback")
                        val singleUseKeys = wrapper.singleUseSigningWrapper(rPeer, cbCipher)
                        val sVault = inMemorySenderVault()
                        val sStore = inMemoryStore()
                        val sPeer = generateIdentity(S_ID, "sender", sVault, AndroidCrypto)
                        val origin = "https://relay.invalid"
                        val rPairing = Pairing(PairQr(rPeer, origin, "Receiver1", "0".repeat(32)), rStore, AndroidCrypto)
                        val sPairing = Pairing(PairQr(sPeer, origin, "Sender1", "0".repeat(32)), sStore, AndroidCrypto)
                        val q1 = sPairing.start()
                        val (q2, _) = rPairing.confirm(rPairing.inspect(q1.encode()).peer.fingerprint(AndroidCrypto))
                        sPairing.confirm(sPairing.inspect(q2.encode()).peer.fingerprint(AndroidCrypto))

                        val authAt = System.currentTimeMillis()
                        val clock = AndroidClock(this@K1EnrollmentProbeActivity, SmsRoleObserver { true })
                        val rCore = Protocol(rPeer, wrapper, rStore, clock, AndroidCrypto)
                        val sCore = Protocol(sPeer, sVault, sStore, clock, AndroidCrypto)
                        val windows = ReceiverWindows(rPeer, singleUseKeys, rStore, clock, AndroidCrypto, { authAt })
                        val grant = windows.openOrExtend(sPeer.id, 300_000L)
                        require(grant.blobHex.isNotEmpty())
                        require(sCore.verify("window", grant.blobHex.hexBytes()) == "accept")
                        val msg = MessageBuilder(sPeer, sVault, sStore, sCore, clock, AndroidCrypto)
                            .build(rPeer.id, "BANK", "D1-OPTION-B-OK").request!!
                        var delivered = ""
                        require(rCore.receiveMessage(msg.blobHex.hexBytes()) { delivered = it.body.decodeToString() } == "accept")
                        require(delivered == "D1-OPTION-B-OK")
                        // Confirm single-use cipher cannot be reused for a second signing call without fresh BiometricPrompt.
                        val reuseErr = runCatching { windows.openOrExtend(sPeer.id, 300_000L) }.exceptionOrNull()
                        require(reuseErr is SigningAuthRequiredException) {
                            "Expected SigningAuthRequiredException on second signing use, got ${reuseErr?.javaClass?.name}"
                        }
                        rStore.atomic { m ->
                            m["k1probe_r_sign_pk"] = rPeer.signPk
                            m["k1probe_r_box_pk"] = rPeer.boxPk
                        }
                        Log.i(TAG, "K1_PHASE1_PASS grant=${grant.clientMsgId} blobBytes=${grant.blobHex.length / 2}")
                    } catch (t: Throwable) {
                        Log.e(TAG, "K1_PHASE1_FAIL ${t.javaClass.name}: ${t.message}", t)
                    } finally {
                        finish()
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    Log.e(TAG, "K1_PHASE1_FAIL code=$errorCode err=$errString")
                    finish()
                }
            }
        )
    }

    private fun runVerifyInvalidatedPhase() {
        val wrapper = AndroidKeystoreKeyWrapper(this, WRAP_DIR, ALIAS_PREFIX)
        val rStore = AndroidStateStore(this, STORE_NAME, initialize = false)
        val (rSignPk, rBoxPk) = rStore.atomic { m ->
            m.getValue("k1probe_r_sign_pk") to m.getValue("k1probe_r_box_pk")
        }
        val rPeer = Peer(R_ID, "receiver", rSignPk, rBoxPk)
        val clock = AndroidClock(this, SmsRoleObserver { true })
        val rCore = Protocol(rPeer, wrapper, rStore, clock, AndroidCrypto)

        // 1. Empirical check of the Option B receiver signing key (0s + AUTH_BIOMETRIC_STRONG):
        // Enrolling a second fingerprint MUST permanently invalidate the actual receiver signing key.
        val signMeta = wrapper.metadataFor(R_ID, WrappedKeyRole.SIGNING)!!
        require(signMeta.userAuthRequired && signMeta.authTimeoutSeconds == 0 && signMeta.invalidatedByBiometricEnrollment) {
            "Expected Option B receiver signing metadata, got $signMeta"
        }
        val prepErr = runCatching { wrapper.prepareSigningCipher(rPeer) }.exceptionOrNull()
        require(prepErr is KeyInvalidatedException) {
            "Expected KeyInvalidatedException on prepareSigningCipher(rPeer) after new enrollment, got ${prepErr?.javaClass?.name}:${prepErr?.message}"
        }
        val directErr = runCatching { wrapper.useSigning(rPeer) { it.size } }.exceptionOrNull()
        require(directErr is KeyInvalidatedException) {
            "Expected KeyInvalidatedException on useSigning(rPeer) after new enrollment, got ${directErr?.javaClass?.name}:${directErr?.message}"
        }

        // 2. Box decryption key MUST STILL WORK with no authentication & no invalidation.
        val sealed = AndroidCrypto.boxSeal("BOX_STILL_WORKS_AFTER_REENROLL".toByteArray(), rPeer.boxPk.hexBytes())
        val opened = wrapper.useBox(rPeer) { sk -> AndroidCrypto.boxSealOpen(sealed, rPeer.boxPk.hexBytes(), sk) }
        require(opened?.decodeToString() == "BOX_STILL_WORKS_AFTER_REENROLL") { "Box decryption failed after re-enrollment" }

        // 3. Local close of active ledger MUST STILL WORK without touching the signing key.
        val windows = ReceiverWindows(rPeer, wrapper, rStore, clock, AndroidCrypto, { clock.sample().wall })
        windows.closeLocal(S_ID)
        val grantClosed = rStore.atomic { m ->
            m.entries.any { (k, v) -> k.startsWith("grant/") && !v.endsWith(":") }
        }
        require(grantClosed) { "Expected closeLocal to mark active grant closed in ledger" }

        Log.i(
            TAG,
            "K1_PHASE2_PASS invByBio=${signMeta.invalidatedByBiometricEnrollment} timeoutSec=${signMeta.authTimeoutSeconds} prepErr=${prepErr.javaClass.simpleName} signErr=${directErr.javaClass.simpleName} boxDecrypted=true closeLocal=true rCoreFailed=${rCore.isFailed}"
        )
        cleanupProbeState()
        finish()
    }

    private fun runMatrixCreate() {
        val configs = listOf(
            Triple("k1probe_m_cred_1800", 1800, android.security.keystore.KeyProperties.AUTH_BIOMETRIC_STRONG or android.security.keystore.KeyProperties.AUTH_DEVICE_CREDENTIAL),
            Triple("k1probe_m_bio_1800", 1800, android.security.keystore.KeyProperties.AUTH_BIOMETRIC_STRONG),
            Triple("k1probe_m_bio_0", 0, android.security.keystore.KeyProperties.AUTH_BIOMETRIC_STRONG)
        )
        val gen = javax.crypto.KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        for ((alias, timeout, types) in configs) {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
            val spec = android.security.keystore.KeyGenParameterSpec.Builder(
                alias,
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(timeout, types)
                .setInvalidatedByBiometricEnrollment(true)
                .setUnlockedDeviceRequired(true)
                .build()
            gen.init(spec)
            val key = gen.generateKey()
            val factory = javax.crypto.SecretKeyFactory.getInstance(key.algorithm, "AndroidKeyStore")
            val info = factory.getKeySpec(key, android.security.keystore.KeyInfo::class.java) as android.security.keystore.KeyInfo
            Log.i(TAG, "MATRIX_CREATE $alias authReq=${info.isUserAuthenticationRequired} timeout=${info.userAuthenticationValidityDurationSeconds} types=${info.userAuthenticationType} invByBio=${info.isInvalidatedByBiometricEnrollment}")
        }
        val cancel = CancellationSignal()
        BiometricPrompt.Builder(this)
            .setTitle("Matrix Bio Auth")
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
            .setNegativeButton("Cancel", mainExecutor) { _, _ -> finish() }
            .build()
            .authenticate(cancel, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                    val key = ks.getKey("k1probe_m_bio_1800", null) as javax.crypto.SecretKey
                    val ok = runCatching {
                        javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").init(javax.crypto.Cipher.ENCRYPT_MODE, key)
                    }
                    Log.i(TAG, "MATRIX_CREATE_POST_BIO_AUTH m_bio_1800 err=${ok.exceptionOrNull()?.javaClass?.name}")
                    Log.i(TAG, "MATRIX_CREATE_DONE")
                    finish()
                }
                override fun onAuthenticationError(code: Int, err: CharSequence) {
                    Log.e(TAG, "MATRIX_CREATE_ERR $code $err")
                    finish()
                }
            })
    }

    private fun runMatrixCheck() {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        for (alias in listOf("k1probe_m_cred_1800", "k1probe_m_bio_1800", "k1probe_m_bio_0")) {
            val key = ks.getKey(alias, null) as? javax.crypto.SecretKey
            val outcome = runCatching {
                val c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
                c.init(javax.crypto.Cipher.ENCRYPT_MODE, key)
            }
            val err = outcome.exceptionOrNull()
            val root = generateSequence(err) { it.cause }.lastOrNull()
            Log.i(TAG, "MATRIX_CHECK $alias err=${err?.javaClass?.name}:${err?.message} cause=${err?.cause?.javaClass?.name} root=${root?.javaClass?.name}:${root?.message}")
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        }
        Log.i(TAG, "MATRIX_CHECK_DONE")
        finish()
    }

    private fun cleanupProbeState() {
        runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            listOf(
                "$ALIAS_PREFIX.sign.$R_ID",
                "$ALIAS_PREFIX.box.$R_ID",
                "relaysms.v2.state.aes.$STORE_NAME",
                "relaysms.v2.hwm.aes.$STORE_NAME"
            ).forEach { if (ks.containsAlias(it)) ks.deleteEntry(it) }
        }
        File(noBackupFilesDir, WRAP_DIR).deleteRecursively()
        File(noBackupFilesDir, STORE_NAME).deleteRecursively()
        File(noBackupFilesDir, "${STORE_NAME}_hwm.bin").delete()
    }

    private fun inMemorySenderVault() = object : KeyWrapper {
        private lateinit var pair: Pair<ByteArray, ByteArray>
        override fun install(peer: Peer, signingSecret: ByteArray, boxSecret: ByteArray) {
            pair = signingSecret.copyOf() to boxSecret.copyOf()
        }
        override fun <T> useSigning(peer: Peer, operation: (ByteArray) -> T): T = operation(pair.first)
        override fun <T> useBox(peer: Peer, operation: (ByteArray) -> T): T = operation(pair.second)
    }

    private fun inMemoryStore() = object : StateStore {
        private val map = LinkedHashMap<String, String>()
        override fun <T> atomic(operation: (MutableMap<String, String>) -> T): T = operation(map)
    }

    private fun String.hexBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
}
