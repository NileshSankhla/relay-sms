package `in`.relaysms.v2.crypto

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import relay.Peer

data class DeviceCredentialMetadata(
    val deviceId: String,
    val role: String,
    val label: String,
    val origin: String,
    val selfPeer: Peer,
    val pushTokenRegistered: Boolean,
    val lastErrorName: String
)

/**
 * Keystore-wrapped device credential storage under `noBackupFilesDir`.
 * Raw 32-byte bearer entropy is stored only in AES-256-GCM wrapped disk form and unwrapped
 * transiently per authenticated HTTP request, then immediately zeroed by the caller.
 */
class AndroidCredentialStore(
    private val context: Context,
    private val directoryName: String = "relay_cred",
    private val aliasName: String = "relaysms.v2.cred.aes"
) {
    private val dir: Path = context.noBackupFilesDir.toPath().resolve(directoryName).also {
        Files.createDirectories(it)
    }.toRealPath()
    private val credPath: Path = dir.resolve("cred.bin")
    private val lockPath: Path = dir.resolve("cred.lock")

    fun hasCredentialFile(): Boolean = Files.isRegularFile(credPath)

    fun saveInitial(
        meta: DeviceCredentialMetadata,
        rawCredential: ByteArray
    ): Pair<KeyBacking, Boolean> {
        require(rawCredential.size == 32) { "Credential must be 32 bytes" }
        require(meta.deviceId == meta.selfPeer.id && meta.role == meta.selfPeer.role) { "Peer metadata mismatch" }
        synchronized(monitor) {
            FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
                channel.lock().use {
                    check(!Files.exists(credPath)) { "Credential store already initialized" }
                    val (key, info, fallback) = KeystoreAesGcmHelper.createNewAesGcmKey(
                        context = context,
                        alias = aliasName,
                        requireReceiverSigningPolicy = false
                    )
                    try {
                        writeEnvelopeLocked(key, meta, rawCredential)
                    } catch (t: Throwable) {
                        KeystoreAesGcmHelper.deleteAliasQuietly(aliasName)
                        Files.deleteIfExists(credPath)
                        throw t
                    }
                    return info.backing to fallback
                }
            }
        }
    }

    fun loadMetadata(): DeviceCredentialMetadata = synchronized(monitor) {
        val (meta, raw) = decryptLocked()
        raw.fill(0)
        meta
    }

    /** Caller must zero the returned 32-byte array immediately after building the Authorization header. */
    fun unwrapRawCredential(): ByteArray = synchronized(monitor) {
        val (_, raw) = decryptLocked()
        raw
    }

    fun updateStatus(
        pushTokenRegistered: Boolean? = null,
        lastErrorName: String? = null
    ): DeviceCredentialMetadata = synchronized(monitor) {
        FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
            channel.lock().use {
                val (prevMeta, raw, key) = decryptWithKeyLocked()
                try {
                    val updated = prevMeta.copy(
                        pushTokenRegistered = pushTokenRegistered ?: prevMeta.pushTokenRegistered,
                        lastErrorName = lastErrorName ?: prevMeta.lastErrorName
                    )
                    writeEnvelopeLocked(key, updated, raw)
                    updated
                } finally {
                    raw.fill(0)
                }
            }
        }
    }

    private fun decryptLocked(): Pair<DeviceCredentialMetadata, ByteArray> =
        FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
            channel.lock().use {
                val (meta, raw, _) = decryptWithKeyLocked()
                meta to raw
            }
        }

    private fun decryptWithKeyLocked(): Triple<DeviceCredentialMetadata, ByteArray, SecretKey> {
        check(Files.isRegularFile(credPath)) { "Credential file missing" }
        val (key, _) = KeystoreAesGcmHelper.loadExistingAesGcmKey(aliasName)
        val wire = Files.readAllBytes(credPath)
        val plain = try {
            DataInputStream(ByteArrayInputStream(wire)).use { d ->
                check(d.readByte().toInt() == 1) { "Unsupported credential format" }
                val ivLen = d.readUnsignedByte()
                check(ivLen == 12) { "Invalid IV length" }
                val iv = ByteArray(ivLen).also { d.readFully(it) }
                val ct = ByteArray(d.available()).also { d.readFully(it) }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                cipher.updateAAD(CRED_AAD)
                cipher.doFinal(ct)
            }
        } catch (t: Throwable) {
            KeystoreAesGcmHelper.mapKeystoreThrowable(t, "decrypt credential")
        }
        return try {
            check(plain.size >= 40) { "Corrupt credential payload" }
            val expectedHash = plain.copyOfRange(0, 32)
            val actualHash = MessageDigest.getInstance("SHA-256").apply {
                update(plain, 32, plain.size - 32)
            }.digest()
            check(MessageDigest.isEqual(expectedHash, actualHash)) { "Credential checksum mismatch" }

            DataInputStream(ByteArrayInputStream(plain, 32, plain.size - 32)).use { d ->
                check(d.readByte().toInt() == 1) { "Unsupported inner credential version" }
                val deviceId = d.readUTF()
                val role = d.readUTF()
                val label = d.readUTF()
                val origin = d.readUTF()
                val signPk = d.readUTF()
                val boxPk = d.readUTF()
                val pushReg = d.readBoolean()
                val lastErr = d.readUTF()
                val credLen = d.readInt()
                check(credLen == 32) { "Invalid stored credential length" }
                val rawCred = ByteArray(32).also { d.readFully(it) }
                check(d.available() == 0) { "Trailing credential bytes" }
                val peer = Peer(deviceId, role, signPk, boxPk)
                val meta = DeviceCredentialMetadata(
                    deviceId = deviceId,
                    role = role,
                    label = label,
                    origin = origin,
                    selfPeer = peer,
                    pushTokenRegistered = pushReg,
                    lastErrorName = lastErr
                )
                Triple(meta, rawCred, key)
            }
        } finally {
            plain.fill(0)
        }
    }

    private fun writeEnvelopeLocked(key: SecretKey, meta: DeviceCredentialMetadata, rawCredential: ByteArray) {
        val body = ByteArrayOutputStream().also { out ->
            DataOutputStream(out).use { d ->
                d.writeByte(1)
                d.writeUTF(meta.deviceId)
                d.writeUTF(meta.role)
                d.writeUTF(meta.label)
                d.writeUTF(meta.origin)
                d.writeUTF(meta.selfPeer.signPk)
                d.writeUTF(meta.selfPeer.boxPk)
                d.writeBoolean(meta.pushTokenRegistered)
                d.writeUTF(meta.lastErrorName)
                d.writeInt(rawCredential.size)
                d.write(rawCredential)
            }
        }.toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(body)
        val plain = ByteArray(32 + body.size).apply {
            digest.copyInto(this, 0)
            body.copyInto(this, 32)
        }
        body.fill(0)
        val tmp = Files.createTempFile(dir, "cred-", ".tmp")
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(CRED_AAD)
            val iv = cipher.iv
            check(iv.size == 12)
            val ct = cipher.doFinal(plain)
            val wire = ByteArrayOutputStream(2 + iv.size + ct.size).also { out ->
                DataOutputStream(out).use { d ->
                    d.writeByte(1)
                    d.writeByte(iv.size)
                    d.write(iv)
                    d.write(ct)
                }
            }.toByteArray()
            Files.write(tmp, wire)
            FileChannel.open(tmp, WRITE).use { it.force(true) }
            Files.move(tmp, credPath, ATOMIC_MOVE, REPLACE_EXISTING)
            FileChannel.open(dir, READ).use { it.force(true) }
        } finally {
            plain.fill(0)
            Files.deleteIfExists(tmp)
        }
    }

    companion object {
        private val CRED_AAD = "relaysms/v2/cred\u0000".toByteArray(Charsets.US_ASCII)
        private val monitor = Any()

        fun hasCredentialFiles(context: Context, directoryName: String = "relay_cred"): Boolean {
            val p = context.noBackupFilesDir.toPath().resolve(directoryName).resolve("cred.bin")
            return Files.exists(p)
        }

        /** Deletes credential envelope and Keystore alias ONLY on explicit user-confirmed reset/re-pair. */
        fun deleteAllForReset(
            context: Context,
            directoryName: String = "relay_cred",
            aliasName: String = "relaysms.v2.cred.aes"
        ) {
            synchronized(monitor) {
                val dir = context.noBackupFilesDir.toPath().resolve(directoryName)
                Files.deleteIfExists(dir.resolve("cred.bin"))
                Files.deleteIfExists(dir.resolve("cred.lock"))
                KeystoreAesGcmHelper.deleteAliasQuietly(aliasName)
            }
        }
    }
}
