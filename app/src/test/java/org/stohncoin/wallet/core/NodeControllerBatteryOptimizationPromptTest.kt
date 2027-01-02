package org.stohncoin.wallet.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.lang.reflect.Field
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The automatic battery-optimization prompt runs at most once per app session. */
@RunWith(RobolectricTestRunner::class)
class NodeControllerBatteryOptimizationPromptTest {
    private lateinit var context: Context
    private lateinit var node: NodeController
    private lateinit var promptShownField: Field
    private lateinit var rootBlockedField: Field
    private lateinit var stateFlow: MutableStateFlow<NodeController.State>
    private lateinit var previousExempt: (Context) -> Boolean
    private lateinit var previousRequest: (Context) -> Unit
    private var previousPromptShown = false
    private var previousRootBlocked = false

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(NodeController.WALLET_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        node = NodeController.get(context)
        promptShownField = NodeController::class.java.getDeclaredField("batteryOptPromptShown").apply { isAccessible = true }
        rootBlockedField = NodeController::class.java.getDeclaredField("rootBlocked").apply { isAccessible = true }
        stateFlow = NodeController::class.java.getDeclaredField("_state").apply { isAccessible = true }.get(node)
            as MutableStateFlow<NodeController.State>
        previousExempt = node.isBatteryOptimizationExempt
        previousRequest = node.requestBatteryOptimization
        previousPromptShown = promptShownField.getBoolean(node)
        previousRootBlocked = rootBlockedField.getBoolean(node)
        promptShownField.setBoolean(node, false)
        rootBlockedField.setBoolean(node, false)
        stateFlow.value = NodeController.State(status = NodeController.Status.STOPPED)
    }

    @After
    fun tearDown() {
        node.isBatteryOptimizationExempt = previousExempt
        node.requestBatteryOptimization = previousRequest
        promptShownField.setBoolean(node, previousPromptShown)
        rootBlockedField.setBoolean(node, previousRootBlocked)
        stateFlow.value = NodeController.State(status = NodeController.Status.STOPPED)
    }

    @Test
    fun `the automatic prompt runs only once per app session`() {
        var prompts = 0
        node.isBatteryOptimizationExempt = { false }
        node.requestBatteryOptimization = { prompts++ }

        node.start()
        node.start()

        assertEquals("the prompt must run once per app session", 1, prompts)
    }

    @Test
    fun `the automatic prompt never runs when the exemption is already granted`() {
        var prompts = 0
        node.isBatteryOptimizationExempt = { true }
        node.requestBatteryOptimization = { prompts++ }

        node.start()
        node.start()

        assertEquals("the prompt must not run when the exemption is granted", 0, prompts)
    }
}
