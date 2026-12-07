package tw.nekomimi.nekogram.utils

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.LaunchActivity
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Foreground service that keeps the built-in WS bridge (local MTProto proxy
 * on 127.0.0.1:1443) alive. Mirrors the standalone tg-ws-proxy app's
 * ProxyService pattern, adapted to Nagram:
 *
 * - foreground service + own notification channel/id and strings
 * - PARTIAL_WAKE_LOCK with a 30 min timeout, refreshed every 25 min
 * - START_REDELIVER_INTENT so the system restarts it (with the last intent)
 *   if it is killed; a null intent also re-starts from the saved toggle
 * - port-availability precheck before binding
 * - onTaskRemoved does nothing on purpose: the service must survive the
 *   app being swiped away from recents (manifest stopWithTask=false)
 */
class TgWsBridgeService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    @Volatile
    private var stopInProgress = false
    private var notificationStartedAtMs: Long = 0L

    companion object {
        const val ACTION_START = "tw.nekomimi.nekogram.utils.TgWsBridgeService.START"
        const val ACTION_STOP = "tw.nekomimi.nekogram.utils.TgWsBridgeService.STOP"
        const val ACTION_RESTART = "tw.nekomimi.nekogram.utils.TgWsBridgeService.RESTART"

        private const val NOTIFICATION_ID = 102
        private const val CHANNEL_ID = "tgws_bridge_channel_min"
        private const val TAG = "TgWsBridgeService"

        // WakeLock refresh interval (25 min, re-acquire before the 30-min timeout).
        private const val WAKELOCK_TIMEOUT_MS = 30L * 60 * 1000
        private const val WAKELOCK_REFRESH_MS = 25L * 60 * 1000

        // Delay before restarting after a stop: long enough for the old
        // service instance to be destroyed and stopNative to clear
        // isRunning, so the restart is not dropped by the dying instance.
        private const val RESTART_DELAY_MS = 3000L

        /** Start the bridge (no-op if already running). */
        fun start(context: Context) {
            val intent = Intent(context, TgWsBridgeService::class.java).apply {
                action = ACTION_START
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "start failed", e)
            }
        }

        /** Stop the bridge (no-op if not running). */
        fun stop(context: Context) {
            if (!TgWsBridge.isRunning.get()) {
                return
            }
            val intent = Intent(context, TgWsBridgeService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (e: Throwable) {
                Log.w(TAG, "stop failed", e)
            }
        }

        /**
         * Restart the bridge: stop, then start again after RESTART_DELAY_MS.
         * The delay matters: stopping tears the native core down on a
         * background thread, so an immediate start is dropped by
         * startBridge ("already running") and the bridge never comes back
         * (settings-save disconnect bug, 2026-12-04). Same pattern as the
         * onTimeout path.
         */
        fun restart(context: Context) {
            if (!TgWsBridge.isRunning.get()) {
                return
            }
            val intent = Intent(context, TgWsBridgeService::class.java).apply {
                action = ACTION_RESTART
            }
            try {
                context.startService(intent)
            } catch (e: Throwable) {
                Log.w(TAG, "restart failed", e)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startBridge()
            ACTION_STOP -> stopBridge()
            ACTION_RESTART -> {
                stopBridge()
                scheduleRestart(RESTART_DELAY_MS, "settings")
            }
            null -> {
                // System restarted the service after a kill (START_REDELIVER_INTENT).
                // Only resume if the toggle is still on.
                if (TgWsBridge.isEnabled()) {
                    Log.i(TAG, "Service restarted by system, resuming bridge")
                    startBridge()
                } else {
                    stopSelf()
                }
            }
        }
        return START_REDELIVER_INTENT
    }

    private fun isPortAvailable(bindIp: String, port: Int): Boolean {
        return try {
            ServerSocket().use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(InetAddress.getByName(bindIp), port))
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun startBridge() {
        // A start request is authoritative: clear any stale stop flag left by
        // an earlier stop/start interleave. Otherwise the flag can stick at
        // true, startBridge keeps returning early, and the service can no
        // longer stop itself when onTimeout fires -> the 6 h crash
        // (ForegroundServiceDidNotStopInTimeException, 2026-12-02 vc1259).
        stopInProgress = false
        if (TgWsBridge.isRunning.get()) {
            Log.i(TAG, "startBridge: already running, ignoring")
            return
        }
        notificationStartedAtMs = System.currentTimeMillis()

        val notification = createNotification(
            LocaleController.getString("wsBridgeNotificationStarting")
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        acquireWakeLock()

        Thread({
            if (!isPortAvailable(TgWsBridge.BRIDGE_HOST, TgWsBridge.BRIDGE_PORT)) {
                Log.e(TAG, "Port ${TgWsBridge.BRIDGE_HOST}:${TgWsBridge.BRIDGE_PORT} is not available")
                serviceScope.launch {
                    updateNotification(
                        LocaleController.getString("wsBridgeNotificationPortBusy")
                    )
                    delay(3000)
                    stopBridge()
                }
                return@Thread
            }

            val result = TgWsBridge.startNative(this@TgWsBridgeService)
            if (result == 0) {
                Log.i(TAG, "Bridge ready: listening on ${TgWsBridge.BRIDGE_HOST}:${TgWsBridge.BRIDGE_PORT}")
                updateNotification(
                    LocaleController.getString("wsBridgeNotificationRunning")
                )
            } else {
                Log.e(TAG, "startNative returned $result")
                serviceScope.launch {
                    updateNotification(
                        LocaleController.getString("wsBridgeNotificationStartFailed")
                    )
                    delay(3000)
                    stopBridge()
                }
            }
        }, "TgWsBridgeStart").apply {
            isDaemon = true
            start()
        }

        // Warn if the bridge still is not up after 5 s (stuck / silent failure).
        serviceScope.launch {
            delay(5000)
            if (!TgWsBridge.isRunning.get() && !stopInProgress) {
                Log.w(TAG, "Bridge not running 5 s after start, may be blocked or failing silently")
            }
        }

        // WakeLock refresh: re-acquire before the system timeout expires.
        serviceScope.launch {
            while (!stopInProgress) {
                delay(WAKELOCK_REFRESH_MS)
                if (!stopInProgress) {
                    refreshWakeLock()
                }
            }
        }

        // No proactive restart: this service is SPECIAL_USE (like the
        // original tgwsproxy app), not dataSync, so Android 15+ does not
        // impose the 6 h dataSync timeout on it. It can run indefinitely.
    }

    private fun stopBridge() {
        // Relinquish foreground state + request stop UNCONDITIONALLY, even if
        // a stop is already in progress: a stale stopInProgress flag must
        // never block this, or Android 15+ kills the app with
        // ForegroundServiceDidNotStopInTimeException when the 6 h dataSync
        // limit hits (onTimeout -> stopBridge must actually stop).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
        if (stopInProgress) return
        stopInProgress = true
        // Stop the native proxy on a background thread. Do NOT wait for it:
        // the service must relinquish foreground state immediately.
        Thread({
            try {
                TgWsBridge.stopNative(this@TgWsBridgeService)
            } catch (e: Exception) {
                Log.w(TAG, "stopNative failed", e)
            }
        }, "TgWsBridgeStop").apply {
            isDaemon = true
            start()
        }
        updateNotification(
            LocaleController.getString("wsBridgeNotificationStopping")
        )
        releaseWakeLock()
    }

    /** Restart the bridge after [delayMs], if the toggle is still on. */
    private fun scheduleRestart(delayMs: Long, reason: String) {
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            try {
                if (TgWsBridge.isEnabled()) {
                    TgWsBridgeService.start(applicationContext)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "bridge restart after $reason failed", e)
            }
        }, delayMs)
    }

    /**
     * Safety net: Android 15+ stops a dataSync foreground service after 6 h.
     * This service is SPECIAL_USE so the timeout should not fire, but if it
     * ever does, stop promptly then restart if the toggle is still on.
     */
    override fun onTimeout(startId: Int) {
        Log.i(TAG, "FGS timeout (6 h dataSync limit), stopping and restarting bridge")
        stopBridge()
        if (TgWsBridge.isEnabled()) {
            scheduleRestart(RESTART_DELAY_MS, "timeout")
        }
    }

    /**
     * Called when the user swipes the app from recents. The service keeps
     * running on purpose (manifest stopWithTask=false).
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (TgWsBridge.isRunning.get()) {
            Log.i(TAG, "onTaskRemoved: bridge is running, service stays alive")
        }
    }

    private fun acquireWakeLock() {
        try {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "TgWsBridge::ServiceWakeLock"
            ).apply {
                acquire(WAKELOCK_TIMEOUT_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire WakeLock", e)
        }
    }

    private fun refreshWakeLock() {
        try {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "TgWsBridge::ServiceWakeLock"
            ).apply {
                acquire(WAKELOCK_TIMEOUT_MS)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to refresh WakeLock", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release WakeLock", e)
        }
        wakeLock = null
    }

    private fun updateNotification(content: String) {
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager?.notify(NOTIFICATION_ID, createNotification(content))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update notification", e)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                LocaleController.getString("wsBridgeChannelName"),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = LocaleController.getString("wsBridgeChannelDesc")
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun createNotification(content: String): Notification {
        val openIntent = Intent(this, LaunchActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this, 1, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, TgWsBridgeService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(LocaleController.getString("wsBridgeNotificationTitle"))
            .setContentText(content)
            .setSmallIcon(R.mipmap.ic_launcher_tgbridge)
            .setContentIntent(openPendingIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                LocaleController.getString("wsBridgeNotificationStop"),
                stopPendingIntent
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setWhen(notificationStartedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis())
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onDestroy() {
        stopInProgress = false
        releaseWakeLock()
        if (TgWsBridge.isRunning.get()) {
            TgWsBridge.isRunning.set(false)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
