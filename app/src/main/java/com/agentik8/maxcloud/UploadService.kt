package com.agentik8.maxcloud

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Держит процесс живым, пока идут загрузки, и показывает уведомление с прогрессом. */
class UploadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(getString(R.string.notif_title)),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )

        var lastUploadId = -1L
        var lastSent = 0L
        var lastSampleAt = 0L
        var speedBytesPerSecond = 0L

        scope.launch {
            UploadManager.items.collect { list ->
                val active = list.count { it.isActive }
                if (active == 0) {
                    ServiceCompat.stopForeground(this@UploadService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    val uploading = list.firstOrNull { it.status == Status.UPLOADING }
                    val notification = if (uploading != null) {
                        val now = System.currentTimeMillis()
                        if (uploading.id != lastUploadId || uploading.sent < lastSent) {
                            lastUploadId = uploading.id
                            lastSent = uploading.sent
                            lastSampleAt = now
                            speedBytesPerSecond = 0L
                        } else {
                            val elapsed = now - lastSampleAt
                            if (elapsed > 0L) {
                                val delta = (uploading.sent - lastSent).coerceAtLeast(0L)
                                speedBytesPerSecond = delta * 1000L / elapsed
                                lastSent = uploading.sent
                                lastSampleAt = now
                            }
                        }

                        val percent = if (uploading.size > 0L) {
                            ((uploading.sent * 100L) / uploading.size).toInt().coerceIn(0, 100)
                        } else 0
                        val details = "${uploading.name} · $percent% · ${formatSpeed(speedBytesPerSecond)}"
                        buildNotification(details, percent)
                    } else {
                        lastUploadId = -1L
                        lastSent = 0L
                        lastSampleAt = 0L
                        speedBytesPerSecond = 0L
                        buildNotification("Подготовка файлов, в очереди: $active")
                    }
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel),
                NotificationManager.IMPORTANCE_LOW,
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String, progress: Int? = null): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)

        if (progress != null) {
            builder.setProgress(100, progress.coerceIn(0, 100), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    private fun formatSpeed(bytesPerSecond: Long): String {
        if (bytesPerSecond < 1024L) return "$bytesPerSecond Б/с"
        val kb = bytesPerSecond / 1024.0
        if (kb < 1024.0) return String.format(java.util.Locale.getDefault(), "%.1f КБ/с", kb)
        val mb = kb / 1024.0
        return String.format(java.util.Locale.getDefault(), "%.1f МБ/с", mb)
    }

    companion object {
        private const val CHANNEL_ID = "upload"
        private const val NOTIFICATION_ID = 1
    }
}
