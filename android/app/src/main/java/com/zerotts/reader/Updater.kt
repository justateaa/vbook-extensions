package com.zerotts.reader

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Tự cập nhật app từ backend: GET /app/latest.json, thấy versionCode lớn hơn bản
 * đang cài thì tải /app/zerotts.apk, so sha256, rồi cài qua PackageInstaller.
 *
 * Từ Android 12, app đã là "installer of record" của chính nó (tức là lần trước nó
 * đã tự cài bản cập nhật) thì cài được không cần bấm. Lần đầu, hoặc khi máy không
 * cho (HyperOS có thể chặn), hệ thống trả STATUS_PENDING_USER_ACTION: đang mở app
 * thì hiện luôn hộp thoại cài, không thì đẩy thông báo để bấm.
 *
 * Gọi ở hai chỗ: lúc mở app, và lúc engine rảnh (90 giây không có câu nào, xem
 * EngineKeepAliveService). Không bao giờ cài lúc đang đọc: cài là tiến trình bị
 * giết, app đọc truyện sẽ mất tiếng giữa câu.
 */
object Updater {
    private const val CHANNEL = "update"
    private const val NOTIF_ID = 3
    private const val BACKGROUND_EVERY_MS = 30 * 60_000L

    data class Release(val versionCode: Long, val versionName: String, val size: Long, val sha256: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status.asStateFlow()

    /** MainActivity đang hiện: hộp thoại cài mở thẳng được, không cần thông báo. */
    @Volatile var foreground = false

    @Volatile private var lastBackgroundCheck = 0L
    /** Bản đã commit, đang chờ hệ thống/người dùng xác nhận: không tải lại lần nữa. */
    @Volatile private var pendingCode = -1L
    /** Bản người dùng đã bấm Huỷ: không tự hỏi lại trong lần chạy này, trừ khi bấm "Kiểm tra ngay". */
    @Volatile private var declinedCode = -1L
    /** Session do tiến trình này tạo; kết quả của session khác thì bỏ qua. */
    @Volatile private var sessionId = -1

    fun installedVersion(ctx: Context): Pair<Long, String> {
        val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()
        return code to (pi.versionName ?: "?")
    }

    fun canInstall(ctx: Context): Boolean = ctx.packageManager.canRequestPackageInstalls()

    /** Lúc mở app: kiểm tra, có bản mới thì cài luôn. [force] = người dùng bấm "Kiểm tra ngay". */
    fun checkNow(ctx: Context, force: Boolean = false) {
        val app = ctx.applicationContext
        if (force) {
            declinedCode = -1L
            pendingCode = -1L
        }
        scope.launch { run(app, interactive = true) }
    }

    /** Lúc engine rảnh: tối đa mỗi 30 phút một lần, chỉ cài khi đã được cấp quyền. */
    fun checkInBackground(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastBackgroundCheck < BACKGROUND_EVERY_MS) return
        lastBackgroundCheck = now
        val app = ctx.applicationContext
        scope.launch { run(app, interactive = false) }
    }

    private suspend fun run(ctx: Context, interactive: Boolean) {
        // Mở hộp thoại cài làm activity pause/resume, resume lại gọi checkNow: bỏ qua.
        if (!lock.tryLock()) return // đang chạy một lượt khác
        try {
            val base = TtsApp.instance.settings.current.baseUrl.trim().trimEnd('/')
            val (code, name) = installedVersion(ctx)
            if (interactive) _status.value = "Đang kiểm tra cập nhật..."
            val rel = try {
                fetchRelease(base)
            } catch (e: Exception) {
                if (interactive) _status.value = "Không kiểm tra được cập nhật: ${e.message ?: e.javaClass.simpleName}"
                Diag.w("update", "không đọc được latest.json: ${e.javaClass.simpleName} ${e.message ?: ""}")
                return
            }
            if (rel == null) {
                if (interactive) _status.value = "Máy chủ chưa có bản phát hành nào."
                return
            }
            if (rel.versionCode <= code) {
                if (interactive) _status.value = "Đang dùng bản mới nhất ($name)."
                return
            }
            if (rel.versionCode == pendingCode) return
            if (rel.versionCode == declinedCode) {
                if (interactive) _status.value = "Có bản ${rel.versionName}, bạn đã huỷ cài. Bấm Kiểm tra ngay để cài."
                return
            }
            if (!canInstall(ctx)) {
                _status.value = "Có bản ${rel.versionName}. Cần cho phép ZeroTTS cài ứng dụng để tự cập nhật."
                Diag.w("update", "có bản ${rel.versionName} nhưng chưa được cấp quyền cài app")
                return
            }
            _status.value = "Đang tải bản ${rel.versionName}..."
            Diag.i("update", "cập nhật $name ($code) -> ${rel.versionName} (${rel.versionCode}), ${if (interactive) "khi mở app" else "khi engine rảnh"}")
            val apk = download(ctx, base, rel)
            _status.value = "Đang cài bản ${rel.versionName}..."
            install(ctx, apk, rel)
        } catch (e: Exception) {
            _status.value = "Cập nhật lỗi: ${e.message ?: e.javaClass.simpleName}"
            Diag.e("update", "cập nhật lỗi", e)
        } finally {
            lock.unlock()
        }
    }

    private suspend fun fetchRelease(base: String): Release? = withContext(Dispatchers.IO) {
        val req = Request.Builder().url("$base/app/latest.json").header("Cache-Control", "no-cache").build()
        http.newCall(req).execute().use { r ->
            if (r.code == 404) return@withContext null
            if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
            val j = JSONObject(r.body?.string().orEmpty())
            Release(
                versionCode = j.getLong("versionCode"),
                versionName = j.optString("versionName", "?"),
                size = j.optLong("size", -1),
                sha256 = j.getString("sha256").lowercase(),
            )
        }
    }

    private suspend fun download(ctx: Context, base: String, rel: Release): File = withContext(Dispatchers.IO) {
        val file = File(ctx.cacheDir, "update.apk")
        val md = MessageDigest.getInstance("SHA-256")
        val req = Request.Builder().url("$base/app/zerotts.apk").header("Cache-Control", "no-cache").build()
        http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("tải APK HTTP ${r.code}")
            val src = r.body?.byteStream() ?: throw IOException("APK rỗng")
            file.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = src.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                    out.write(buf, 0, n)
                }
            }
        }
        val sha = md.digest().joinToString("") { "%02x".format(it) }
        if (sha != rel.sha256 || (rel.size > 0 && file.length() != rel.size)) {
            file.delete()
            // Thường là đang phát hành dở (APK mới, latest.json cũ hoặc ngược lại).
            throw IOException("APK tải về không khớp sha256, thử lại sau")
        }
        file
    }

    private fun install(ctx: Context, apk: File, rel: Release) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= 31) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0, apk.length()).use { out ->
                    apk.inputStream().use { it.copyTo(out) }
                    session.fsync(out)
                }
                val intent = Intent(ctx, UpdateReceiver::class.java)
                    .setAction(UpdateReceiver.ACTION_STATUS)
                    .putExtra(UpdateReceiver.EXTRA_VERSION, rel.versionName)
                    .putExtra(UpdateReceiver.EXTRA_CODE, rel.versionCode)
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                    (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
                pendingCode = rel.versionCode
                sessionId = id
                session.commit(PendingIntent.getBroadcast(ctx, id, intent, flags).intentSender)
            }
        } catch (e: Exception) {
            installer.abandonSession(id)
            throw e
        } finally {
            apk.delete()
        }
    }

    internal fun onStatus(ctx: Context, intent: Intent) {
        val sid = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (sid != sessionId) {
            Diag.w("update", "bỏ qua kết quả của session lạ $sid (đang chờ $sessionId)")
            return
        }
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val version = intent.getStringExtra(UpdateReceiver.EXTRA_VERSION) ?: "?"
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_INTENT)) ?: return
                // Chỉ mở hộp thoại của trình cài hệ thống, và không chuyển quyền URI nào
                // theo intent: nó đến từ extra, không phải do app dựng.
                val target = confirm.resolveActivity(ctx.packageManager)?.packageName
                if (target == null || !isSystemPackage(ctx, target)) {
                    Diag.w("update", "bỏ qua intent xác nhận trỏ tới $target, không phải app hệ thống")
                    return
                }
                confirm.removeFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
                )
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                Diag.i("update", "máy yêu cầu xác nhận cài bản $version")
                if (foreground) {
                    _status.value = "Bấm Cài đặt để cập nhật lên $version."
                    try {
                        ctx.startActivity(confirm)
                        return
                    } catch (e: Exception) {
                        Diag.w("update", "không mở được hộp thoại cài: ${e.message}")
                    }
                }
                notify(ctx, version, confirm)
            }
            PackageInstaller.STATUS_SUCCESS -> {
                // Thường không tới được đây: cài xong là tiến trình cũ bị giết.
                _status.value = "Đã cập nhật lên $version."
            }
            else -> {
                val code = intent.getLongExtra(UpdateReceiver.EXTRA_CODE, -1L)
                if (code == pendingCode) pendingCode = -1L
                if (status == PackageInstaller.STATUS_FAILURE_ABORTED) declinedCode = code
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "mã $status"
                _status.value = if (status == PackageInstaller.STATUS_FAILURE_ABORTED) "Đã huỷ cập nhật $version."
                else "Cài bản $version lỗi: $msg"
                Diag.w("update", "cài bản $version: status=$status $msg")
            }
        }
    }

    private fun isSystemPackage(ctx: Context, pkg: String): Boolean = try {
        val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
        ai.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
    } catch (_: Exception) {
        false
    }

    private fun notify(ctx: Context, version: String, confirm: Intent) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Cập nhật app", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val pi = PendingIntent.getActivity(ctx, 0, confirm, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(
            NOTIF_ID,
            NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Có bản ZeroTTS mới: $version")
                .setContentText("Chạm để cài đặt.")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build(),
        )
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_STATUS -> Updater.onStatus(context, intent)
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                val (code, name) = Updater.installedVersion(context)
                Diag.i("update", "đã cập nhật xong, đang chạy $name ($code)")
                context.getSystemService(NotificationManager::class.java).cancel(3)
            }
        }
    }

    companion object {
        const val ACTION_STATUS = "com.zerotts.reader.UPDATE_STATUS"
        const val EXTRA_VERSION = "version"
        const val EXTRA_CODE = "versionCode"
    }
}
