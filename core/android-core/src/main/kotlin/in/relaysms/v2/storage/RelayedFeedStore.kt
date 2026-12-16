package `in`.relaysms.v2.storage

import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.UserNotAuthenticatedException
import `in`.relaysms.v2.crypto.KeystoreAesGcmHelper
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.security.GeneralSecurityException
import java.security.ProviderException
import javax.crypto.SecretKey
import relay.KeyInvalidatedException
import relay.KeyMissingException
import relay.SigningAuthRequiredException

/**
 * Keystore AES-256-GCM encrypted persistence for [relay.RelayedFeedModel] snapshots under
 * `noBackupFilesDir/relay_feed/feed.bin`.
 *
 * Zero plaintext is ever written to disk. Missing, corrupted, or Keystore-invalidated feed files
 * fail safely to `null` (cleaning dead ciphertext) so startup never crashes or leaks plaintext.
 */
class RelayedFeedStore(
    context: Context,
    private val directoryName: String = DEFAULT_DIR_NAME,
    private val aliasName: String = DEFAULT_ALIAS_NAME
) {
    private val appContext: Context = context.applicationContext ?: context
    private val dir: Path = appContext.noBackupFilesDir.toPath().resolve(directoryName)
    private val feedPath: Path = dir.resolve(FEED_FILE_NAME)
    private val lockPath: Path = dir.resolve(LOCK_FILE_NAME)

    fun load(): String? = synchronized(monitor) {
        if (!Files.isRegularFile(feedPath)) return@synchronized null
        return@synchronized try {
            Files.createDirectories(dir)
            FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
                channel.lock().use {
                    if (!Files.isRegularFile(feedPath)) return@use null
                    try {
                        val wire = Files.readAllBytes(feedPath)
                        val (key, _) = KeystoreAesGcmHelper.loadExistingAesGcmKey(aliasName)
                        val plain = KeystoreAesGcmHelper.openChecksummedEnvelope(
                            expectedVersion = ENVELOPE_VERSION,
                            key = key,
                            aad = FEED_AAD,
                            wire = wire,
                            contextMessage = "load relayed feed"
                        )
                        try {
                            String(plain, StandardCharsets.UTF_8)
                        } finally {
                            plain.fill(0)
                        }
                    } catch (_: SigningAuthRequiredException) {
                        null
                    } catch (_: KeyInvalidatedException) {
                        runCatching { Files.deleteIfExists(feedPath) }
                        KeystoreAesGcmHelper.deleteAliasQuietly(aliasName)
                        null
                    } catch (_: KeyMissingException) {
                        runCatching { Files.deleteIfExists(feedPath) }
                        null
                    } catch (_: Exception) {
                        runCatching { Files.deleteIfExists(feedPath) }
                        null
                    }
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    fun save(snapshot: String) {
        val plain = snapshot.toByteArray(StandardCharsets.UTF_8)
        try {
            synchronized(monitor) {
                Files.createDirectories(dir)
                FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
                    channel.lock().use {
                        val wire = try {
                            val key = loadOrCreateKeyLocked()
                            KeystoreAesGcmHelper.sealChecksummedEnvelope(ENVELOPE_VERSION, key, FEED_AAD, plain)
                        } catch (t: Throwable) {
                            if (!shouldRecreateKeyOnSaveError(t)) throw t
                            KeystoreAesGcmHelper.deleteAliasQuietly(aliasName)
                            val freshKey = createFeedKeyLocked()
                            KeystoreAesGcmHelper.sealChecksummedEnvelope(ENVELOPE_VERSION, freshKey, FEED_AAD, plain)
                        }
                        writeFileAtomically(feedPath, "feed-", wire)
                    }
                }
            }
        } finally {
            plain.fill(0)
        }
    }

    fun clear() {
        synchronized(monitor) {
            if (Files.isDirectory(dir) && (Files.exists(lockPath) || Files.exists(feedPath))) {
                runCatching {
                    FileChannel.open(lockPath, CREATE, WRITE).use { channel ->
                        channel.lock().use {
                            Files.deleteIfExists(feedPath)
                        }
                    }
                }.onFailure {
                    runCatching { Files.deleteIfExists(feedPath) }
                }
            }
            KeystoreAesGcmHelper.deleteAliasQuietly(aliasName)
        }
    }

    private fun loadOrCreateKeyLocked(): SecretKey = try {
        KeystoreAesGcmHelper.loadExistingAesGcmKey(aliasName).first
    } catch (_: KeyMissingException) {
        createFeedKeyLocked()
    }

    private fun createFeedKeyLocked(): SecretKey =
        KeystoreAesGcmHelper.createNewAesGcmKey(
            context = appContext,
            alias = aliasName,
            requireReceiverSigningPolicy = false
        ).first

    private fun shouldRecreateKeyOnSaveError(t: Throwable): Boolean {
        var cur: Throwable? = t
        while (cur != null) {
            if (cur is SigningAuthRequiredException || cur is UserNotAuthenticatedException) {
                return false
            }
            if (cur is KeyInvalidatedException ||
                cur is KeyPermanentlyInvalidatedException ||
                cur is GeneralSecurityException ||
                cur is ProviderException
            ) {
                return true
            }
            cur = cur.cause
        }
        return false
    }

    companion object {
        const val DEFAULT_DIR_NAME = "relay_feed"
        const val DEFAULT_ALIAS_NAME = "relaysms.v2.feed.aes"
        private const val FEED_FILE_NAME = "feed.bin"
        private const val LOCK_FILE_NAME = "feed.lock"
        private const val ENVELOPE_VERSION: Byte = 1
        private val FEED_AAD = "relaysms/v2/feed\u0000".toByteArray(Charsets.US_ASCII)
        private val monitor = Any()

        fun hasFeedFile(context: Context, directoryName: String = DEFAULT_DIR_NAME): Boolean {
            val appContext = context.applicationContext ?: context
            return Files.exists(appContext.noBackupFilesDir.toPath().resolve(directoryName).resolve(FEED_FILE_NAME))
        }

        fun deleteAllForReset(
            context: Context,
            directoryName: String = DEFAULT_DIR_NAME,
            aliasName: String = DEFAULT_ALIAS_NAME
        ) {
            synchronized(monitor) {
                val appContext = context.applicationContext ?: context
                val dir = appContext.noBackupFilesDir.toPath().resolve(directoryName)
                Files.deleteIfExists(dir.resolve(FEED_FILE_NAME))
                Files.deleteIfExists(dir.resolve(LOCK_FILE_NAME))
                KeystoreAesGcmHelper.deleteAliasQuietly(aliasName)
            }
        }
    }
}
