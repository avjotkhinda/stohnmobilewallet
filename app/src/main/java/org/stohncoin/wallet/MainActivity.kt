package org.stohncoin.wallet

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import org.stohncoin.wallet.ui.Appearance
import org.stohncoin.wallet.ui.DarkScheme
import org.stohncoin.wallet.ui.DarkText
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import org.stohncoin.wallet.core.AppUpdate
import org.stohncoin.wallet.core.NodeController
import org.stohncoin.wallet.core.PaymentNotifier
import org.stohncoin.wallet.runtime.RuntimeBackend
import org.stohncoin.wallet.runtime.RuntimeManifest
import org.stohncoin.wallet.runtime.RuntimeManifestTransport
import org.stohncoin.wallet.runtime.RuntimeTemp
import org.stohncoin.wallet.runtime.SignedRuntimeManifest
import org.stohncoin.wallet.security.AppAuthManager
import org.stohncoin.wallet.security.LockGate
import org.stohncoin.wallet.security.RootCheck
import org.stohncoin.wallet.ui.LockScreen
import org.stohncoin.wallet.ui.RootBlockedScreen
import org.stohncoin.wallet.ui.StohnWalletScreen
import org.stohncoin.wallet.ui.failureCause
import org.stohncoin.wallet.ui.toast
import org.stohncoin.wallet.wallet.BackupStagingCleanup

class MainActivity : FragmentActivity() {
    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* FGS remains functional even when notification permission is denied. */ }

    /** Owned by the activity so both cold start and resume gate on the authenticator. */
    private var locked by mutableStateOf(false)
    /** True when root indicators are present, so the wallet screens stay hidden. */
    private var deviceRooted by mutableStateOf(false)
    /** Root checks that matched, shown on the blocked screen for diagnosis. */
    private var deviceRootReasons by mutableStateOf<List<String>>(emptyList())
    private var backgroundedAtMillis = 0L
    /** Transaction a tapped payment notification asked to open, consumed by the wallet screen. */
    private var pendingTxid by mutableStateOf<String?>(null)
    /** Network and wallet scope of that notification, so it opens the right wallet. */
    private var pendingOpenScope by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashHandler(applicationContext)
        // Keep every wallet screen out of screenshots and the recents thumbnail.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        // A rooted device defeats the app's local protections, so refuse to run at all.
        deviceRootReasons = RootCheck.rootReasons(applicationContext)
        deviceRooted = deviceRootReasons.isNotEmpty()
        Appearance.load(applicationContext)
        if (deviceRooted) {
            // Stop a node the service may still be running from before the app opened.
            NodeController.get(applicationContext).blockForRootedDevice()
            setContent {
                MaterialTheme(colorScheme = Appearance.scheme()) {
                    CompositionLocalProvider(LocalContentColor provides DarkText) {
                        RootBlockedScreen(deviceRootReasons)
                    }
                }
            }
            return
        }
        // Run ordered update steps before the node or any screen reads stored state. App updates
        // keep the data directory, so wallet and coins are untouched; this only brings app-managed
        // preferences and transient cache forward and records the new build for the next start.
        val update = runCatching { AppUpdate.apply(applicationContext) }
            .onFailure { t ->
                NodeController.appendDiagnostic(applicationContext, "AppUpdate", "update steps failed; will retry on next start", t)
            }
            .getOrNull()
        if (update != null && (update.updatedApp || update.applied.isNotEmpty())) {
            NodeController.appendDiagnostic(
                applicationContext,
                "AppUpdate",
                "version ${update.previousVersionCode} -> ${update.currentVersionCode}, " +
                    "schema ${update.previousSchema} -> ${update.schema}, applied ${update.applied}"
            )
            if (update.updatedApp) {
                toast(applicationContext, AppUpdate.updatedMessage(update.previousVersionName, RuntimeManifest.APP_VERSION))
            }
        }
        PaymentNotifier.ensureChannel(applicationContext)
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val node = NodeController.get(applicationContext)
        // Run this cleanup once per process. A rotation or system dialog must not purge files
        // that a backup, import or verification in this process is still using.
        if (beginStartupCleanup()) {
            val nodeStopped = !node.state.value.isRunning
            val appContext = applicationContext
            Thread {
                if (nodeStopped) {
                    // A process that dies mid-run leaves PRoot's unpacked loader in the app cache.
                    runCatching { RuntimeTemp.purge(cacheDir) }
                        .onFailure { Log.w("MainActivity", "PRoot temp cleanup failed", it) }
                }
                // A killed backup, import or wallet migration can leave a plaintext Core wallet
                // snapshot or migration workspace in the node data directory. This runs once per
                // process before any backup or migration operation in this process can start.
                try {
                    val dataDir = RuntimeBackend.dataDirectory(appContext)
                    val removedSnapshots = BackupStagingCleanup.purgeCoreSnapshots(dataDir) { failed, error ->
                        Log.w("MainActivity", "Core wallet snapshot cleanup failed for ${failed.name}", error)
                    }
                    val removedWorkspaces = BackupStagingCleanup.purgeMigrationWorkspaces(dataDir) { failed, error ->
                        Log.w("MainActivity", "wallet migration workspace cleanup failed for ${failed.name}", error)
                    }
                    if (removedSnapshots > 0) Log.i("MainActivity", "removed $removedSnapshots stale Core wallet snapshots")
                    if (removedWorkspaces > 0) Log.i("MainActivity", "removed $removedWorkspaces stale wallet migration workspaces")
                } catch (t: Throwable) {
                    Log.w("MainActivity", "Core wallet staging cleanup failed", t)
                }
                // Collect plaintext backup and import staging left by a killed operation.
                try {
                    val removed = BackupStagingCleanup.purge(cacheDir) { failed, error ->
                        Log.w("MainActivity", "backup staging cleanup failed for ${failed.name}", error)
                    }
                    if (removed > 0) Log.i("MainActivity", "removed $removed stale backup staging entries")
                } catch (t: Throwable) {
                    Log.w("MainActivity", "backup staging cleanup failed", t)
                }
            }.start()
        }
        // The runtime update path. While RuntimeManifest.MANIFEST_URL is blank this is a no-op that
        // makes no request at all; a failed fetch only declines, leaving the pins in force untouched.
        Thread {
            runCatching {
                val outcome = RuntimeManifestTransport.refresh(
                    SignedRuntimeManifest.updateDirectory(applicationContext)
                )
                if (outcome is RuntimeManifestTransport.Outcome.Updated) {
                    NodeController.get(applicationContext).invalidatePinnedPeersCache()
                }
            }
        }.start()
        pendingTxid = intent?.getStringExtra(PaymentNotifier.EXTRA_OPEN_TXID)?.takeIf { it.isNotBlank() }
        pendingOpenScope = intent?.getStringExtra(PaymentNotifier.EXTRA_OPEN_SCOPE)?.takeIf { it.isNotBlank() }
        locked = AppAuthManager.isAppLockEnabled(this)
        setContent {
            MaterialTheme(colorScheme = Appearance.scheme()) {
                            CompositionLocalProvider(LocalContentColor provides DarkText) {
                if (deviceRooted) {
                    RootBlockedScreen(deviceRootReasons)
                } else if (locked) {
                    LockScreen(onUnlocked = { locked = false })
                } else {
                    StohnWalletScreen(
                        node = node,
                        openTxid = pendingTxid,
                        openScope = pendingOpenScope,
                        onOpenTxidConsumed = {
                            pendingTxid = null
                            pendingOpenScope = null
                        }
                    )
                }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Re-check on resume: a device rooted while the app is running must be blocked too.
        deviceRootReasons = RootCheck.rootReasons(applicationContext)
        deviceRooted = deviceRootReasons.isNotEmpty()
        if (deviceRooted) {
            NodeController.get(applicationContext).blockForRootedDevice()
            return
        }
        // The decision itself is pure (LockGate) so the cold-start/resume transitions are unit
        // tested: re-lock once the configured grace has passed, stay open for a short trip into a
        // system dialog or picker, and never gate when no PIN is configured.
        locked = LockGate.mustRelockOnStart(
            appLockEnabled = AppAuthManager.isAppLockEnabled(this),
            backgroundedAtMillis = backgroundedAtMillis,
            now = android.os.SystemClock.elapsedRealtime(),
            graceMillis = AppAuthManager.lockGraceMillis(this)
        )
    }



    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        return try {
            super.dispatchTouchEvent(ev)
        } catch (t: Throwable) {
            NodeController.appendDiagnostic(applicationContext, "Uncaught", "thread=${Thread.currentThread()}", t)
            runCatching { android.util.Log.e("StohnWallet", "Touch dispatch failed", t) }
            toast(applicationContext, "Something went wrong: ${failureCause(t)}")
            true
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(PaymentNotifier.EXTRA_OPEN_TXID)
            ?.takeIf { it.isNotBlank() }
            ?.let {
                pendingTxid = it
                pendingOpenScope = intent.getStringExtra(PaymentNotifier.EXTRA_OPEN_SCOPE)
                    ?.takeIf { scope -> scope.isNotBlank() }
            }
    }

    override fun onStop() {
        backgroundedAtMillis = android.os.SystemClock.elapsedRealtime()
        super.onStop()
    }

    companion object {
        @Volatile private var startupCleanupStarted = false

        /** Returns true only for the first activity creation in this process. */
        private fun beginStartupCleanup(): Boolean {
            if (startupCleanupStarted) return false
            synchronized(this) {
                if (startupCleanupStarted) return false
                startupCleanupStarted = true
            }
            return true
        }

        @Volatile private var crashHandlerInstalled = false

        /** Installs the persistent handler once per process, never once per activity recreation. */
        internal fun installCrashHandler(context: Context) {
            if (crashHandlerInstalled) return
            synchronized(this) {
                if (crashHandlerInstalled) return
                val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
                Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                    NodeController.appendDiagnostic(context, "Uncaught", "thread=$thread", throwable)
                    // Best effort: ask Core to flush and close the wallet before the process dies.
                    runCatching { NodeController.requestGracefulStopOnCrash(context) }
                    // Compose onClick handlers run on the main thread. Swallow an unhandled throw
                    // there so one bad action shows a message instead of killing the app. The
                    // diagnostic above is already recorded, so the failure is not lost. Background
                    // threads keep the previous handler, so real background bugs still surface.
                    if (thread === android.os.Looper.getMainLooper().thread) {
                        runCatching {
                            android.util.Log.e("StohnWallet", "Uncaught throwable on main thread", throwable)
                            toast(context, "Something went wrong: ${failureCause(throwable)}")
                        }
                    } else {
                        previousHandler?.uncaughtException(thread, throwable)
                    }
                }
                crashHandlerInstalled = true
            }
        }
    }
}
