package com.zerotts.reader

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Nhật ký chẩn đoán gửi về backend (POST /diag, xem backend/app.py) để debug khi
 * app không ra tiếng dù đã lấy được audio. Backend in từng dòng ra `docker logs`
 * và lưu vào /data/hf/diag.log.
 *
 * Mọi lệnh log an toàn gọi từ luồng bất kỳ, không bao giờ ném lỗi, không chặn.
 * KHÔNG ghi nội dung văn bản người dùng đang đọc, chỉ độ dài.
 */
object Diag {
    private const val MAX_PENDING = 1000
    private const val FLUSH_EVERY_MS = 15_000L

    private val session = UUID.randomUUID().toString().take(8)
    private val pending = ArrayList<JSONObject>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()
    private var errorFlush: Job? = null
    private var appContext: Context? = null

    @Volatile var autoSend: Boolean = true

    fun start(context: Context, settings: SettingsStore) {
        appContext = context.applicationContext
        autoSend = settings.current.diagAuto

        // Crash lần trước: máy chết trước khi kịp gửi, nên đọc lại từ prefs.
        val sp = context.getSharedPreferences("zerotts_diag", Context.MODE_PRIVATE)
        sp.getString("crash", null)?.let {
            e("crash", "App sập ở lần chạy trước:\n$it")
            sp.edit().remove("crash").apply()
        }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, ex ->
            try {
                sp.edit().putString("crash", "thread=${t.name}\n${Log.getStackTraceString(ex).take(3000)}").commit()
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(t, ex)
        }

        logPreviousExits(context, sp)

        i(
            "app",
            "khởi động v${BuildInfo.VERSION} ${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
        )
        scope.launch {
            while (true) {
                delay(FLUSH_EVERY_MS)
                if (autoSend) flush(settings.current.baseUrl)
            }
        }
        scope.launch { delay(1500); if (autoSend) flush(settings.current.baseUrl) }
    }

    /**
     * Lý do các tiến trình trước bị kết thúc, theo hệ thống (API 30+). Process chết
     * khi đang đọc mà không có dòng "App sập" thì chỉ chỗ này mới cho biết là bị
     * hệ thống/HyperOS giết, thiếu RAM, hay crash native (ngoài bộ bắt crash Java).
     * Chỉ ghi các lần mới hơn lần đã ghi trước, lưu mốc trong prefs.
     */
    private fun logPreviousExits(context: Context, sp: android.content.SharedPreferences) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        try {
            val am = context.getSystemService(android.app.ActivityManager::class.java)
            val seen = sp.getLong("lastExitTs", 0L)
            val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 10)
                .filter { it.timestamp > seen }
            for (x in exits.sortedBy { it.timestamp }) {
                val msg = "tiến trình trước kết thúc lúc ${java.text.SimpleDateFormat("HH:mm:ss dd/MM", java.util.Locale.ROOT).format(x.timestamp)}: " +
                    "reason=${exitReasonName(x.reason)} status=${x.status} importance=${x.importance} " +
                    "pss=${x.pss / 1024}MB rss=${x.rss / 1024}MB process=${x.processName} " +
                    "desc=${x.description ?: "-"}"
                if (x.reason == android.app.ApplicationExitInfo.REASON_EXIT_SELF ||
                    x.reason == android.app.ApplicationExitInfo.REASON_USER_REQUESTED
                ) i("exit", msg) else w("exit", msg)
            }
            exits.maxOfOrNull { it.timestamp }?.let { sp.edit().putLong("lastExitTs", it).apply() }
        } catch (ex: Throwable) {
            w("exit", "không đọc được lý do kết thúc tiến trình: ${ex.javaClass.simpleName} ${ex.message}")
        }
    }

    private fun exitReasonName(r: Int): String = when (r) {
        0 -> "UNKNOWN"
        1 -> "EXIT_SELF"
        2 -> "SIGNALED"
        3 -> "LOW_MEMORY"
        4 -> "CRASH"
        5 -> "CRASH_NATIVE"
        6 -> "ANR"
        7 -> "INITIALIZATION_FAILURE"
        8 -> "PERMISSION_CHANGE"
        9 -> "EXCESSIVE_RESOURCE_USAGE"
        10 -> "USER_REQUESTED"
        11 -> "USER_STOPPED"
        12 -> "DEPENDENCY_DIED"
        13 -> "OTHER"
        14 -> "FREEZER"
        15 -> "PACKAGE_STATE_CHANGE"
        16 -> "PACKAGE_UPDATED"
        else -> "reason$r"
    }

    fun i(tag: String, msg: String) = add("I", tag, msg)
    fun w(tag: String, msg: String) = add("W", tag, msg)

    fun e(tag: String, msg: String, ex: Throwable? = null) {
        val full = if (ex == null) msg else "$msg | ${ex.javaClass.simpleName}: ${ex.message}\n" +
            ex.stackTrace.take(6).joinToString("\n") { "  at $it" }
        add("E", tag, full)
        // Lỗi thì gửi sớm, gộp các lỗi dồn dập trong 1,5 giây.
        if (autoSend && errorFlush?.isActive != true) {
            errorFlush = scope.launch {
                delay(1500)
                flush(TtsApp.instance.settings.current.baseUrl)
            }
        }
    }

    private fun add(level: String, tag: String, msg: String) {
        try {
            when (level) {
                "E" -> Log.e("ZeroTTS/$tag", msg)
                "W" -> Log.w("ZeroTTS/$tag", msg)
                else -> Log.i("ZeroTTS/$tag", msg)
            }
            val o = JSONObject().put("t", System.currentTimeMillis()).put("lvl", level)
                .put("tag", tag).put("msg", msg.take(2000))
            synchronized(pending) {
                pending.add(o)
                if (pending.size > MAX_PENDING) pending.removeAt(0)
            }
        } catch (_: Throwable) {
        }
    }

    /** Âm lượng, thiết bị phát ra: nguyên nhân hay gặp khi "có audio mà không nghe thấy gì". */
    fun audioSnapshot(context: Context) {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).joinToString(",") { deviceType(it) }
            i(
                "audio",
                "STREAM_MUSIC=$cur/$max mute=${am.isStreamMute(AudioManager.STREAM_MUSIC)} " +
                    "musicActive=${am.isMusicActive} mode=${am.mode} ringer=${am.ringerMode} " +
                    "bluetoothA2dp=${am.isBluetoothA2dpOn} speaker=${am.isSpeakerphoneOn} outputs=[$devices]",
            )
        } catch (ex: Throwable) {
            w("audio", "không đọc được trạng thái âm thanh: ${ex.message}")
        }
    }

    private fun deviceType(d: AudioDeviceInfo): String = when (d.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bt_a2dp"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bt_sco"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "usb"
        else -> "type${d.type}"
    }

    /** Gửi những gì đang chờ. Trả mô tả kết quả cho nút "Gửi log ngay". */
    suspend fun flush(baseUrl: String, note: String? = null): String = withContext(Dispatchers.IO) {
        flushBlocking(baseUrl, note)
    }

    /** execute() chặn luồng: chỉ gọi trên IO (nút "Gửi log ngay" gọi từ main). */
    private fun flushBlocking(baseUrl: String, note: String?): String {
        val batch = ArrayList<JSONObject>()
        synchronized(pending) {
            batch.addAll(pending)
            pending.clear()
        }
        if (note != null) {
            batch.add(JSONObject().put("t", System.currentTimeMillis()).put("lvl", "I").put("tag", "note").put("msg", note))
        }
        if (batch.isEmpty() && note == null) return "Không có log mới để gửi."
        return try {
            val body = JSONObject()
                .put("session", session)
                .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                .put("sdk", Build.VERSION.SDK_INT)
                .put("app", BuildInfo.VERSION)
                .put("events", JSONArray(batch))
                .toString()
            val req = Request.Builder()
                .url(baseUrl.trim().trimEnd('/') + "/diag")
                .post(body.toRequestBody("application/json".toMediaType()))
                .build()
            http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code}")
            }
            "Đã gửi ${batch.size} dòng log (phiên $session)."
        } catch (ex: Throwable) {
            // Gửi hỏng thì trả lại hàng đợi để lần sau gửi tiếp.
            synchronized(pending) {
                pending.addAll(0, batch)
                while (pending.size > MAX_PENDING) pending.removeAt(0)
            }
            "Gửi log thất bại: ${ex.javaClass.simpleName} ${ex.message ?: ""}"
        }
    }
}

object BuildInfo {
    /** versionName thật của APK đang chạy (tự tăng mỗi lần build, xem build.gradle.kts). */
    val VERSION: String by lazy {
        try {
            Updater.installedVersion(TtsApp.instance).let { (code, name) -> "$name ($code)" }
        } catch (_: Exception) {
            "?"
        }
    }
}
