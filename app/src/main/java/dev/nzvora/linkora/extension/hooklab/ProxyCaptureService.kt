package dev.nzvora.linkora.extension.hooklab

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

class ProxyCaptureService : Service() {
    private var proxyServer: LocalProxyServer? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopProxyInternal(error = "")
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START, ACTION_REFRESH -> {
                val snap = HookLabStore.snapshot(this)
                if (proxyServer?.isRunning == true && intent.action == ACTION_REFRESH) {
                    updateNotification(snap)
                    return START_STICKY
                }
                startForegroundCompat(buildNotificationText(snap))
                startProxyInternal(snap.proxyPort)
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    override fun onDestroy() {
        stopProxyInternal(error = "")
        super.onDestroy()
    }

    private fun startProxyInternal(requestedPort: Int) {
        stopProxyInternal(error = "", clearRunning = false)
        try {
            val server = LocalProxyServer(
                listenPort = requestedPort,
                targetPortProvider = { HookLabStore.snapshot(this).localPort },
                modeProvider = { HookLabStore.snapshot(this).captureMode },
                authTokenProvider = {
                    val s = HookLabStore.snapshot(this)
                    if (s.requireAuthToken) s.proxyAuthToken else null
                },
                idGenerator = { HookLabStore.nextCaptureId(this) },
                onCaptured = { exchange ->
                    HookLabStore.recordCapture(this, exchange)
                    updateNotification(HookLabStore.snapshot(this))
                },
            )
            val boundPort = server.start()
            proxyServer = server
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hooklab:capture-proxy")
                .apply {
                    setReferenceCounted(false)
                    acquire(4 * 60 * 60 * 1000L)
                }
            HookLabStore.updateProxyState(this, running = true, port = boundPort, error = "")
            updateNotification(HookLabStore.snapshot(this))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start HookLab capture proxy", e)
            HookLabStore.updateProxyState(
                this,
                running = false,
                error = "Could not bind 127.0.0.1:$requestedPort (${e.message ?: e.javaClass.simpleName})",
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun stopProxyInternal(error: String, clearRunning: Boolean = true) {
        runCatching { proxyServer?.stop() }
        proxyServer = null
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
        if (clearRunning) {
            HookLabStore.updateProxyState(this, running = false, error = error)
        }
    }

    private fun updateNotification(snapshot: HookLabSnapshot) {
        if (!snapshot.proxyRunning) return
        startForegroundCompat(buildNotificationText(snapshot))
    }

    private fun buildNotificationText(snapshot: HookLabSnapshot): String {
        val target = when {
            snapshot.captureMode == CaptureMode.SINK -> "Webhook Sink"
            snapshot.localPort in 1..65535 -> ":${snapshot.localPort}"
            else -> "No project"
        }
        return "127.0.0.1:${snapshot.proxyPort} -> $target · ${snapshot.totalCaptured} captured"
    }

    private fun startForegroundCompat(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "HookLab Capture Proxy", NotificationManager.IMPORTANCE_LOW),
        )
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, HookLabActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ProxyCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification: Notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle("HookLab Capture Proxy")
            .setContentText(text)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "Stop", stopIntent).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "HookLabProxyService"
        private const val CHANNEL_ID = "hooklab_proxy_channel"
        private const val NOTIFICATION_ID = 4401

        const val ACTION_START = "dev.nzvora.linkora.extension.hooklab.PROXY_START"
        const val ACTION_STOP = "dev.nzvora.linkora.extension.hooklab.PROXY_STOP"
        const val ACTION_REFRESH = "dev.nzvora.linkora.extension.hooklab.PROXY_REFRESH"

        fun sendAction(context: Context, action: String) {
            val intent = Intent(context, ProxyCaptureService::class.java).setAction(action)
            if (action == ACTION_STOP) {
                context.startService(intent)
            } else {
                context.startForegroundService(intent)
            }
        }
    }
}
