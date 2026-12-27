package org.stohncoin.wallet.wallet

import com.sun.management.ThreadMXBean
import java.io.File
import java.lang.management.ManagementFactory
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.stohncoin.wallet.runtime.RuntimeBackend

/**
 * Measures the v3 backup path under a constrained heap. The Gradle task
 * `:app:backupHeapFootprintTest` runs this class in a JVM with `-Xmx128m`; the ordinary unit-test
 * tasks exclude it because they do not have that heap limit.
 *
 * The test drives the real export, verification and restore paths with only the Core wallet tool
 * faked. It records the peak heap used and elapsed time for each phase, so a change that keeps an
 * extra copy of the 64 MiB scrypt array or of a chunk is visible instead of appearing only as an
 * out-of-memory failure on a phone.
 */
class BackupHeapFootprintTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val password = "correct horse battery staple"

    private data class Phase(
        val name: String,
        val elapsedMs: Long,
        val peakBytes: Long,
        val peakDeltaBytes: Long,
        val allocatedDeltaBytes: Long?
    )

    private fun threadAllocatedBytes(): Long? {
        val bean = ManagementFactory.getThreadMXBean() as? ThreadMXBean ?: return null
        if (!bean.isThreadAllocatedMemorySupported) return null
        if (!bean.isThreadAllocatedMemoryEnabled) bean.isThreadAllocatedMemoryEnabled = true
        return bean.totalThreadAllocatedBytes
    }

    private class FakeRuntime(private val root: File) : RuntimeBackend {
        override val dataDir: File = root
        override val rpcPort: Int = 0

        override fun corePath(file: File): String = file.absolutePath
        override suspend fun start() = Unit
        override suspend fun stop() = Unit

        override fun createWalletToolWorkspace(prefix: String): File =
            File(root, "tool-$prefix-${System.nanoTime()}").apply {
                check(mkdirs()) { "Unable to create wallet-tool workspace" }
            }

        override fun runWalletTool(
            workspace: File,
            walletName: String,
            command: String,
            dumpFile: File?,
            walletFormat: String?,
            network: RuntimeBackend.Network?
        ): RuntimeBackend.ToolResult = when (command) {
            "info" -> RuntimeBackend.ToolResult(0, "Format: sqlite, encrypted with mkey", "")
            "dump" -> {
                dumpFile?.writeText("encrypted key records")
                RuntimeBackend.ToolResult(0, "", "")
            }
            "createfromdump" -> {
                File(workspace, walletName).writeText("migrated wallet")
                RuntimeBackend.ToolResult(0, "", "")
            }
            else -> RuntimeBackend.ToolResult(1, "", "unexpected command: $command")
        }
    }

    // The baseline must contain only live data. One System.gc() is only a hint and can leave
    // collectable objects behind; if the phase then frees them while the 64 MiB array is live, the
    // measured growth drops below the array size and the lower-bound check fails at random.
    @Suppress("ExplicitGarbageCollectionCall")
    private fun collectedBaseline(runtime: Runtime): Long {
        var previous = runtime.totalMemory() - runtime.freeMemory()
        var stableReadings = 0
        repeat(MAX_GC_ROUNDS) {
            System.gc()
            System.runFinalization()
            val used = runtime.totalMemory() - runtime.freeMemory()
            stableReadings = if (previous - used <= STABLE_GC_BYTES) stableReadings + 1 else 0
            previous = used
            if (stableReadings >= 2) return used
        }
        return previous
    }

    // A collected baseline is the point of this measurement: without it, garbage from the previous
    // phase counts toward this phase's peak.
    private fun measure(name: String, action: () -> Unit): Phase {
        val runtime = Runtime.getRuntime()
        // Collect until the used heap stops falling so the baseline has no reclaimable garbage.
        val baselineBytes = collectedBaseline(runtime)
        val peak = AtomicLong(baselineBytes)
        val running = AtomicBoolean(true)
        val sampler = thread(name = "heap-sampler-$name", isDaemon = true) {
            while (running.get()) {
                val used = runtime.totalMemory() - runtime.freeMemory()
                peak.accumulateAndGet(used) { current, next -> maxOf(current, next) }
                try {
                    Thread.sleep(1)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        val allocatedBefore = threadAllocatedBytes()
        val start = System.nanoTime()
        try {
            action()
        } finally {
            running.set(false)
            sampler.interrupt()
            sampler.join(1_000)
        }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        val allocatedAfter = threadAllocatedBytes()
        val allocatedDeltaBytes = if (allocatedBefore != null && allocatedAfter != null) {
            allocatedAfter - allocatedBefore
        } else {
            null
        }
        val peakBytes = peak.get()
        val peakDeltaBytes = peakBytes - baselineBytes
        println(
            "BACKUP_HEAP phase=$name elapsed_ms=$elapsedMs baseline_bytes=$baselineBytes " +
                "peak_bytes=$peakBytes peak_delta_bytes=$peakDeltaBytes " +
                "allocated_delta_bytes=$allocatedDeltaBytes " +
                "peak_mib=${peakBytes / (1024 * 1024)} peak_delta_mib=${peakDeltaBytes / (1024 * 1024)}"
        )
        return Phase(name, elapsedMs, peakBytes, peakDeltaBytes, allocatedDeltaBytes)
    }

    private fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }

    @Test
    fun `v3 export verification and restore fit in a 128 MiB heap`() {
        val maxHeapBytes = Runtime.getRuntime().maxMemory()
        assertTrue(
            "Run this test through :app:backupHeapFootprintTest; the heap limit was " +
                "${maxHeapBytes / (1024 * 1024)} MiB, not at most 128 MiB",
            maxHeapBytes <= 128L * 1024 * 1024
        )

        val root = temporaryFolder.root
        val cache = temporaryFolder.newFolder("cache")
        val files = temporaryFolder.newFolder("files")
        val runtimeRoot = temporaryFolder.newFolder("runtime")
        val verifyWorkspace = temporaryFolder.newFolder("verify")
        val snapshot = File(root, "wallet.dat").apply {
            val bytes = ByteArray(2_100_003)
            Random(42).nextBytes(bytes)
            writeBytes(bytes)
        }
        val backup = File(root, "wallet.stohnbackup")
        val restored = File(root, "restored-wallet.dat")
        val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val manager = WalletBackupManager(
            cache,
            files,
            FakeRuntime(runtimeRoot),
            addressBookDir = { walletName -> AddressBook.scopedDir(files, "MAINNET", walletName) },
            addressBookKey = { key }
        )
        val export = measure("export") {
            manager.packageMigrationSnapshot(
                snapshot,
                backup,
                password.toCharArray(),
                "stohn-wallet",
                123_456L
            )
            assertEquals("a fresh export must be v3", 3, BackupCrypto.containerVersion(backup))
            assertTrue("export left plaintext staging behind", cache.listFiles().isNullOrEmpty())
        }

        val verify = measure("verify") {
            val report = runBlocking {
                BackupVerifier.verify(backup, password.toCharArray(), verifyWorkspace)
            }
            assertEquals(snapshot.length(), report.walletBytes)
            assertEquals(sha256(snapshot), report.walletSha256)
            assertEquals("stohn-wallet", report.walletName)
            assertEquals(123_456L, report.creationHeight)
            assertTrue("verification left plaintext behind", verifyWorkspace.listFiles().isNullOrEmpty())
        }

        val restore = measure("restore") {
            val result = runBlocking {
                manager.restoreCoreBackup(backup, password.toCharArray(), restored)
            }
            assertTrue("the restored wallet must exist", restored.isFile)
            assertEquals("stohn-wallet", result.manifest.walletName)
            assertTrue("a backup without labels must report labels as restored", result.labelsRestored)
            assertTrue("restore left plaintext staging behind", cache.listFiles().isNullOrEmpty())
        }

        // Each phase derives the v3 key, so it must allocate the 64 MiB ROMix array. Allocation
        // counters only grow, so they prove the array was allocated even if the collector frees it
        // before a heap sample sees it. The sampled peak checks the 128 MiB heap bound; under
        // -Xmx128m a second copy of the array would fail with OutOfMemoryError as well.
        val arrayBytes = 64L * 1024 * 1024
        for (phase in listOf(export, verify, restore)) {
            val allocated = phase.allocatedDeltaBytes
            if (allocated != null) {
                assertTrue(
                    "${phase.name} allocated ${allocated / (1024 * 1024)} MiB, less than the 64 MiB scrypt array",
                    allocated >= arrayBytes
                )
            } else {
                // Fallback on a JVM without allocation counters: the peak alone must reach the array.
                assertTrue(
                    "${phase.name} peak ${phase.peakBytes / (1024 * 1024)} MiB did not reach the scrypt array",
                    phase.peakBytes >= arrayBytes
                )
            }
            assertTrue(
                "${phase.name} peak exceeded the 128 MiB heap",
                phase.peakBytes <= maxHeapBytes
            )
        }
        println("BACKUP_HEAP max_heap_bytes=$maxHeapBytes max_heap_mib=${maxHeapBytes / (1024 * 1024)}")
    }

    private companion object {
        const val STABLE_GC_BYTES = 256L * 1024
        const val MAX_GC_ROUNDS = 8
    }
}
