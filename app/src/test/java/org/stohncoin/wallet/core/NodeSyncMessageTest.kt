package org.stohncoin.wallet.core

import org.junit.Assert.assertEquals
import org.junit.Test
import org.stohncoin.wallet.runtime.RuntimeBackend

/**
 * What Node Status says while the chain is not moving.
 *
 * The node can be perfectly healthy and still download nothing, because it has no peer to download
 * from. That state used to read as "Synchronizing Stohn blockchain…", which promised progress the
 * node had no way to make; these are the sentences that replaced it.
 */
class NodeSyncMessageTest {
    private fun info(blocks: Long = 0, headers: Long = 0, peers: Int = 0, ibd: Boolean = true) =
        RuntimeBackend.NodeInfo(blocks = blocks, headers = headers, peers = peers, ibd = ibd)

    @Test
    fun aFreshNodeWithNoPeerSaysItCannotDownloadRatherThanSynchronizing() {
        assertEquals(
            "No peers yet — the node cannot download the chain until one connects.",
            NodeController.syncMessage(info(), ready = false)
        )
    }

    @Test
    fun aNodeWithStoredBlocksButNoPeerSaysWhatItIsWaitingFor() {
        assertEquals(
            "No peers — waiting for one to connect; 12 of 40 blocks are stored.",
            NodeController.syncMessage(info(blocks = 12, headers = 40), ready = false)
        )
    }

    @Test
    fun aNodeThatHasAPeerStillReportsSynchronizing() {
        assertEquals(
            "Synchronizing Stohn blockchain…",
            NodeController.syncMessage(info(blocks = 12, headers = 40, peers = 2), ready = false)
        )
    }

    @Test
    fun aSynchronizedNodeSaysSoEvenWhenNoPeerIsLeft() {
        assertEquals(
            "Stohn Core is synchronized",
            NodeController.syncMessage(info(blocks = 40, headers = 40, peers = 0, ibd = false), ready = true)
        )
    }
}
