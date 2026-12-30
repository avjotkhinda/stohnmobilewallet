package org.stohncoin.wallet.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.runtime.RuntimeBackend

/** Root detected while the app runs must stop the node and refuse wallet operations. */
@RunWith(RobolectricTestRunner::class)
class NodeControllerRootBlockTest {
    private lateinit var context: Context
    private lateinit var node: NodeController
    private lateinit var blockedField: java.lang.reflect.Field
    private lateinit var stoppedField: java.lang.reflect.Field
    private lateinit var backendField: java.lang.reflect.Field
    private var previousBlocked = false
    private var previousStopped = false
    private var previousBackend: RuntimeBackend? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        node = NodeController.get(context)
        blockedField = NodeController::class.java.getDeclaredField("rootBlocked").apply { isAccessible = true }
        stoppedField = NodeController::class.java.getDeclaredField("userStopped").apply { isAccessible = true }
        backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        previousBlocked = blockedField.getBoolean(node)
        previousStopped = stoppedField.getBoolean(node)
        previousBackend = backendField.get(node) as RuntimeBackend?
    }

    @After
    fun tearDown() {
        blockedField.setBoolean(node, previousBlocked)
        stoppedField.setBoolean(node, previousStopped)
        backendField.set(node, previousBackend)
    }

    @Test
    fun walletOperationsAreRefusedAfterRootBlock() {
        node.blockForRootedDevice()

        val error = runCatching {
            runBlocking { node.inspectWalletDat(File("/tmp/nonexistent-wallet.dat")) }
        }.exceptionOrNull()
        assertTrue("wallet operations must fail after root block", error is IllegalStateException)
        assertEquals("Stohn Wallet does not run on a rooted device", error?.message)

        node.start()
        assertTrue("the node must not start after root block", !node.state.value.isRunning)
    }
}
