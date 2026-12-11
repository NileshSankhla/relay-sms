package `in`.relaysms.v2.sender

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import `in`.relaysms.v2.sender.SenderTestHarness.deleteKeystoreAliases
import `in`.relaysms.v2.storage.AndroidStateStore
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import relay.FileState
import relay.StateStore

@RunWith(AndroidJUnit4::class)
class F4LatencyBenchmarkTest {
    private fun benchmarkStore(name: String, store: StateStore) {
        val largeHex = "02" + "ab".repeat(8473)
        store.atomic { s ->
            val recvId = "20".repeat(16)
            for (i in 0 until 50) {
                val msgId = i.toString().padStart(32, '0')
                s["outbox/$recvId/$msgId"] = "1000:2000:626f6f74:${"30".repeat(16)}:0:0:$largeHex"
            }
        }

        val latenciesMs = LongArray(20)
        for (iter in latenciesMs.indices) {
            val t0 = System.nanoTime()
            store.atomic { s ->
                s["seen/${iter.toString().padStart(32, 'a')}"] = (5_000_000L + iter).toString()
            }
            latenciesMs[iter] = (System.nanoTime() - t0) / 1_000_000L
        }
        val sorted = latenciesMs.sorted()
        val mean = latenciesMs.average()
        val max = sorted.last()
        val p95 = sorted[(sorted.size * 0.95).toInt().coerceAtMost(sorted.lastIndex)]
        android.util.Log.i("RelayF4Bench", "$name 50x17KB-outbox write latency ms: mean=${"%.2f".format(mean)} p95=$p95 max=$max samples=${latenciesMs.joinToString(",")}")
        assertTrue("$name completed 20 writes", latenciesMs.size == 20)
    }

    @Test
    fun measureFullOutboxWriteLatencyOnDevice() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(ctx.noBackupFilesDir, "f4_bench_${System.nanoTime()}")
        try {
            val fsDir = File(root, "filestate").apply { mkdirs() }.toPath()
            benchmarkStore("FileState", FileState(fsDir, initialize = true))

            val storeName = "f4_android_${System.nanoTime()}"
            try {
                benchmarkStore("AndroidStateStore", AndroidStateStore(ctx, storeName = storeName, initialize = true))
            } finally {
                deleteKeystoreAliases("relaysms.v2.state.aes.$storeName", "relaysms.v2.hwm.aes.$storeName")
                File(ctx.noBackupFilesDir, storeName).deleteRecursively()
                File(ctx.noBackupFilesDir, "${storeName}_hwm.bin").delete()
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
