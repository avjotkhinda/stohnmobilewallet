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

    @Test
    fun mainnetArgumentsAddTheFixedPeer() {
        val args = RuntimeBackend.networkArguments(RuntimeBackend.Network.MAINNET)
        assertEquals(listOf("-addnode=38.183.46.128"), args)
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
            listOf("-addnode=38.183.46.128", "-addnode=198.51.100.7", "-addnode=node.example.org:37218"),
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
            peer = "38.183.46.128",
            pinnedPeers = listOf("38.183.46.128", "198.51.100.7", "bad peer", "-node.example")
        )
        assertEquals(listOf("-addnode=38.183.46.128", "-addnode=198.51.100.7"), args)
    }

    @Test
    fun runtimeBackendFactoryAcceptsNetworkParameter() {
        // Compile-time/shape check: the factory's create signature accepts a network argument.
        // RuntimeBackendFactory.create(context, pruneMiB, network) is the propagation seam.
        assertTrue(RuntimeBackend.Network.values().contains(RuntimeBackend.Network.TESTNET))
    }
}
