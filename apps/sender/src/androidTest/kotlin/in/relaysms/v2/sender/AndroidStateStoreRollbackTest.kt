package `in`.relaysms.v2.sender

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import `in`.relaysms.v2.sender.SenderTestHarness.deleteKeystoreAliases
import `in`.relaysms.v2.storage.AndroidStateStore
import java.io.File
import java.nio.file.Files
import java.security.KeyStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import relay.KeyMissingException

@RunWith(AndroidJUnit4::class)
class AndroidStateStoreRollbackTest {
    @Test
    fun stateStorePersistsUnderNoBackupFilesDirAndRefusesRollbackOrMissingAlias() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val storeName = "rollback_test_${System.nanoTime()}"
        val noBackupRoot = ctx.noBackupFilesDir.toPath().toRealPath()

        try {
            val store = AndroidStateStore(ctx, storeName = storeName, initialize = true)
            assertTrue(store.stateDirectory.startsWith(noBackupRoot))
            assertTrue(store.hwmFilePath.startsWith(noBackupRoot))

            store.atomic { s -> s["seq/pair"] = "1" }
            val stateFile = store.stateDirectory.resolve("state.bin")
            val oldSnapshot = Files.readAllBytes(stateFile)

            store.atomic { s -> s["seq/pair"] = "2" }
            val newerSnapshot = Files.readAllBytes(stateFile)
            val newerHwm = Files.readAllBytes(store.hwmFilePath)

            // 1. Replace state.bin with earlier snapshot while HWM is newer -> refuse on startup.
            Files.write(stateFile, oldSnapshot)
            assertThrows(IllegalStateException::class.java) {
                AndroidStateStore(ctx, storeName = storeName, initialize = false)
            }

            // 2. Refuse on live store if snapshot rolls back beneath it before transaction.
            Files.write(stateFile, newerSnapshot)
            val liveStore = AndroidStateStore(ctx, storeName = storeName, initialize = false)
            Files.write(stateFile, oldSnapshot)
            assertThrows(IllegalStateException::class.java) {
                liveStore.atomic { s -> s["seq/pair"] = "3" }
            }
            assertTrue(liveStore.isFailed)

            // 3. Tampered ciphertext fails closed.
            Files.write(stateFile, newerSnapshot)
            val tampered = newerSnapshot.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
            Files.write(stateFile, tampered)
            assertThrows(IllegalStateException::class.java) {
                AndroidStateStore(ctx, storeName = storeName, initialize = false)
            }

            // 4. Deleted HWM refuses startup even with valid state.bin.
            Files.write(stateFile, newerSnapshot)
            Files.deleteIfExists(store.hwmFilePath)
            assertThrows(IllegalArgumentException::class.java) {
                AndroidStateStore(ctx, storeName = storeName, initialize = false)
            }

            // 5. Forward crash recovery heals HWM cleanly.
            Files.write(store.hwmFilePath, newerHwm)
            val recoveryStore = AndroidStateStore(ctx, storeName = storeName, initialize = false)
            recoveryStore.atomic { s -> s["seq/pair"] = "4" }
            val counter4Snapshot = Files.readAllBytes(stateFile)
            Files.write(store.hwmFilePath, newerHwm)
            Files.write(stateFile, counter4Snapshot)
            val healedStore = AndroidStateStore(ctx, storeName = storeName, initialize = false)
            assertEquals("4", healedStore.atomic { s -> s["seq/pair"] })

            // 6. Outbox rollback & tampering detected via dual HWM counters.
            healedStore.atomic { s -> s["outbox/${"20".repeat(16)}/${"aa".repeat(16)}"] = "v1" }
            val outboxFile = store.stateDirectory.resolve("outbox.bin")
            val oldOutbox = Files.readAllBytes(outboxFile)
            healedStore.atomic { s -> s["outbox/${"20".repeat(16)}/${"aa".repeat(16)}"] = "v2" }
            val newerOutbox = Files.readAllBytes(outboxFile)
            Files.write(outboxFile, oldOutbox)
            assertThrows(IllegalStateException::class.java) {
                AndroidStateStore(ctx, storeName = storeName, initialize = false)
            }
            val tamperedOutbox = newerOutbox.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 1).toByte() }
            Files.write(outboxFile, tamperedOutbox)
            assertThrows(IllegalStateException::class.java) {
                AndroidStateStore(ctx, storeName = storeName, initialize = false)
            }

            // 7. K2: Deleting state Keystore alias throws KeyMissingException and never recreates it.
            Files.write(outboxFile, newerOutbox)
            val stateAlias = "relaysms.v2.state.aes.$storeName"
            deleteKeystoreAliases(stateAlias)
            assertThrows(KeyMissingException::class.java) {
                AndroidStateStore(ctx, storeName = storeName, initialize = false)
            }
            val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            assertFalse("Missing state key alias must never be recreated on open", ks.containsAlias(stateAlias))
        } finally {
            deleteKeystoreAliases("relaysms.v2.state.aes.$storeName", "relaysms.v2.hwm.aes.$storeName")
            File(ctx.noBackupFilesDir, storeName).deleteRecursively()
            File(ctx.noBackupFilesDir, "${storeName}_hwm.bin").delete()
        }
    }
}
