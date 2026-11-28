package com.zerotts.reader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Giữ tiến trình engine TTS hệ thống (ZeroTtsService) không bị đóng băng khi app
 * khác (vBook...) đang đọc bằng ZeroTTS với màn hình tắt.
 *
 * Vì sao cần: audio của engine TTS phát trong chính tiến trình này. Ở khoảng giữa
 * hai câu, tiếng câu trước đã phát hết mà câu sau còn đang chờ backend, tiến trình
 * không phát gì, không hiện gì, không có foreground service, nên HyperOS đóng băng
 * nó. Đã đo được một lần đứng 22 phút (2026-11-16), chỉ rã đông khi mở app.
 *
 * Service bật một lần cho cả phiên đọc, không bật/tắt theo từng câu: bật/tắt theo
 * câu thì vẫn hở đúng khoảng chờ mạng đó. Tự tắt sau [IDLE_MS] không có câu nào.
 * Mọi quyết định bật/tắt chạy trên main thread để lệnh tắt không chen vào giữa
 * startForegroundService() và startForeground() (chen vào là app sập).
 */
class EngineKeepAliveService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Phải gọi startForeground trước mọi thứ khác, mọi lần.
        try {
            createChannel()
            ServiceCompat.startForeground(
                this, NOTIF_ID, buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
            )
        } catch (e: Exception) {
            Diag.e("keepalive", "startForeground lỗi, engine có thể bị đóng băng khi tắt màn hình", e)
            requested = false
            stopSelf()
            return START_NOT_STICKY
        }
        if (instance == null) Diag.i("keepalive", "đã chạy foreground service giữ engine")
        instance = this
        refreshWakeLock()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Kể cả khi hệ thống tự huỷ: câu kế tiếp sẽ xin bật lại.
        instance = null
        requested = false
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        Diag.i("keepalive", "đã tắt foreground service giữ engine")
        super.onDestroy()
    }

    /** CPU vẫn có thể ngủ lúc tắt màn hình dù có foreground service; giữ nó thức trong lúc chờ mạng. */
    private fun refreshWakeLock() {
        val wl = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "zerotts:engine")
            .apply { setReferenceCounted(false) }
            .also { wakeLock = it }
        // Không đếm tham chiếu: acquire lại chỉ dời mốc tự nhả.
        wl.acquire(IDLE_MS + 30_000L)
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Engine TTS cho app khác", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("ZeroTTS đang đọc cho app khác")
            .setContentText("Giữ engine chạy khi tắt màn hình. Tự tắt khi ngừng đọc.")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        /** Tắt sau chừng này thời gian không có câu nào (vBook chuyển chương, người dùng dừng). */
        private const val IDLE_MS = 90_000L
        private const val CHANNEL = "engine"
        private const val NOTIF_ID = 2
        private const val DENIED_LOG_EVERY_MS = 60_000L

        private val main = Handler(Looper.getMainLooper())
        private lateinit var appContext: Context

        // Chỉ đọc/ghi trên main thread.
        private var requested = false
        private var instance: EngineKeepAliveService? = null
        private var lastDeniedLog = 0L

        private val idleStop = Runnable { stopNow() }

        /** Gọi khi engine nhận/xong một câu. An toàn từ luồng bất kỳ, không chặn. */
        fun touch(context: Context) {
            val ctx = context.applicationContext
            main.post { touchOnMain(ctx) }
        }

        /** Engine bị hệ thống huỷ: tắt luôn. */
        fun release() {
            main.post {
                main.removeCallbacks(idleStop)
                stopNow()
            }
        }

        private fun touchOnMain(ctx: Context) {
            appContext = ctx
            if (!requested) {
                try {
                    ContextCompat.startForegroundService(ctx, Intent(ctx, EngineKeepAliveService::class.java))
                    requested = true
                } catch (e: IllegalStateException) {
                    // ForegroundServiceStartNotAllowedException (API 31+) là lớp con của
                    // IllegalStateException. Bị chặn thì vẫn đọc tiếp, chỉ không được bảo vệ.
                    val now = System.currentTimeMillis()
                    if (now - lastDeniedLog > DENIED_LOG_EVERY_MS) {
                        lastDeniedLog = now
                        Diag.w(
                            "keepalive",
                            "hệ thống chặn mở foreground service từ nền (${e.javaClass.simpleName}); " +
                                "tắt tối ưu pin cho ZeroTTS trong Cài đặt của app",
                        )
                    }
                }
            }
            instance?.refreshWakeLock()
            main.removeCallbacks(idleStop)
            if (requested) main.postDelayed(idleStop, IDLE_MS)
        }

        private fun stopNow() {
            if (!requested) return
            if (instance == null) {
                // Đã xin bật nhưng onStartCommand chưa chạy: tắt lúc này là sập app. Chờ thêm.
                main.postDelayed(idleStop, 1_000L)
                return
            }
            requested = false
            appContext.stopService(Intent(appContext, EngineKeepAliveService::class.java))
            // Đã [IDLE_MS] không có câu nào: lúc an toàn để cài bản mới, cài sẽ giết tiến trình.
            Updater.checkInBackground(appContext)
        }
    }
}
