package org.stohncoin.wallet.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.stohncoin.wallet.security.RootCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/** Owns the single user-requested Full Mode Core as a visible foreground service. */
class NodeService : Service() {
    private lateinit var controller: NodeController
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        controller = NodeController.get(applicationContext)
        createChannel()
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(NodeController.Status.STARTING), type)
        // Keep the CPU (and the Wi-Fi radio) awake while the node syncs, so turning the screen
        // off or opening another app does not slow the download. Released in onDestroy.
        acquireWakeLocks()
        serviceScope.launch {
            controller.state.collect { state ->
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIFICATION_ID, notification(state.status))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (RootCheck.isRooted(applicationContext)) {
            controller.blockForRootedDevice()
            stopSelf()
            // Do not let the system restart the service on a rooted device.
            return START_NOT_STICKY
        }
        controller.startCoreFromService()
        return START_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        releaseWakeLocks()
        controller.stopCoreFromService()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireWakeLocks() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StohnWallet:NodeSync").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "StohnWallet:NodeSync").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseWakeLocks() {
        runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
        wakeLock = null
        runCatching { wifiLock?.let { if (it.isHeld) it.release() } }
        wifiLock = null
    }

    /**
     * Notification content is deliberately coarse. Block heights, peer counts and anything
     * wallet-related stay out of the shade and off the lock screen, and the notification is
     * hidden entirely on secure lock screens.
     */
    private fun notification(status: NodeController.Status): Notification {
        val text = publicText(status)
        val publicVersion = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Stohn Wallet")
            .setContentText("Background service active")
            .setOngoing(true)
            .build()
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Stohn Wallet")
            .setContentText(text)
            .setPublicVersion(publicVersion)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun publicText(status: NodeController.Status): String = when (status) {
        NodeController.Status.STARTING -> "Preparing the local node"
        NodeController.Status.SYNCING -> "Local node synchronizing"
        NodeController.Status.STOPPING -> "Local node stopping"
        NodeController.Status.READY -> "Local node is running"
        NodeController.Status.ERROR -> "Local node stopped"
        NodeController.Status.STOPPED -> "Local node is stopped"
    }

    private fun createChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Stohn Full Node", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private companion object {
        const val CHANNEL_ID = "stohn_node"
        const val NOTIFICATION_ID = 42
    }
}
