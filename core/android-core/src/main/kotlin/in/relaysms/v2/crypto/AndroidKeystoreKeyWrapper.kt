package `in`.relaysms.v2.crypto

import android.content.Context
import android.content.pm.PackageManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import android.security.keystore.UserNotAuthenticatedException
import `in`.relaysms.v2.storage.writeFileAtomically
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.KeyStore
import java.security.MessageDigest
import java.security.ProviderException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import relay.Crypto
import relay.KeyInvalidatedException
import relay.KeyMissingException
import relay.KeyWrapper
import relay.Peer
import relay.SigningAuthRequiredException

enum class KeyBacking { STRONGBOX, TEE, SOFTWARE_EMULATOR }

enum class WrappedKeyRole { SIGNING, BOX }

data class WrappingKeyMetadata(
    val peerId: String,
    val keyRole: WrappedKeyRole,
    val peerRole: String,
    val backing: KeyBacking,
    val strongBoxFallbackUsed: Boolean,
    val userAuthRequired: Boolean,
    val authTimeoutSeconds: Int,
    val invalidatedByBiometricEnrollment: Boolean,
    val unlockedDeviceRequired: Boolean
)

internal data class ActualKeyInfo(
    val backing: KeyBacking,
    val userAuthRequired: Boolean,
    val authTimeoutSeconds: Int,
    val invalidatedByBiometricEnrollment: Boolean
)

internal object KeystoreAesGcmHelper {
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    const val RECEIVER_SIGNING_AUTH_TIMEOUT_SECONDS = 0

    fun hasStrongBoxFeature(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)

    fun createNewAesGcmKey(
        context: Context,
        alias: String,
        requireReceiverSigningPolicy: Boolean
    ): Triple<SecretKey, ActualKeyInfo, Boolean> {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        check(!ks.containsAlias(alias)) { "Keystore alias already exists: $alias" }
        var fallback = false
        val tryStrongBox = hasStrongBoxFeature(context)
        val key = if (tryStrongBox) {
            try {
                generateAesKey(alias, strongBox = true, receiverSigningPolicy = requireReceiverSigningPolicy)
            } catch (_: StrongBoxUnavailableException) {
                fallback = true
                generateAesKey(alias, strongBox = false, receiverSigningPolicy = requireReceiverSigningPolicy)
            } catch (_: ProviderException) {
                fallback = true
                generateAesKey(alias, strongBox = false, receiverSigningPolicy = requireReceiverSigningPolicy)
            }
        } else {
            generateAesKey(alias, strongBox = false, receiverSigningPolicy = requireReceiverSigningPolicy)
        }
        return Triple(key, readKeyInfo(key), fallback)
    }

    /** K2: Unwrap paths never auto-create missing aliases; missing keys fail cleanly with KeyMissingException. */
    fun loadExistingAesGcmKey(alias: String): Pair<SecretKey, KeyBacking> {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (!ks.containsAlias(alias)) {
            throw KeyMissingException("Keystore wrapping alias missing: $alias")
        }
        val key = (ks.getKey(alias, null) as? SecretKey)
            ?: throw KeyMissingException("Keystore entry missing or not a SecretKey: $alias")
        return key to readKeyInfo(key).backing
    }

    fun deleteAliasQuietly(alias: String) {
        runCatching {
            val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (ks.containsAlias(alias)) ks.deleteEntry(alias)
        }
    }

    fun encryptAesGcm(key: SecretKey, aad: ByteArray, plaintext: ByteArray): Pair<ByteArray, ByteArray> {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(aad)
        val iv = cipher.iv
        check(iv.size == 12) { "Unexpected GCM IV length: ${iv.size}" }
        val ct = cipher.doFinal(plaintext)
        return iv to ct
    }

    fun decryptAesGcm(key: SecretKey, aad: ByteArray, iv: ByteArray, ciphertext: ByteArray): ByteArray {
        check(iv.size == 12) { "Invalid GCM IV length" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        return cipher.doFinal(ciphertext)
    }

    fun sealChecksummedEnvelope(version: Byte, key: SecretKey, aad: ByteArray, body: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256").digest(body)
        val plain = ByteArray(32 + body.size).apply {
            digest.copyInto(this, 0)
            body.copyInto(this, 32)
        }
        return try {
            val (iv, ct) = encryptAesGcm(key, aad, plain)
            ByteArrayOutputStream(2 + iv.size + ct.size).also { out ->
                DataOutputStream(out).use { d ->
                    d.writeByte(version.toInt())
                    d.writeByte(iv.size)
                    d.write(iv)
                    d.write(ct)
                }
            }.toByteArray()
        } finally {
            plain.fill(0)
        }
    }

    fun openChecksummedEnvelope(
        expectedVersion: Byte,
        key: SecretKey,
        aad: ByteArray,
        wire: ByteArray,
        contextMessage: String
    ): ByteArray {
        val plain = try {
            DataInputStream(ByteArrayInputStream(wire)).use { d ->
                check(d.readByte() == expectedVersion) { "Unsupported envelope version" }
                val ivLen = d.readUnsignedByte()
                check(ivLen == 12) { "Invalid GCM IV length" }
                val iv = ByteArray(ivLen).also { d.readFully(it) }
                val ct = ByteArray(d.available()).also { d.readFully(it) }
                decryptAesGcm(key, aad, iv, ct)
            }
        } catch (t: Throwable) {
            mapKeystoreThrowable(t, contextMessage)
        }
        return try {
            check(plain.size >= 32) { "Corrupt envelope payload" }
            val expectedHash = plain.copyOfRange(0, 32)
            val actualHash = MessageDigest.getInstance("SHA-256").apply {
                update(plain, 32, plain.size - 32)
            }.digest()
            check(MessageDigest.isEqual(expectedHash, actualHash)) { "Envelope checksum mismatch" }
            plain.copyOfRange(32, plain.size)
        } finally {
            plain.fill(0)
        }
    }

    fun mapKeystoreThrowable(t: Throwable, contextMessage: String): Nothing {
        var cur: Throwable? = t
        while (cur != null) {
            when (cur) {
                is KeyMissingException -> throw cur
                is KeyInvalidatedException -> throw cur
                is SigningAuthRequiredException -> throw cur
                is KeyPermanentlyInvalidatedException ->
                    throw KeyInvalidatedException("Keystore key permanently invalidated ($contextMessage)", cur)
                is UserNotAuthenticatedException ->
                    throw SigningAuthRequiredException("User authentication required ($contextMessage)", cur)
            }
            val msg = cur.message.orEmpty()
            if (msg.contains("KEY_USER_NOT_AUTHENTICATED") ||
                msg.contains("User not authenticated") ||
                msg.contains("DEVICE_LOCKED") ||
                msg.contains("Device locked", ignoreCase = true) ||
                msg.contains("device is locked", ignoreCase = true)
            ) {
                throw SigningAuthRequiredException("User authentication or unlock required ($contextMessage)", cur)
            }
            if (msg.contains("KEY_PERMANENTLY_INVALIDATED")) {
                throw KeyInvalidatedException("Keystore key permanently invalidated ($contextMessage)", cur)
            }
            cur = cur.cause
        }
        throw IllegalStateException("Keystore operation failed ($contextMessage)", t)
    }

    private fun generateAesKey(alias: String, strongBox: Boolean, receiverSigningPolicy: Boolean): SecretKey {
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val builder = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .setIsStrongBoxBacked(strongBox)

        if (receiverSigningPolicy) {
            builder
                .setUserAuthenticationRequired(true)
                .setUserAuthenticationParameters(
                    RECEIVER_SIGNING_AUTH_TIMEOUT_SECONDS,
                    KeyProperties.AUTH_BIOMETRIC_STRONG
                )
                .setInvalidatedByBiometricEnrollment(true)
                .setUnlockedDeviceRequired(true)
        } else {
            builder.setUserAuthenticationRequired(false)
        }
        gen.init(builder.build())
        return gen.generateKey()
    }

    fun readKeyInfo(key: SecretKey): ActualKeyInfo {
        val factory = SecretKeyFactory.getInstance(key.algorithm, ANDROID_KEYSTORE)
        val info = factory.getKeySpec(key, KeyInfo::class.java) as KeyInfo
        val backing = when (info.securityLevel) {
            KeyProperties.SECURITY_LEVEL_STRONGBOX -> KeyBacking.STRONGBOX
            KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> KeyBacking.TEE
            else -> KeyBacking.SOFTWARE_EMULATOR
        }
        return ActualKeyInfo(
            backing = backing,
            userAuthRequired = info.isUserAuthenticationRequired,
            authTimeoutSeconds = info.userAuthenticationValidityDurationSeconds,
            invalidatedByBiometricEnrollment = info.isInvalidatedByBiometricEnrollment
        )
    }
}

/**
 * Android Keystore-backed [KeyWrapper] with separate signing and box AES-256-GCM wrapping keys under `noBackupFilesDir`.
 *
 * Key policy (D1 Option B — strict per-use K1 biometric binding):
 * - Sender (`role == "sender"`): no user-auth or unlocked-device gating on either key (background SMS capture).
 * - Receiver (`role == "receiver"`): signing key uses `setUserAuthenticationRequired(true)`,
 *   `setUserAuthenticationParameters(0, AUTH_BIOMETRIC_STRONG)`,
 *   `setInvalidatedByBiometricEnrollment(true)`, `setUnlockedDeviceRequired(true)`;
 *   each `open`, `extend`, and signed `close` requires a `BiometricPrompt.CryptoObject` (`BIOMETRIC_STRONG`)
 *   via [singleUseSigningWrapper], and enrolling a new biometric permanently invalidates the signing key.
 *   Box key has no auth gating so incoming OTPs decrypt while locked inside an active window.
 */
class AndroidKeystoreKeyWrapper(
    private val context: Context,
    private val directoryName: String = "relay_keywrap",
    private val aliasPrefix: String = "relaysms.v2.wrap"
) : KeyWrapper {
    private val dir: Path = context.noBackupFilesDir.toPath().resolve(directoryName).also {
        Files.createDirectories(it)
    }.toRealPath()
    private val lockPath: Path = dir.resolve("keywrap.lock")

    private fun aliasFor(peerId: String, role: WrappedKeyRole): String = when (role) {
        WrappedKeyRole.SIGNING -> "$aliasPrefix.sign.$peerId"
        WrappedKeyRole.BOX -> "$aliasPrefix.box.$peerId"
    }

    private fun fileFor(peerId: String, role: WrappedKeyRole): Path = when (role) {
        WrappedKeyRole.SIGNING -> dir.resolve("wrapped-sign-$peerId.bin")
        WrappedKeyRole.BOX -> dir.resolve("wrapped-box-$peerId.bin")
    }

    private fun aadFor(peer: Peer, keyRole: WrappedKeyRole): ByteArray {
        val roleBytes = peer.role.toByteArray(Charsets.UTF_8)
        val tag = if (keyRole == WrappedKeyRole.SIGNING) "sign" else "box"
        return ByteArrayOutputStream().apply {
            write("relaysms/v2/keywrap/$tag\u0000".toByteArray(Charsets.US_ASCII))
            write(peer.id.hexToBytes())
            write(roleBytes.size)
            write(roleBytes)
            write(peer.signPk.hexToBytes())
            write(peer.boxPk.hexToBytes())
        }.toByteArray()
    }

    class PendingSigningInstall internal constructor(
        val peerId: String,
        val alias: String,
        val cipher: Cipher,
        internal val keyInfo: ActualKeyInfo,
        val strongBoxFallbackUsed: Boolean
    ) {
        val backing: KeyBacking get() = keyInfo.backing
        val userAuthRequired: Boolean get() = keyInfo.userAuthRequired
        val authTimeoutSeconds: Int get() = keyInfo.authTimeoutSeconds
        val invalidatedByBiometricEnrollment: Boolean get() = keyInfo.invalidatedByBiometricEnrollment
    }

    override fun install(peer: Peer, signingSecret: ByteArray, boxSecret: ByteArray) {
        require(signingSecret.size == 64 && boxSecret.size == 32) { "Invalid private key lengths" }
        synchronized(monitor) {
            FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
                channel.lock().use {
                    val signTarget = fileFor(peer.id, WrappedKeyRole.SIGNING)
                    val boxTarget = fileFor(peer.id, WrappedKeyRole.BOX)
                    check(!Files.exists(signTarget) && !Files.exists(boxTarget)) {
                        "Identity already wrapped for ${peer.id}"
                    }
                    val signAlias = aliasFor(peer.id, WrappedKeyRole.SIGNING)
                    val boxAlias = aliasFor(peer.id, WrappedKeyRole.BOX)
                    val receiverSigning = (peer.role == "receiver")
                    var signCreated = false
                    var boxCreated = false
                    try {
                        wrapSingleSecretLocked(
                            peer = peer,
                            keyRole = WrappedKeyRole.SIGNING,
                            alias = signAlias,
                            target = signTarget,
                            secret = signingSecret,
                            receiverSigningPolicy = receiverSigning
                        )
                        signCreated = true
                        wrapSingleSecretLocked(
                            peer = peer,
                            keyRole = WrappedKeyRole.BOX,
                            alias = boxAlias,
                            target = boxTarget,
                            secret = boxSecret,
                            receiverSigningPolicy = false
                        )
                        boxCreated = true
                    } catch (t: Throwable) {
                        if (signCreated) {
                            KeystoreAesGcmHelper.deleteAliasQuietly(signAlias)
                            Files.deleteIfExists(signTarget)
                        }
                        if (boxCreated) {
                            KeystoreAesGcmHelper.deleteAliasQuietly(boxAlias)
                            Files.deleteIfExists(boxTarget)
                        }
                        throw t
                    }
                }
            }
        }
    }

    /**
     * Step 1 of D1 Option B receiver identity wrapping: creates the AES-256-GCM Keystore wrapping key
     * (`0s + BIOMETRIC_STRONG`, invalidated on new biometric enrollment, unlocked-device required) and
     * initializes an `ENCRYPT_MODE` [Cipher] for `BiometricPrompt.CryptoObject`.
     */
    fun prepareReceiverSigningInstall(peerId: String): PendingSigningInstall = synchronized(monitor) {
        FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
            channel.lock().use {
                val signTarget = fileFor(peerId, WrappedKeyRole.SIGNING)
                val boxTarget = fileFor(peerId, WrappedKeyRole.BOX)
                check(!Files.exists(signTarget) && !Files.exists(boxTarget)) {
                    "Identity already wrapped for $peerId"
                }
                val signAlias = aliasFor(peerId, WrappedKeyRole.SIGNING)
                var created = false
                try {
                    val (wrappingKey, keyInfo, fallbackUsed) = KeystoreAesGcmHelper.createNewAesGcmKey(
                        context = context,
                        alias = signAlias,
                        requireReceiverSigningPolicy = true
                    )
                    created = true
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                        init(Cipher.ENCRYPT_MODE, wrappingKey)
                    }
                    PendingSigningInstall(
                        peerId = peerId,
                        alias = signAlias,
                        cipher = cipher,
                        keyInfo = keyInfo,
                        strongBoxFallbackUsed = fallbackUsed
                    )
                } catch (t: Throwable) {
                    if (created) KeystoreAesGcmHelper.deleteAliasQuietly(signAlias)
                    KeystoreAesGcmHelper.mapKeystoreThrowable(t, "prepareReceiverSigningInstall")
                }
            }
        }
    }

    /** Removes an uncommitted receiver signing wrapping key created by [prepareReceiverSigningInstall]. */
    fun abortReceiverSigningInstall(pending: PendingSigningInstall) = synchronized(monitor) {
        FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
            channel.lock().use {
                if (!Files.exists(fileFor(pending.peerId, WrappedKeyRole.SIGNING))) {
                    KeystoreAesGcmHelper.deleteAliasQuietly(pending.alias)
                }
            }
        }
    }

    /** Step 2 of D1 Option B receiver identity wrapping using the `BiometricPrompt`-authenticated cipher. */
    fun installReceiverWithCipher(
        peer: Peer,
        signingSecret: ByteArray,
        boxSecret: ByteArray,
        pending: PendingSigningInstall,
        authenticatedCipher: Cipher
    ) {
        require(peer.role == "receiver" && peer.id == pending.peerId) { "Invalid receiver peer for pending install" }
        require(signingSecret.size == 64 && boxSecret.size == 32) { "Invalid private key lengths" }
        synchronized(monitor) {
            FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
                channel.lock().use {
                    val signTarget = fileFor(peer.id, WrappedKeyRole.SIGNING)
                    val boxTarget = fileFor(peer.id, WrappedKeyRole.BOX)
                    check(!Files.exists(signTarget) && !Files.exists(boxTarget)) {
                        "Identity already wrapped for ${peer.id}"
                    }
                    val boxAlias = aliasFor(peer.id, WrappedKeyRole.BOX)
                    var signWritten = false
                    var boxWritten = false
                    try {
                        writeWrappedSecretLocked(
                            peer = peer,
                            keyRole = WrappedKeyRole.SIGNING,
                            alias = pending.alias,
                            target = signTarget,
                            secret = signingSecret,
                            receiverSigningPolicy = true,
                            cipher = authenticatedCipher,
                            keyInfo = pending.keyInfo,
                            fallbackUsed = pending.strongBoxFallbackUsed
                        )
                        signWritten = true
                        wrapSingleSecretLocked(
                            peer = peer,
                            keyRole = WrappedKeyRole.BOX,
                            alias = boxAlias,
                            target = boxTarget,
                            secret = boxSecret,
                            receiverSigningPolicy = false
                        )
                        boxWritten = true
                    } catch (t: Throwable) {
                        KeystoreAesGcmHelper.deleteAliasQuietly(pending.alias)
                        if (signWritten) Files.deleteIfExists(signTarget)
                        if (boxWritten) {
                            KeystoreAesGcmHelper.deleteAliasQuietly(boxAlias)
                            Files.deleteIfExists(boxTarget)
                        }
                        throw t
                    }
                }
            }
        }
    }

    fun generateReceiverIdentityWithCipher(
        id: String,
        crypto: Crypto,
        pending: PendingSigningInstall,
        authenticatedCipher: Cipher
    ): Peer {
        val (signPk, signSk) = crypto.signKeypair()
        val (boxPk, boxSk) = crypto.boxKeypair()
        try {
            require(signPk.size == 32 && signSk.size == 64 && boxPk.size == 32 && boxSk.size == 32)
            return Peer(id, "receiver", signPk.toHexString(), boxPk.toHexString()).also {
                installReceiverWithCipher(it, signSk, boxSk, pending, authenticatedCipher)
            }
        } finally {
            signSk.fill(0)
            boxSk.fill(0)
        }
    }

    private fun wrapSingleSecretLocked(
        peer: Peer,
        keyRole: WrappedKeyRole,
        alias: String,
        target: Path,
        secret: ByteArray,
        receiverSigningPolicy: Boolean
    ) {
        val (wrappingKey, keyInfo, fallbackUsed) = KeystoreAesGcmHelper.createNewAesGcmKey(
            context = context,
            alias = alias,
            requireReceiverSigningPolicy = receiverSigningPolicy
        )
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(Cipher.ENCRYPT_MODE, wrappingKey)
            }
            writeWrappedSecretLocked(
                peer = peer,
                keyRole = keyRole,
                alias = alias,
                target = target,
                secret = secret,
                receiverSigningPolicy = receiverSigningPolicy,
                cipher = cipher,
                keyInfo = keyInfo,
                fallbackUsed = fallbackUsed
            )
        } catch (t: Throwable) {
            KeystoreAesGcmHelper.deleteAliasQuietly(alias)
            KeystoreAesGcmHelper.mapKeystoreThrowable(t, "install ${keyRole.name}")
        }
    }

    private fun writeWrappedSecretLocked(
        peer: Peer,
        keyRole: WrappedKeyRole,
        alias: String,
        target: Path,
        secret: ByteArray,
        receiverSigningPolicy: Boolean,
        cipher: Cipher,
        keyInfo: ActualKeyInfo,
        fallbackUsed: Boolean
    ) {
        try {
            cipher.updateAAD(aadFor(peer, keyRole))
            val iv = cipher.iv
            require(iv.size == 12)
            val ciphertext = cipher.doFinal(secret)
            val encoded = ByteArrayOutputStream().also { out ->
                DataOutputStream(out).use { d ->
                    d.writeByte(3)
                    d.writeUTF(keyRole.name)
                    d.writeUTF(keyInfo.backing.name)
                    d.writeBoolean(fallbackUsed)
                    d.writeBoolean(keyInfo.userAuthRequired)
                    d.writeInt(keyInfo.authTimeoutSeconds)
                    d.writeBoolean(keyInfo.invalidatedByBiometricEnrollment)
                    d.writeBoolean(receiverSigningPolicy) // unlockedDeviceRequired
                    d.writeUTF(peer.id)
                    d.writeUTF(peer.role)
                    d.writeUTF(peer.signPk)
                    d.writeUTF(peer.boxPk)
                    d.writeByte(iv.size)
                    d.write(iv)
                    d.writeInt(ciphertext.size)
                    d.write(ciphertext)
                }
            }.toByteArray()
            writeFileAtomically(target, "wrap-${keyRole.name.lowercase()}-", encoded)
        } catch (t: Throwable) {
            KeystoreAesGcmHelper.deleteAliasQuietly(alias)
            KeystoreAesGcmHelper.mapKeystoreThrowable(t, "install ${keyRole.name}")
        }
    }

    private data class StoredWrappedEnvelope(
        val meta: WrappingKeyMetadata,
        val iv: ByteArray,
        val ciphertext: ByteArray
    )

    private fun readAndVerifyEnvelopeLocked(peer: Peer, keyRole: WrappedKeyRole): StoredWrappedEnvelope {
        val target = fileFor(peer.id, keyRole)
        if (!Files.isRegularFile(target)) {
            throw KeyMissingException("Wrapped ${keyRole.name.lowercase()} file missing for ${peer.id}")
        }
        val raw = Files.readAllBytes(target)
        DataInputStream(ByteArrayInputStream(raw)).use { d ->
            check(d.readByte().toInt() == 3) { "Unsupported keywrap format" }
            val storedKeyRole = WrappedKeyRole.valueOf(d.readUTF())
            check(storedKeyRole == keyRole) { "Wrapped key role mismatch" }
            val backing = KeyBacking.valueOf(d.readUTF())
            val fallback = d.readBoolean()
            val userAuth = d.readBoolean()
            val timeoutSec = d.readInt()
            val bioInvalidated = d.readBoolean()
            val unlockedReq = d.readBoolean()
            val storedId = d.readUTF()
            val storedRole = d.readUTF()
            val storedSignPk = d.readUTF()
            val storedBoxPk = d.readUTF()
            // Verify public-key binding BEFORE unwrapping.
            check(
                storedId == peer.id &&
                    storedRole == peer.role &&
                    storedSignPk == peer.signPk &&
                    storedBoxPk == peer.boxPk
            ) { "Public key binding mismatch" }
            val expectedLen = if (keyRole == WrappedKeyRole.SIGNING) 64 else 32
            val ivLen = d.readUnsignedByte()
            check(ivLen == 12) { "Invalid GCM IV length" }
            val iv = ByteArray(ivLen).also { d.readFully(it) }
            val ctLen = d.readInt()
            check(ctLen in expectedLen + 16..4096) { "Invalid wrapped ciphertext length" }
            val ct = ByteArray(ctLen).also { d.readFully(it) }
            return StoredWrappedEnvelope(
                meta = WrappingKeyMetadata(
                    peerId = peer.id,
                    keyRole = keyRole,
                    peerRole = storedRole,
                    backing = backing,
                    strongBoxFallbackUsed = fallback,
                    userAuthRequired = userAuth,
                    authTimeoutSeconds = timeoutSec,
                    invalidatedByBiometricEnrollment = bioInvalidated,
                    unlockedDeviceRequired = unlockedReq
                ),
                iv = iv,
                ciphertext = ct
            )
        }
    }

    override fun <T> useSigning(peer: Peer, operation: (ByteArray) -> T): T =
        unwrapAndUse(peer, WrappedKeyRole.SIGNING, 64, providedCipher = null, operation = operation)

    override fun <T> useBox(peer: Peer, operation: (ByteArray) -> T): T =
        unwrapAndUse(peer, WrappedKeyRole.BOX, 32, providedCipher = null, operation = operation)

    /** Prepare a decrypt Cipher for callers attempting BiometricPrompt CryptoObject binding. */
    fun prepareSigningCipher(peer: Peer): Cipher = synchronized(monitor) {
        FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
            channel.lock().use {
                val env = readAndVerifyEnvelopeLocked(peer, WrappedKeyRole.SIGNING)
                val (wrappingKey, _) = KeystoreAesGcmHelper.loadExistingAesGcmKey(aliasFor(peer.id, WrappedKeyRole.SIGNING))
                try {
                    Cipher.getInstance("AES/GCM/NoPadding").apply {
                        init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(128, env.iv))
                    }
                } catch (t: Throwable) {
                    KeystoreAesGcmHelper.mapKeystoreThrowable(t, "prepareSigningCipher")
                }
            }
        }
    }

    fun <T> useSigningWithCipher(peer: Peer, authenticatedCipher: Cipher, operation: (ByteArray) -> T): T =
        unwrapAndUse(peer, WrappedKeyRole.SIGNING, 64, providedCipher = authenticatedCipher, operation = operation)

    /**
     * Returns a single-use [KeyWrapper] binding a `BiometricPrompt.CryptoObject` [authenticatedCipher]
     * for one [useSigning] operation under D1 Option B per-use strong-biometric authentication,
     * while delegating [useBox] and [install] to `this`. Reusing it throws [SigningAuthRequiredException].
     */
    fun singleUseSigningWrapper(expectedPeer: Peer, authenticatedCipher: Cipher): KeyWrapper {
        val consumed = java.util.concurrent.atomic.AtomicBoolean(false)
        return object : KeyWrapper {
            override fun install(peer: Peer, signingSecret: ByteArray, boxSecret: ByteArray) =
                this@AndroidKeystoreKeyWrapper.install(peer, signingSecret, boxSecret)

            override fun <T> useSigning(peer: Peer, operation: (ByteArray) -> T): T {
                require(peer == expectedPeer) { "Peer mismatch for authenticated signing cipher" }
                if (!consumed.compareAndSet(false, true)) {
                    throw SigningAuthRequiredException("Authenticated signing cipher already consumed")
                }
                return useSigningWithCipher(peer, authenticatedCipher, operation)
            }

            override fun <T> useBox(peer: Peer, operation: (ByteArray) -> T): T =
                this@AndroidKeystoreKeyWrapper.useBox(peer, operation)
        }
    }

    private fun <T> unwrapAndUse(
        peer: Peer,
        keyRole: WrappedKeyRole,
        expectedSecretBytes: Int,
        providedCipher: Cipher?,
        operation: (ByteArray) -> T
    ): T {
        val unwrapped: ByteArray = synchronized(monitor) {
            FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
                channel.lock().use {
                    val env = readAndVerifyEnvelopeLocked(peer, keyRole)
                    val (wrappingKey, _) = KeystoreAesGcmHelper.loadExistingAesGcmKey(aliasFor(peer.id, keyRole))
                    try {
                        val cipher = providedCipher ?: Cipher.getInstance("AES/GCM/NoPadding").apply {
                            init(Cipher.DECRYPT_MODE, wrappingKey, GCMParameterSpec(128, env.iv))
                        }
                        cipher.updateAAD(aadFor(peer, keyRole))
                        cipher.doFinal(env.ciphertext).also {
                            check(it.size == expectedSecretBytes) { "Unexpected unwrapped key length" }
                        }
                    } catch (t: Throwable) {
                        KeystoreAesGcmHelper.mapKeystoreThrowable(t, "unwrap ${keyRole.name}")
                    }
                }
            }
        }
        return try {
            operation(unwrapped)
        } finally {
            unwrapped.fill(0)
        }
    }

    fun metadataFor(peerId: String, keyRole: WrappedKeyRole): WrappingKeyMetadata? = synchronized(monitor) {
        val target = fileFor(peerId, keyRole)
        if (!Files.isRegularFile(target)) return null
        val raw = Files.readAllBytes(target)
        DataInputStream(ByteArrayInputStream(raw)).use { d ->
            check(d.readByte().toInt() == 3)
            val roleParsed = WrappedKeyRole.valueOf(d.readUTF())
            val backing = KeyBacking.valueOf(d.readUTF())
            val fallback = d.readBoolean()
            val userAuth = d.readBoolean()
            val timeoutSec = d.readInt()
            val bioInvalidated = d.readBoolean()
            val unlockedReq = d.readBoolean()
            d.readUTF() // storedId
            val peerRole = d.readUTF()
            return WrappingKeyMetadata(
                peerId = peerId,
                keyRole = roleParsed,
                peerRole = peerRole,
                backing = backing,
                strongBoxFallbackUsed = fallback,
                userAuthRequired = userAuth,
                authTimeoutSeconds = timeoutSec,
                invalidatedByBiometricEnrollment = bioInvalidated,
                unlockedDeviceRequired = unlockedReq
            )
        }
    }

    enum class ReceiverKeyHealth {
        HEALTHY,
        AUTH_REQUIRED_OR_LOCKED,
        INVALIDATED,
        MISSING
    }

    /** Checks whether the receiver signing Keystore key and envelope remain intact without exposing private key material. */
    fun checkReceiverSigningKeyHealth(peer: Peer): ReceiverKeyHealth = try {
        prepareSigningCipher(peer)
        ReceiverKeyHealth.HEALTHY
    } catch (_: KeyInvalidatedException) {
        ReceiverKeyHealth.INVALIDATED
    } catch (_: KeyMissingException) {
        ReceiverKeyHealth.MISSING
    } catch (_: SigningAuthRequiredException) {
        ReceiverKeyHealth.AUTH_REQUIRED_OR_LOCKED
    }

    /** Deletes wrapped key envelopes and Keystore aliases ONLY when the user explicitly confirms full re-pair/reset. */
    fun deleteIdentityForReset(peerId: String) {
        synchronized(monitor) {
            Files.deleteIfExists(fileFor(peerId, WrappedKeyRole.SIGNING))
            Files.deleteIfExists(fileFor(peerId, WrappedKeyRole.BOX))
            KeystoreAesGcmHelper.deleteAliasQuietly(aliasFor(peerId, WrappedKeyRole.SIGNING))
            KeystoreAesGcmHelper.deleteAliasQuietly(aliasFor(peerId, WrappedKeyRole.BOX))
        }
    }

    private companion object {
        val monitor = Any()
    }
}
