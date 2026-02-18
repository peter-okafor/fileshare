package com.fileshare.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.fileshare.MainActivity
import com.fileshare.R

class FileServerService : Service() {

    private var fileServer: FileServer? = null
    private val binder = LocalBinder()

    companion object {
        const val NOTIFICATION_ID = 1
        const val CHANNEL_ID = "file_server_channel"
        const val DEFAULT_PORT = 8080
    }

    inner class LocalBinder : Binder() {
        fun getService(): FileServerService = this@FileServerService
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val port = intent?.getIntExtra("port", DEFAULT_PORT) ?: DEFAULT_PORT
        val ipAddress = intent?.getStringExtra("ip") ?: "0.0.0.0"

        startForeground(NOTIFICATION_ID, createNotification("http://$ipAddress:$port"))
        startServer(port)

        return START_STICKY
    }

    fun startServer(port: Int = DEFAULT_PORT) {
        if (fileServer == null) {
            fileServer = FileServer(applicationContext, port)
            fileServer?.start()
        }
    }

    fun stopServer() {
        fileServer?.stop()
        fileServer = null
    }

    fun isServerRunning(): Boolean = fileServer?.isAlive == true

    override fun onDestroy() {
        stopServer()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Shows when file server is running"
                setShowBadge(false)
            }
            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(serverUrl: String): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text, serverUrl))
            .setSmallIcon(android.R.drawable.ic_menu_share)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }
}
