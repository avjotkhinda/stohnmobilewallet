package org.stohncoin.wallet.core

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.stohncoin.wallet.runtime.RuntimeBackend

class NodeStorageTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun file(relative: String, bytes: Int): File {
        val target = File(temp.root, relative)
        target.parentFile?.mkdirs()
        target.writeBytes(ByteArray(bytes))
        return target
    }

    @Test
    fun `a missing data directory measures as empty`() {
        val usage = NodeStorage.measure(File(temp.root, "absent"))

        assertEquals(0L, usage.bytes)
        assertEquals(0, usage.files)
    }

    @Test
    fun `measure sums every file below the data directory`() {
        file("stohn.conf", 40)
        file("blocks/blk00000.dat", 1000)
        file("blocks/index/000001.ldb", 200)
        file("wallets/stohn-wallet/wallet.dat", 300)

        val usage = NodeStorage.measure(temp.root)

        assertEquals(1540L, usage.bytes)
        assertEquals(4, usage.files)
    }

    @Test
    fun `sizes are human readable in binary units`() {
        assertEquals("0 B", NodeStorage.format(0))
        assertEquals("1023 B", NodeStorage.format(1023))
        assertEquals("1.0 KiB", NodeStorage.format(1024))
        assertEquals("1.5 KiB", NodeStorage.format(1536))
        assertEquals("2.0 MiB", NodeStorage.format(2L * 1024 * 1024))
        assertEquals("5.4 GiB", NodeStorage.format(5500L * 1024 * 1024))
    }

    @Test
    fun `resetting the chain keeps the wallet and the config`() {
        val wallet = file("wallets/stohn-wallet/wallet.dat", 512)
        val conf = file("stohn.conf", 64)
        val cookie = file(".cookie", 32)
        file("blocks/blk00000.dat", 4096)
        file("blocks/index/000001.ldb", 1024)
        file("chainstate/000002.ldb", 2048)
        file("indexes/txindex/000003.ldb", 256)

        val freed = NodeStorage.resetChainData(temp.root, RuntimeBackend.Network.MAINNET)

        assertEquals(7424L, freed.bytes)
        assertEquals(4, freed.files)
        assertTrue(wallet.isFile)
        assertTrue(conf.isFile)
        assertTrue(cookie.isFile)
        assertFalse(File(temp.root, "blocks").exists())
        assertFalse(File(temp.root, "chainstate").exists())
        assertFalse(File(temp.root, "indexes").exists())
    }

    @Test
    fun `a second reset on a clean data directory frees nothing`() {
        file("wallets/stohn-wallet/wallet.dat", 512)

        val freed = NodeStorage.resetChainData(temp.root, RuntimeBackend.Network.MAINNET)

        assertEquals(0L, freed.bytes)
        assertEquals(0, freed.files)
        assertTrue(File(temp.root, "wallets/stohn-wallet/wallet.dat").isFile)
    }

    @Test
    fun `resetting a data directory that does not exist is refused`() {
        val missing = File(temp.root, "absent")

        val failure = runCatching {
            NodeStorage.resetChainData(missing, RuntimeBackend.Network.MAINNET)
        }.exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun `resetting the chain leaves no staged copies behind`() {
        file("blocks/blk00000.dat", 4096)
        file("chainstate/000002.ldb", 2048)

        NodeStorage.resetChainData(temp.root, RuntimeBackend.Network.MAINNET)

        val leftovers = temp.root.listFiles().orEmpty().filter { it.name.contains(".reset-") }
        assertTrue("a completed reset must remove its staged copies", leftovers.isEmpty())
    }

    @Test
    fun `a crash leftover from a reset is cleaned without touching the wallet`() {
        val wallet = file("wallets/stohn-wallet/wallet.dat", 512)
        val conf = file("stohn.conf", 64)
        val leftover = file("blocks.reset-123/blk00000.dat", 4096)
        val chainstateLeftover = file("chainstate.reset-123/000002.ldb", 2048)

        NodeStorage.cleanupStagedDeletes(temp.root, RuntimeBackend.Network.MAINNET)

        assertFalse(leftover.exists())
        assertFalse(chainstateLeftover.exists())
        assertTrue("the wallet must never be removed by chain cleanup", wallet.isFile)
        assertTrue("the config must never be removed by chain cleanup", conf.isFile)
    }

    @Test
    fun `startup cleanup finishes a reset that crashed between folder renames`() {
        val wallet = file("wallets/stohn-wallet/wallet.dat", 512)
        val conf = file("stohn.conf", 64)
        val cookie = file(".cookie", 32)
        val stagedBlocks = file("blocks.reset-123/blk00000.dat", 4096)
        val chainstate = file("chainstate/000002.ldb", 2048)
        val indexes = file("indexes/txindex/000003.ldb", 256)

        NodeStorage.cleanupStagedDeletes(temp.root, RuntimeBackend.Network.MAINNET)

        assertFalse("the staged copy must be removed", stagedBlocks.exists())
        assertFalse("a chain folder not yet renamed must also be removed", chainstate.exists())
        assertFalse("every chain folder must be removed to finish the reset", indexes.exists())
        assertFalse(File(temp.root, "blocks.reset-123").exists())
        assertTrue("the wallet must never be removed by chain cleanup", wallet.isFile)
        assertTrue("the config must never be removed by chain cleanup", conf.isFile)
        assertTrue("the RPC cookie must never be removed by chain cleanup", cookie.isFile)
    }

    @Test
    fun `resetting testnet clears only the testnet chain`() {
        val mainnetBlock = file("blocks/blk00000.dat", 111)
        val wallet = file("wallets/stohn-wallet/wallet.dat", 512)
        file("testnet3/blocks/blk00000.dat", 1000)
        file("testnet3/chainstate/000002.ldb", 200)
        file("testnet3/indexes/txindex/000003.ldb", 50)

        val freed = NodeStorage.resetChainData(temp.root, RuntimeBackend.Network.TESTNET)

        assertEquals(1250L, freed.bytes)
        assertEquals(3, freed.files)
        assertFalse(File(temp.root, "testnet3/blocks").exists())
        assertFalse(File(temp.root, "testnet3/chainstate").exists())
        assertFalse(File(temp.root, "testnet3/indexes").exists())
        assertTrue("mainnet chain must not be deleted on testnet", mainnetBlock.isFile)
        assertTrue("the wallet must not be deleted on testnet", wallet.isFile)
    }

    @Test
    fun `resetting mainnet keeps the testnet chain`() {
        val mainnetBlock = file("blocks/blk00000.dat", 1000)
        val testnetBlock = file("testnet3/blocks/blk00000.dat", 2000)
        val testnetState = file("testnet3/chainstate/000002.ldb", 300)

        val freed = NodeStorage.resetChainData(temp.root, RuntimeBackend.Network.MAINNET)

        assertEquals(1000L, freed.bytes)
        assertEquals(1, freed.files)
        assertFalse(mainnetBlock.exists())
        assertTrue("testnet chain must not be deleted on mainnet", testnetBlock.isFile)
        assertTrue("testnet chainstate must not be deleted on mainnet", testnetState.isFile)
    }

    @Test
    fun `startup cleanup for testnet leaves the mainnet chain alone`() {
        val mainnetStaged = file("blocks.reset-123/blk00000.dat", 4096)
        val mainnetChain = file("chainstate/000002.ldb", 2048)
        val testnetStaged = file("testnet3/blocks.reset-123/blk00000.dat", 1024)
        val testnetChain = file("testnet3/chainstate/000002.ldb", 512)

        NodeStorage.cleanupStagedDeletes(temp.root, RuntimeBackend.Network.TESTNET)

        assertFalse("testnet staged copy must be removed", testnetStaged.exists())
        assertFalse("testnet chain folder must be removed", testnetChain.exists())
        assertTrue("mainnet staged copy must stay on testnet", mainnetStaged.isFile)
        assertTrue("mainnet chain must stay on testnet", mainnetChain.isFile)
    }
}
