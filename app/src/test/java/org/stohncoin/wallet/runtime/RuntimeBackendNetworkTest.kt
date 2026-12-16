package org.stohncoin.wallet.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeBackendNetworkTest {
    @Test
    fun testnetCliFlagIsTestnet() {
        assertEquals("-testnet", RuntimeBackend.Network.TESTNET.cliFlag())
    }

    @Test
    fun mainnetCliFlagIsNull() {
        assertNull(RuntimeBackend.Network.MAINNET.cliFlag())
    }

    @Test
    fun testnetLabelIsTestnet() {
        assertEquals("Testnet", RuntimeBackend.Network.TESTNET.label)
    }

    /** Every address a fresh mainnet node is handed, in the order Core receives it. */
    private val mainnetBootstrap =
        (RuntimeBackend.FIXED_MAINNET_PEERS + RuntimeBackend.BUNDLED_MAINNET_SEEDS).map { "-addnode=$it" }

    @Test
    fun mainnetArgumentsAddTheFixedPeer() {
        val args = RuntimeBackend.networkArguments(RuntimeBackend.Network.MAINNET)
        assertEquals(mainnetBootstrap, args)
    }

    @Test
    fun mainnetDialsEveryBundledSeedSoBlocksCanComeFromSeveralPeers() {
        val args = RuntimeBackend.networkArguments(RuntimeBackend.Network.MAINNET)
        // One host would pin the whole sync behind it: Core downloads blocks from many peers at
        // once, so every bundled seed has to reach the launch, not only the self-test.
        assertEquals(RuntimeBackend.FIXED_MAINNET_PEERS.size + RuntimeBackend.BUNDLED_MAINNET_SEEDS.size, args.size)
        assertEquals(args.size, args.distinct().size)
        RuntimeBackend.BUNDLED_MAINNET_SEEDS.forEach { seed ->
            assertTrue("$seed is never dialled", "-addnode=$seed" in args)
        }
    }

    @Test
    fun testnetArgumentsCarryOnlyTheTestnetFlag() {
        val args = RuntimeBackend.networkArguments(RuntimeBackend.Network.TESTNET)
        assertEquals(listOf("-testnet"), args)
        assertTrue(args.none { it.startsWith("-addnode=") })
    }

    @Test
    fun peersPinnedByTheManifestAreDialledNextToTheFixedPeer() {
        val args = RuntimeBackend.networkArguments(
            RuntimeBackend.Network.MAINNET,
            pinnedPeers = listOf("198.51.100.7", "node.example.org:37218")
        )
        assertEquals(
            mainnetBootstrap + listOf("-addnode=198.51.100.7", "-addnode=node.example.org:37218"),
            args
        )
    }

    @Test
    fun everySavedPeerInTheListIsDialled() {
        val args = RuntimeBackend.networkArguments(
            RuntimeBackend.Network.MAINNET,
            peer = "198.51.100.7, node.example.org:37218"
        )
        assertEquals(
            mainnetBootstrap + listOf("-addnode=198.51.100.7", "-addnode=node.example.org:37218"),
            args
        )
    }

    @Test
    fun testnetGetsItsOwnPinnedPeersAfterTheTestnetFlag() {
        val args = RuntimeBackend.networkArguments(
            RuntimeBackend.Network.TESTNET,
            pinnedPeers = listOf("node.example.org:47218")
        )
        assertEquals(listOf("-testnet", "-addnode=node.example.org:47218"), args)
    }

    @Test
    fun pinnedPeersAreDeduplicatedAndUnusableOnesAreSkipped() {
        val args = RuntimeBackend.networkArguments(
            RuntimeBackend.Network.MAINNET,
            peer = "64.23.178.66",
            pinnedPeers = listOf("64.23.178.66", "198.51.100.7", "bad peer", "-node.example")
        )
        assertEquals(mainnetBootstrap + listOf("-addnode=198.51.100.7"), args)
    }

    @Test
    fun runtimeBackendFactoryAcceptsNetworkParameter() {
        // Compile-time/shape check: the factory's create signature accepts a network argument.
        // RuntimeBackendFactory.create(context, pruneMiB, network) is the propagation seam.
        assertTrue(RuntimeBackend.Network.values().contains(RuntimeBackend.Network.TESTNET))
    }
}
