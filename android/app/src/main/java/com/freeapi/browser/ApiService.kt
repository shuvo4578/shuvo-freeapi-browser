package com.freeapi.browser

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log

class ApiService : Service() {

    private var server: ApiServer? = null
    private val statusHandler = Handler(Looper.getMainLooper())
    private val statusRefresh = object : Runnable {
        override fun run() {
            if (!ServerState.running) return
            val app = application as App
            val profiles = app.profiles.all()
            val active = profiles.count { it.claudeLoggedIn && it.enabled }
            updateNotification(
                "http://127.0.0.1:${ServerState.PORT}/v1 · " +
                    "$active/${profiles.size} active · " +
                    "${ServerState.successRequests.get()} ok · ${ServerState.failedRequests.get()} failed",
            )
            statusHandler.postDelayed(this, 10_000)
        }
    }

    private fun scheduleStatusRefresh() {
        statusHandler.removeCallbacks(statusRefresh)
        statusHandler.postDelayed(statusRefresh, 2_000)
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundCompat(buildNotification("Starting local API server"))

        val app = application as App
        app.browserBridge.warm(app.profiles.all())
        val instance = ApiServer(
            app.profiles,
            ChatRouter(app.profiles, app.browserBridge),
            app.apiKey,
        )
        val started = runCatching { instance.start(SOCKET_READ_TIMEOUT, false) }
        if (started.isSuccess) {
            server = instance
            ServerState.running = true
            ServerState.lastError = null
            Log.i(TAG, "Local API server listening on 127.0.0.1:${ServerState.PORT}")
            updateNotification("http://127.0.0.1:${ServerState.PORT}/v1")
            scheduleStatusRefresh()
        } else {
            val reason = started.exceptionOrNull()
            ServerState.running = false
            ServerState.lastError =
                "Port ${ServerState.PORT} is busy. Close the other server and retry."
            Log.e(TAG, "Could not start local API server", reason)
            updateNotification("Port ${ServerState.PORT} is busy. Close the other server and retry.")
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        statusHandler.removeCallbacksAndMessages(null)
        server?.stop()
        server = null
        (application as App).browserBridge.closeAll()
        ServerState.running = false
        Log.i(TAG, "Local API server stopped")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "API server", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("Freeapi API is running")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        const val ACTION_STOP = "com.freeapi.browser.STOP_API"
        private const val TAG = "FreeapiApiService"
        private const val CHANNEL_ID = "freeapi_server"
        private const val NOTIFICATION_ID = 42
        private const val SOCKET_READ_TIMEOUT = 10_000
    }
}
