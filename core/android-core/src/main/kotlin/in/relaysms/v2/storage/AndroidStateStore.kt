package `in`.relaysms.v2.storage

import android.content.Context
import `in`.relaysms.v2.crypto.KeyBacking
import `in`.relaysms.v2.crypto.KeystoreAesGcmHelper
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.GeneralSecurityException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import relay.KeyMissingException
import relay.SplitStateMap
import relay.StateStore

/**
 * Android Keystore-encrypted [StateStore] persisted under `context.noBackupFilesDir`.
 * Separates non-outbox state (`state.bin`) from large `outbox/` blobs (`outbox.bin`) under one advisory
 * lock, atomic temp+fsync+rename commits, SHA-256 + AES-GCM integrity, and dual monotonic HWM counters.
 * Unwrap/open paths never create missing Keystore aliases (K2: missing alias throws KeyMissingException).
 */
class AndroidStateStore(
    private val context: Context,
    private val storeName: String = "relay_state",
    initialize: Boolean = false
) : StateStore {
    private val noBackupRoot: Path = context.noBackupFilesDir.toPath().toRealPath()
    private val dir: Path = noBackupRoot.resolve(storeName).also { Files.createDirectories(it) }.toRealPath()
    private val statePath: Path = dir.resolve("state.bin")
    private val outboxPath: Path = dir.resolve("outbox.bin")
    private val lockPath: Path = dir.resolve("state.lock")
    private val hwmPath: Path = noBackupRoot.resolve("${storeName}_hwm.bin")

    @Volatile
    private var failed = false

    @Volatile
    private var highestStateCounter = 0L

    @Volatile
    private var highestOutboxCounter = 0L

    val isFailed: Boolean get() = failed
    val stateDirectory: Path get() = dir
    val hwmFilePath: Path get() = hwmPath

    var stateKeyBacking: KeyBacking? = null
        private set
    var stateStrongBoxFallback: Boolean = false
        private set

    init {
        synchronized(monitor) {
            guarded {
                FileChannel.open(lockPath, CREATE, WRITE).use { ch ->
                    ch.lock().use {
                        if (initialize) {
                            require(!Files.exists(statePath) && !Files.exists(outboxPath)) {
                                "State already initialized"
                            }
                            require(!Files.exists(hwmPath)) { "HWM file already exists" }
                            val stateKey = createStateKey()
                            val hwmKey = createHwmKey()
                            saveSnapshotLocked(statePath, "state-", KIND_STATE, 1L, mapOf("format" to "2"), stateKey)
                            saveSnapshotLocked(outboxPath, "outbox-", KIND_OUTBOX, 1L, emptyMap(), stateKey)
                            saveHwmLocked(1L, 1L, hwmKey)
                            highestStateCounter = 1L
                            highestOutboxCounter = 1L
                        } else {
                            require(Files.isRegularFile(statePath) && Files.isRegularFile(outboxPath)) {
                                "Missing state or outbox file"
                            }
                            require(Files.isRegularFile(hwmPath)) { "Missing HWM file" }
                            val (hwmState, hwmOutbox) = readHwmLocked()
                            val (snapState, _) = verifyStateLocked(hwmState)
                            val (snapOutbox, _) = verifyOutboxLocked(hwmOutbox)
                            if (snapState > hwmState || snapOutbox > hwmOutbox) {
                                saveHwmLocked(maxOf(snapState, hwmState), maxOf(snapOutbox, hwmOutbox))
                            }
                        }
                    }
                }
            }
        }
    }

    private fun stateAlias() = "relaysms.v2.state.aes.$storeName"
    private fun hwmAlias() = "relaysms.v2.hwm.aes.$storeName"

    private fun createStateKey(): SecretKey {
        val (key, info, fallback) = KeystoreAesGcmHelper.createNewAesGcmKey(
            context = context,
            alias = stateAlias(),
            requireReceiverSigningPolicy = false
        )
        stateKeyBacking = info.backing
        if (fallback) stateStrongBoxFallback = true
        return key
    }

    private fun loadExistingStateKey(): SecretKey {
        val (key, backing) = KeystoreAesGcmHelper.loadExistingAesGcmKey(stateAlias())
        stateKeyBacking = backing
        return key
    }

    private fun createHwmKey(): SecretKey =
        KeystoreAesGcmHelper.createNewAesGcmKey(
            context = context,
            alias = hwmAlias(),
            requireReceiverSigningPolicy = false
        ).first

    private fun loadExistingHwmKey(): SecretKey =
        KeystoreAesGcmHelper.loadExistingAesGcmKey(hwmAlias()).first

    private fun snapshotAad(kind: Byte, counter: Long): ByteArray = ByteBuffer.allocate(27).apply {
        put("relaysms/v2/state\u0000".toByteArray(Charsets.US_ASCII))
        put(kind)
        putLong(counter)
    }.array()

    private fun hwmAad(): ByteArray = "relaysms/v2/hwm\u0000".toByteArray(Charsets.US_ASCII)

    private fun encodeMap(kind: Byte, counter: Long, values: Map<String, String>): ByteArray {
        val sorted = values.toSortedMap()
        val body = ByteArrayOutputStream().also { raw ->
            DataOutputStream(raw).use { d ->
                d.writeByte(2)
                d.writeByte(kind.toInt())
                d.writeLong(counter)
                d.writeInt(sorted.size)
                for ((k, v) in sorted) {
                    val kb = k.toByteArray(Charsets.UTF_8)
                    val vb = v.toByteArray(Charsets.UTF_8)
                    d.writeInt(kb.size)
                    d.write(kb)
                    d.writeInt(vb.size)
                    d.write(vb)
                }
            }
        }.toByteArray()
        val digest = MessageDigest.getInstance("SHA-256").digest(body)
        return ByteArray(32 + body.size).apply {
            digest.copyInto(this, 0)
            body.copyInto(this, 32)
        }
    }

    private fun decodeMap(expectedKind: Byte, expectedCounter: Long, plaintext: ByteArray): MutableMap<String, String> {
        check(plaintext.size >= 46) { "Corrupt decrypted snapshot" }
        val expectedHash = plaintext.copyOfRange(0, 32)
        val actualHash = MessageDigest.getInstance("SHA-256").apply {
            update(plaintext, 32, plaintext.size - 32)
        }.digest()
        check(MessageDigest.isEqual(expectedHash, actualHash)) { "Snapshot checksum mismatch" }

        DataInputStream(ByteArrayInputStream(plaintext, 32, plaintext.size - 32)).use { d ->
            check(d.readByte().toInt() == 2) { "Unsupported state format" }
            check(d.readByte() == expectedKind) { "Unexpected snapshot kind" }
            check(d.readLong() == expectedCounter) { "Inner counter mismatch" }
            val count = d.readInt()
            check(count in 0..100_000) { "Invalid entry count" }
            val map = LinkedHashMap<String, String>(count)
            repeat(count) {
                val kLen = d.readInt()
                check(kLen in 0..4096) { "Invalid key length" }
                val kb = ByteArray(kLen).also { d.readFully(it) }
                val vLen = d.readInt()
                check(vLen in 0..1_048_576) { "Invalid value length" }
                val vb = ByteArray(vLen).also { d.readFully(it) }
                val key = String(kb, Charsets.UTF_8)
                if (expectedKind == KIND_OUTBOX) {
                    check(key.startsWith("outbox/")) { "Unexpected non-outbox key in outbox file" }
                } else {
                    check(!key.startsWith("outbox/")) { "Unexpected outbox key in state file" }
                }
                map[key] = String(vb, Charsets.UTF_8)
            }
            check(d.available() == 0) { "Trailing bytes in snapshot" }
            if (expectedKind == KIND_STATE) {
                check(map["format"] == "2") { "Missing format=2 marker" }
            }
            return map
        }
    }

    private fun saveSnapshotLocked(
        target: Path,
        tmpPrefix: String,
        kind: Byte,
        counter: Long,
        values: Map<String, String>,
        key: SecretKey = loadExistingStateKey()
    ) {
        val plaintext = encodeMap(kind, counter, values)
        val tmp = Files.createTempFile(dir, tmpPrefix, ".tmp")
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(snapshotAad(kind, counter))
            val iv = cipher.iv
            check(iv.size == 12)
            val ct = cipher.doFinal(plaintext)
            val wire = ByteArrayOutputStream(15 + ct.size).also { out ->
                DataOutputStream(out).use { d ->
                    d.writeByte(2)
                    d.writeByte(kind.toInt())
                    d.writeLong(counter)
                    d.writeByte(iv.size)
                    d.write(iv)
                    d.write(ct)
                }
            }.toByteArray()
            Files.write(tmp, wire)
            FileChannel.open(tmp, WRITE).use { it.force(true) }
            Files.move(tmp, target, ATOMIC_MOVE, REPLACE_EXISTING)
            FileChannel.open(dir, READ).use { it.force(true) }
        } finally {
            plaintext.fill(0)
            Files.deleteIfExists(tmp)
        }
    }

    private fun saveHwmLocked(
        stateCounter: Long,
        outboxCounter: Long,
        key: SecretKey = loadExistingHwmKey()
    ) {
        val plain = ByteBuffer.allocate(16).putLong(stateCounter).putLong(outboxCounter).array()
        val tmp = Files.createTempFile(noBackupRoot, "${storeName}_hwm-", ".tmp")
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(hwmAad())
            val iv = cipher.iv
            check(iv.size == 12)
            val ct = cipher.doFinal(plain)
            val wire = ByteArrayOutputStream(2 + iv.size + ct.size).also { out ->
                DataOutputStream(out).use { d ->
                    d.writeByte(2)
                    d.writeByte(iv.size)
                    d.write(iv)
                    d.write(ct)
                }
            }.toByteArray()
            Files.write(tmp, wire)
            FileChannel.open(tmp, WRITE).use { it.force(true) }
            Files.move(tmp, hwmPath, ATOMIC_MOVE, REPLACE_EXISTING)
            FileChannel.open(noBackupRoot, READ).use { it.force(true) }
        } finally {
            plain.fill(0)
            Files.deleteIfExists(tmp)
        }
    }

    private fun readHwmLocked(): Pair<Long, Long> {
        check(Files.isRegularFile(hwmPath)) { "State HWM missing" }
        val raw = Files.readAllBytes(hwmPath)
        DataInputStream(ByteArrayInputStream(raw)).use { d ->
            check(d.readByte().toInt() == 2)
            val ivLen = d.readUnsignedByte()
            check(ivLen == 12)
            val iv = ByteArray(ivLen).also { d.readFully(it) }
            val ct = ByteArray(d.available()).also { d.readFully(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, loadExistingHwmKey(), GCMParameterSpec(128, iv))
            cipher.updateAAD(hwmAad())
            val plain = cipher.doFinal(ct)
            check(plain.size == 16)
            val buf = ByteBuffer.wrap(plain)
            val s = buf.long.also { check(it >= 1L) }
            val o = buf.long.also { check(it >= 1L) }
            return s to o
        }
    }

    private fun readSnapshotLocked(target: Path, expectedKind: Byte): Pair<Long, MutableMap<String, String>> {
        check(Files.isRegularFile(target)) { "Snapshot file missing: ${target.fileName}" }
        val raw = Files.readAllBytes(target)
        DataInputStream(ByteArrayInputStream(raw)).use { d ->
            check(d.readByte().toInt() == 2) { "Unsupported snapshot version" }
            check(d.readByte() == expectedKind) { "Snapshot kind mismatch" }
            val headerCounter = d.readLong()
            check(headerCounter >= 1L)
            val ivLen = d.readUnsignedByte()
            check(ivLen == 12)
            val iv = ByteArray(ivLen).also { d.readFully(it) }
            val ct = ByteArray(d.available()).also { d.readFully(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, loadExistingStateKey(), GCMParameterSpec(128, iv))
            cipher.updateAAD(snapshotAad(expectedKind, headerCounter))
            val plain = cipher.doFinal(ct)
            return try {
                headerCounter to decodeMap(expectedKind, headerCounter, plain)
            } finally {
                plain.fill(0)
            }
        }
    }

    private fun verifyStateLocked(hwmState: Long): Pair<Long, MutableMap<String, String>> {
        val (snapCounter, map) = readSnapshotLocked(statePath, KIND_STATE)
        check(snapCounter >= highestStateCounter) {
            "In-memory state rollback detected: $snapCounter < $highestStateCounter"
        }
        check(snapCounter >= hwmState) {
            "Disk state rollback detected: $snapCounter < hwm $hwmState"
        }
        highestStateCounter = snapCounter
        return snapCounter to map
    }

    private fun verifyOutboxLocked(hwmOutbox: Long): Pair<Long, MutableMap<String, String>> {
        val (snapCounter, map) = readSnapshotLocked(outboxPath, KIND_OUTBOX)
        check(snapCounter >= highestOutboxCounter) {
            "In-memory outbox rollback detected: $snapCounter < $highestOutboxCounter"
        }
        check(snapCounter >= hwmOutbox) {
            "Disk outbox rollback detected: $snapCounter < hwm $hwmOutbox"
        }
        highestOutboxCounter = snapCounter
        return snapCounter to map
    }

    private inline fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: KeyMissingException) {
        failed = true
        throw e
    } catch (e: IOException) {
        failed = true
        throw e
    } catch (e: GeneralSecurityException) {
        failed = true
        throw IllegalStateException("Keystore or GCM failure", e)
    } catch (e: IllegalStateException) {
        failed = true
        throw e
    }

    override fun <T> atomic(operation: (MutableMap<String, String>) -> T): T = synchronized(monitor) {
        check(!failed) { "State store entered fail-closed state" }
        guarded {
            FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
                channel.lock().use {
                    val (hwmState, hwmOutbox) = readHwmLocked()
                    val (snapState, corePrev) = verifyStateLocked(hwmState)
                    val coreNext = HashMap(corePrev)
                    var snapOutbox = maxOf(hwmOutbox, highestOutboxCounter)
                    val view = SplitStateMap(coreNext) {
                        val (loadedCounter, outboxMap) = verifyOutboxLocked(hwmOutbox)
                        snapOutbox = loadedCounter
                        outboxMap
                    }
                    val result = operation(view)
                    val coreChanged = corePrev != coreNext
                    val outboxChanged = view.isOutboxLoaded && view.outboxInitialSnapshot != view.outboxCurrent
                    val nextStateCounter = if (coreChanged) snapState + 1L else maxOf(snapState, hwmState)
                    val nextOutboxCounter = if (outboxChanged) snapOutbox + 1L else maxOf(snapOutbox, hwmOutbox)
                    if (outboxChanged) {
                        saveSnapshotLocked(outboxPath, "outbox-", KIND_OUTBOX, nextOutboxCounter, view.outboxCurrent!!)
                    }
                    if (coreChanged) {
                        saveSnapshotLocked(statePath, "state-", KIND_STATE, nextStateCounter, coreNext)
                    }
                    if (coreChanged || outboxChanged || nextStateCounter > hwmState || nextOutboxCounter > hwmOutbox) {
                        saveHwmLocked(nextStateCounter, nextOutboxCounter)
                    }
                    highestStateCounter = nextStateCounter
                    highestOutboxCounter = nextOutboxCounter
                    result
                }
            }
        }
    }

    companion object {
        private const val KIND_STATE: Byte = 1
        private const val KIND_OUTBOX: Byte = 2
        private val monitor = Any()

        /** Returns true if any snapshot or HWM artifact exists on disk (used to distinguish fresh install from deleted/corrupted state). */
        fun hasAnyStateFiles(context: Context, storeName: String = "relay_state"): Boolean {
            val noBackup = context.noBackupFilesDir.toPath()
            val dir = noBackup.resolve(storeName)
            val hwm = noBackup.resolve("${storeName}_hwm.bin")
            return Files.exists(dir.resolve("state.bin")) ||
                Files.exists(dir.resolve("outbox.bin")) ||
                Files.exists(hwm)
        }

        /** Destroys state, outbox, HWM, and Keystore AES keys ONLY on explicit user-confirmed reset/re-pair. */
        fun deleteAllForReset(context: Context, storeName: String = "relay_state") {
            synchronized(monitor) {
                val noBackup = context.noBackupFilesDir.toPath()
                val dir = noBackup.resolve(storeName)
                Files.deleteIfExists(dir.resolve("state.bin"))
                Files.deleteIfExists(dir.resolve("outbox.bin"))
                Files.deleteIfExists(dir.resolve("state.lock"))
                Files.deleteIfExists(noBackup.resolve("${storeName}_hwm.bin"))
                KeystoreAesGcmHelper.deleteAliasQuietly("relaysms.v2.state.aes.$storeName")
                KeystoreAesGcmHelper.deleteAliasQuietly("relaysms.v2.hwm.aes.$storeName")
            }
        }
    }
}
