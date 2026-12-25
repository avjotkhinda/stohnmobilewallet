package org.stohncoin.wallet.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.MainActivity

@RunWith(RobolectricTestRunner::class)
class MainActivityCrashHandlerTest {

    private lateinit var context: Context
    private lateinit var logFile: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        logFile = File(context.filesDir, "node_diagnostics.log")
        logFile.delete()
        resetCrashHandlerFlag()
    }

    @After
    fun tearDown() {
        logFile.delete()
        resetCrashHandlerFlag()
    }

    @Test
    fun uncaughtThrowableIsLoggedAndSwallowed() {
        val savedHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, _ -> }
        try {
            MainActivity.installCrashHandler(context)
            val handler = Thread.getDefaultUncaughtExceptionHandler()
            // Must not propagate the throwable to the caller.
            handler!!.uncaughtException(Thread.currentThread(), IllegalStateException("onClick boom"))
            assertTrue("diagnostic log should contain the throwable", logFile.readText().contains("onClick boom"))
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(savedHandler)
        }
    }

    private fun resetCrashHandlerFlag() {
        val field = MainActivity::class.java.getDeclaredField("crashHandlerInstalled")
        field.isAccessible = true
        field.setBoolean(null, false)
    }
}
