package com.zerotts.reader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Giữ tiến trình sống khi tắt màn hình. Engine nằm ở TtsApp; service chỉ lo
 * thông báo, nút điều khiển và wake lock.
 */
class PlaybackService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var observer: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val engine = TtsApp.instance.engine
        when (intent?.action) {
            ACTION_PAUSE -> engine.pause()
            ACTION_RESUME -> engine.resume()
            ACTION_STOP -> engine.stop()
        }

        createChannel()
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(engine.state.value),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        acquireWakeLock()

        if (observer == null) {
            observer = scope.launch {
                engine.state.collect { s ->
                    if (s.phase == Phase.IDLE || s.phase == Phase.FINISHED || s.phase == Phase.ERROR) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    } else {
                        getSystemService(NotificationManager::class.java)
                            .notify(NOTIF_ID, buildNotification(s))
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "zerotts:playback").apply {
            acquire(6 * 60 * 60 * 1000L)
        }
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Đang đọc", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun buildNotification(s: PlayerUiState): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        fun action(name: String, title: String) = NotificationCompat.Action(
            0, title,
            PendingIntent.getService(
                this, name.hashCode(),
                Intent(this, PlaybackService::class.java).setAction(name),
                PendingIntent.FLAG_IMMUTABLE,
            ),
        )

        val paused = s.phase == Phase.PAUSED
        val text = when {
            paused -> "Tạm dừng"
            s.buffering -> "Đang đệm..."
            s.segments.isNotEmpty() && s.current >= 0 -> "Câu ${s.current + 1}/${s.segments.size}"
            else -> "Đang chuẩn bị..."
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("ZeroTTS đang đọc")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(if (paused) action(ACTION_RESUME, "Tiếp tục") else action(ACTION_PAUSE, "Tạm dừng"))
            .addAction(action(ACTION_STOP, "Dừng"))
            .build()
    }

    companion object {
        const val ACTION_START = "com.zerotts.reader.START"
        const val ACTION_PAUSE = "com.zerotts.reader.PAUSE"
        const val ACTION_RESUME = "com.zerotts.reader.RESUME"
        const val ACTION_STOP = "com.zerotts.reader.STOP"
        private const val CHANNEL = "playback"
        private const val NOTIF_ID = 1
    }
}
