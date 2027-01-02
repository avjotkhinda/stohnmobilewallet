@file:Suppress("DEPRECATION") // no v2 createComposeRule available in this Compose version
package org.stohncoin.wallet.ui

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.core.NodeController
import org.stohncoin.wallet.wallet.BackupReminder

/**
 * The wallet home is the first place a 0-peer node is seen, so the ignored custom peer is named on
 * its Node Status card - but only while Core is running. A stopped node is skipping nothing, so the
 * record left by the last run must not read as a verdict about a node that is down. The gate is the
 * one Settings, Node Status and Diagnostics already apply; without it this card was the last place a
 * stale warning survived.
 */
@RunWith(RobolectricTestRunner::class)
class WalletHomeSkippedPeerTest {

    @get:Rule
    val compose = createComposeRule()

    private lateinit var node: NodeController

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        // The card reaches the controller only through its start button; the state under test is the
        // one passed in, so the process-wide instance is not started by this file.
        node = NodeController.get(context)
    }

    private fun state(running: Boolean) = NodeController.State(
        status = if (running) NodeController.Status.SYNCING else NodeController.Status.STOPPED,
        peers = 0,
        message = if (running) "Synchronizing Stohn blockchain…" else "Node stopped"
    )

    private fun render(skippedPeer: String?, running: Boolean = true) {
        compose.setContent {
            WalletHome(
                node = node,
                state = state(running),
                reminder = BackupReminder.State(),
                balance = 0L,
                transactions = emptyList(),
                busy = false,
                onTransaction = {},
                onSend = {},
                onReceive = {},
                onActivity = {},
                onNode = {},
                onBackup = {},
                skippedPeer = skippedPeer
            )
        }
    }

    // The home list is lazy, so the Node Status card is only composed once the list is scrolled to
    // it - a plain assertion would search a tree the card is not in yet.
    private fun scrollToNodeCard() {
        compose.onNode(hasScrollToIndexAction())
            .performScrollToNode(hasText("Node Status", substring = true))
    }

    @Test
    fun theWalletHomeNamesThePeerCoreSkipped() {
        render(skippedPeer = "node_bad.example:47218")
        scrollToNodeCard()

        compose.onNodeWithText("Saved peer node_bad.example:47218 is not a valid address, so Core started without it.")
            .assertIsDisplayed()
    }

    @Test
    fun aStoppedNodeDoesNotShowTheIgnoredPeerWarning() {
        // Core is down, so nothing is being started without the peer now.
        render(skippedPeer = "node_bad.example:47218", running = false)

        // The card is still there, and still the way into Node Status; only the stale warning is gone.
        scrollToNodeCard()
        compose.onNodeWithText("Node Status", substring = true).assertIsDisplayed()
        compose.onNodeWithText("is not a valid address", substring = true).assertDoesNotExist()
        compose.onNodeWithText("node_bad.example:47218", substring = true).assertDoesNotExist()
    }

    @Test
    fun theWalletHomeSaysNothingWhenNoPeerWasSkipped() {
        render(skippedPeer = null)
        scrollToNodeCard()

        compose.onNodeWithText("Node Status", substring = true).assertIsDisplayed()
        compose.onNodeWithText("is not a valid address", substring = true).assertDoesNotExist()
    }
}
