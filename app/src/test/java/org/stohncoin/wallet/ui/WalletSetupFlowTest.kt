@file:Suppress("DEPRECATION") // no v2 createComposeRule available in this Compose version
package org.stohncoin.wallet.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.stohncoin.wallet.core.NodeController
import org.stohncoin.wallet.runtime.RuntimeBackend
import org.stohncoin.wallet.wallet.BackupContainer
import org.stohncoin.wallet.wallet.BackupCrypto
import org.stohncoin.wallet.wallet.BackupManifest

@RunWith(RobolectricTestRunner::class)
class WalletSetupFlowTest {

    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val temp = TemporaryFolder()

    private val password = "correct horse battery staple"

    private fun sha256Hex(data: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

    private fun buildBackup(file: File) {
        val wallet = ByteArray(128) { (it % 251).toByte() }
        val archive = File(temp.root, "wallet.zip")
        ZipOutputStream(FileOutputStream(archive)).use { zip ->
            zip.putNextEntry(ZipEntry(BackupContainer.ENTRY_WALLET))
            zip.write(wallet)
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(BackupContainer.ENTRY_MANIFEST))
            zip.write(
                BackupManifest.render("0.28.2-fullmode", "stohn-wallet", 123_456L, sha256Hex(wallet))
                    .toByteArray(Charsets.US_ASCII)
            )
            zip.closeEntry()
        }
        BackupCrypto.encrypt(archive, file, password.toCharArray())
        archive.delete()
    }

    @Test
    fun `a passkey set in setup stays marked set after saved-state restore`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val node = NodeController.get(context)
        val backendField = NodeController::class.java.getDeclaredField("backend").apply { isAccessible = true }
        val previousBackend = backendField.get(node) as RuntimeBackend?
        val previousRestart = node.restartForWalletChange
        try {
            backendField.set(
                node,
                object : RuntimeBackend {
                    override val dataDir: File = File(temp.root, "passkey-setup-data")
                    override val rpcPort: Int = 0
                    override suspend fun start() = Unit
                    override suspend fun stop() = Unit
                    override fun corePath(file: File): String = file.absolutePath
                    override fun runWalletTool(
                        workspace: File,
                        walletName: String,
                        command: String,
                        dumpFile: File?,
                        walletFormat: String?,
                        network: RuntimeBackend.Network?
                    ): RuntimeBackend.ToolResult = RuntimeBackend.ToolResult(0, "", "")
                    override suspend fun rpcPassphraseString(
                        method: String,
                        passphrases: List<CharArray>,
                        trailing: List<Any?>,
                        walletName: String?
                    ): String {
                        assertEquals("encryptwallet", method)
                        return "wallet encrypted"
                    }
                }
            )
            node.restartForWalletChange = { _, _ -> }

            val tester = StateRestorationTester(compose)
            tester.setContent {
                WalletSetupPage(
                    node = node,
                    walletName = "Test wallet",
                    walletEncrypted = false,
                    walletReady = true,
                    onCreateWallet = {},
                    onFinished = {}
                )
            }

            compose.onNodeWithText("Skip this step for now").performScrollTo().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Set a wallet passkey").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(hasSetTextAction() and hasText("Passkey"))
                .performTextInput("password123")
            compose.onNode(hasSetTextAction() and hasText("Confirm passkey"))
                .performTextInput("password123")
            compose.onNodeWithText("Set wallet passkey").performScrollTo().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("This wallet has a passkey").fetchSemanticsNodes().isNotEmpty()
            }

            // The host still reports the old flag here; the local set flag must survive restore.
            tester.emulateSavedInstanceStateRestore()

            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("This wallet has a passkey").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("This wallet has a passkey").assertIsDisplayed()
            compose.onAllNodesWithText("Set wallet passkey").assertCountEquals(0)
        } finally {
            backendField.set(node, previousBackend)
            node.restartForWalletChange = previousRestart
        }
    }

    @Test
    fun `the first wallet name step advances after Continue`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        var createdName: String? = null

        compose.setContent {
            WalletSetupPage(
                node = NodeController.get(context),
                walletName = null,
                walletEncrypted = false,
                walletReady = false,
                onCreateWallet = { createdName = it },
                onFinished = {}
            )
        }

        compose.onNode(hasSetTextAction() and hasText("Wallet name"))
            .performTextInput("main")
        compose.onNodeWithText("Continue").performClick()

        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Save a backup").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("main", createdName)
    }

    @Test
    fun `a new wallet setup starts at the name step and opens its own wallet`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        var createdName: String? = null
        val ready = mutableStateOf(false)

        compose.setContent {
            WalletSetupPage(
                node = NodeController.get(context),
                walletName = null,
                walletEncrypted = false,
                walletReady = ready.value,
                onCreateWallet = {
                    createdName = it
                    ready.value = true
                },
                onFinished = {}
            )
        }

        compose.onNode(hasSetTextAction() and hasText("Wallet name"))
            .performTextInput("travel")
        compose.onNodeWithText("Continue").performClick()

        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Save a backup").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals("travel", createdName)
        compose.onNodeWithText("Continue").performScrollTo().assertIsEnabled()
    }

    @Test
    fun `saving and verifying a backup shows saved and verified on completion`() {
        val context: Context = ApplicationProvider.getApplicationContext()
        val fixture = File(temp.root, "fixture.stohnbackup")
        buildBackup(fixture)
        val destination = File(temp.root, "saved.stohnbackup")
        val uri = Uri.fromFile(destination)

        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?
            ) {
                dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri))
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }

        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                WalletSetupPage(
                    node = NodeController.get(context),
                    walletName = "Test wallet",
                    walletEncrypted = true,
                    walletReady = true,
                    onCreateWallet = {},
                    onFinished = {},
                    writeBackup = { _, target, chars ->
                        try {
                            context.contentResolver.openOutputStream(target)?.use { output ->
                                fixture.inputStream().use { it.copyTo(output) }
                            } ?: error("Unable to write the backup file")
                        } finally {
                            chars.fill('\u0000')
                        }
                    }
                )
            }
        }

        compose.onNode(hasSetTextAction() and hasText("Backup password"))
            .performScrollTo()
            .performTextInput(password)
        compose.onNodeWithText("Choose location and save backup")
            .performScrollTo()
            .performClick()

        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Backup saved, not verified").fetchSemanticsNodes().isNotEmpty()
        }

        compose.onNodeWithText("Verify backup").performScrollTo().performClick()

        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Backup saved and verified").fetchSemanticsNodes().isNotEmpty()
        }

        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.onNodeWithText("Continue").performScrollTo().performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Protect the app").fetchSemanticsNodes().isNotEmpty()
        }
        val skipAppLock = compose.onAllNodesWithText("Skip this step for now")
            .fetchSemanticsNodes().isNotEmpty()
        if (skipAppLock) {
            compose.onNodeWithText("Skip this step for now").performScrollTo().performClick()
        } else {
            compose.onNodeWithText("Continue").performScrollTo().performClick()
        }

        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Saved and verified").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Saved and verified").performScrollTo().assertIsDisplayed()
        assertTrue("the saved backup file must exist", destination.isFile)
    }
}
