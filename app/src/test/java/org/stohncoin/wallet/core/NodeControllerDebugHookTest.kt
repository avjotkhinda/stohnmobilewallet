package org.stohncoin.wallet.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NodeControllerDebugHookTest {
    private lateinit var context: Context
    private lateinit var node: NodeController
    private lateinit var stateFlow: kotlinx.coroutines.flow.MutableStateFlow<NodeController.State>

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("stohn_wallet", Context.MODE_PRIVATE).edit().clear().commit()
        node = NodeController.get(context)
        stateFlow = NodeController::class.java.getDeclaredField("_state").apply { isAccessible = true }.get(node)
            as kotlinx.coroutines.flow.MutableStateFlow<NodeController.State>
        NodeController::class.java.getDeclaredField("storageFailure").apply { isAccessible = true }.set(node, null)
        stateFlow.value = NodeController.State(status = NodeController.Status.SYNCING)
    }

    @Test
    fun `the debug hook forces the storage-failure ERROR state`() {
        node.forceStorageFailureForDebug("debug chain write failed")

        assertEquals(NodeController.Status.ERROR, stateFlow.value.status)
        assertTrue("state must report the forced failure", stateFlow.value.message.contains("debug chain write failed"))
    }
}
