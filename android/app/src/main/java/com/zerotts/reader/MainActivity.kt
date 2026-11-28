package com.zerotts.reader

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.net.Uri
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            AppTheme {
                val permission = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission(),
                ) { }
                LaunchedEffect(Unit) {
                    if (Build.VERSION.SDK_INT >= 33 &&
                        ContextCompat.checkSelfPermission(
                            this@MainActivity, Manifest.permission.POST_NOTIFICATIONS,
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                Root()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Updater.foreground = true
        Updater.checkNow(this)
    }

    override fun onPause() {
        Updater.foreground = false
        super.onPause()
    }
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(),
        content = content,
    )
}

@Composable
fun Root() {
    val app = TtsApp.instance
    var tab by rememberSaveable { mutableStateOf(0) }

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(selected = tab == 0, onClick = { tab = 0 }, icon = {}, label = { Text("Engine") })
                NavigationBarItem(selected = tab == 1, onClick = { tab = 1 }, icon = {}, label = { Text("Cài đặt") })
            }
        },
    ) { inner ->
        Box(Modifier.padding(inner).fillMaxSize()) {
            if (tab == 0) EngineScreen(store = app.settings) else SettingsScreen(store = app.settings)
        }
    }
}

private val pingClient by lazy {
    TtsClient(
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build(),
    )
}

private suspend fun checkServer(base: String): String = try {
    pingClient.ping(base)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    "Không kết nối được: ${e.javaClass.simpleName} ${e.message ?: ""}"
}

// ───────────────────────────── Màn hình engine ─────────────────────────────

private const val PREVIEW_TEXT = "Xin chào. Đây là giọng đọc ZeroTTS, đang được phát trực tiếp từ máy chủ."

/**
 * App chủ yếu chạy như engine TTS cho app đọc truyện khác, nên màn chính chỉ để
 * kiểm tra engine đã được chọn chưa, chọn giọng và nghe thử qua ĐÚNG đường mà
 * vBook dùng (TextToSpeech của hệ thống -> ZeroTtsService -> /stream).
 */
@Composable
fun EngineScreen(store: SettingsStore) {
    val s by store.flow.collectAsState()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var ttsReady by remember { mutableStateOf(false) }
    var previewMsg by remember { mutableStateOf("") }
    var engine by remember { mutableStateOf<String?>(null) }
    val tts = remember {
        // Gắn thẳng vào engine của app này, không qua engine mặc định: nghe thử phải
        // đi đúng ZeroTtsService dù người dùng chưa chọn nó.
        lateinit var t: TextToSpeech
        t = TextToSpeech(context.applicationContext, { status ->
            ttsReady = status == TextToSpeech.SUCCESS
            if (ttsReady) {
                t.language = Locale("vi", "VN")
                engine = t.defaultEngine
            } else {
                previewMsg = "Không khởi động được engine ZeroTTS."
            }
        }, context.packageName)
        t
    }
    DisposableEffect(tts) { onDispose { tts.shutdown() } }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        // Quay lại từ màn cài đặt TTS của Android thì đọc lại engine mặc định.
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME && ttsReady) engine = tts.defaultEngine
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    val isDefault = engine == context.packageName

    var pingResult by remember { mutableStateOf("") }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
        SectionTitle("Engine của hệ thống")
        if (engine != null) Text(
            if (isDefault) "ZeroTTS đang là engine mặc định. vBook và các app đọc truyện khác sẽ đọc bằng ZeroTTS."
            else "ZeroTTS chưa là engine mặc định" + (engine?.let { " (đang dùng $it)" } ?: "") +
                ". Vào Cài đặt > Chuyển văn bản thành giọng nói > Công cụ ưu tiên, chọn ZeroTTS.",
            style = MaterialTheme.typography.bodyMedium,
            color = if (isDefault) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
        )
        OutlinedButton(
            onClick = {
                try {
                    context.startActivity(Intent("com.android.settings.TTS_SETTINGS"))
                } catch (_: Exception) {
                    context.startActivity(Intent(android.provider.Settings.ACTION_SETTINGS))
                }
            },
            modifier = Modifier.padding(top = 4.dp),
        ) { Text("Mở cài đặt giọng nói của Android") }

        SectionTitle("Máy chủ")
        Text(s.baseUrl, style = MaterialTheme.typography.bodyMedium)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = {
                pingResult = "Đang kiểm tra..."
                scope.launch { pingResult = checkServer(s.baseUrl) }
            }) { Text("Kiểm tra kết nối") }
            Spacer(Modifier.padding(horizontal = 6.dp))
            Text(pingResult, style = MaterialTheme.typography.bodySmall)
        }

        SectionTitle("Giọng đọc")
        VoicePicker(selected = s.voice) { v -> store.update { it.copy(voice = v) } }
        Text(
            "Áp dụng cho mọi app gọi ZeroTTS, trừ khi app đó tự chọn giọng.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )

        SectionTitle("Nghe thử")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(
                enabled = ttsReady,
                onClick = {
                    val t0 = System.currentTimeMillis()
                    previewMsg = "Đang gọi máy chủ..."
                    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(id: String?) {
                            previewMsg = "Bắt đầu phát sau ${System.currentTimeMillis() - t0} ms."
                        }

                        override fun onDone(id: String?) {}

                        @Deprecated("Deprecated in Java")
                        override fun onError(id: String?) {
                            previewMsg = "Lỗi khi đọc thử. Kiểm tra địa chỉ máy chủ trong Cài đặt."
                        }

                        override fun onError(id: String?, code: Int) {
                            previewMsg = "Lỗi khi đọc thử (mã $code). Kiểm tra địa chỉ máy chủ trong Cài đặt."
                        }
                    })
                    tts.speak(PREVIEW_TEXT, TextToSpeech.QUEUE_FLUSH, null, "preview")
                },
            ) { Text("Nghe thử") }
            Spacer(Modifier.padding(horizontal = 4.dp))
            TextButton(onClick = { tts.stop() }, enabled = ttsReady) { Text("Dừng") }
        }
        if (previewMsg.isNotEmpty()) {
            Text(previewMsg, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }

        BatteryOptimizationRow()

        UpdateSection()
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun UpdateSection() {
    val context = LocalContext.current
    val status by Updater.status.collectAsState()
    val (code, name) = remember { Updater.installedVersion(context) }
    var canInstall by remember { mutableStateOf(Updater.canInstall(context)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        canInstall = Updater.canInstall(context)
        if (canInstall) Updater.checkNow(context)
    }

    SectionTitle("Cập nhật")
    Text(
        "Phiên bản $name ($code). App tự kiểm tra bản mới trên máy chủ khi mở app và khi ngừng đọc 90 giây.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodyMedium)
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (!canInstall) {
            OutlinedButton(onClick = {
                launcher.launch(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}"),
                    ),
                )
            }) { Text("Cho phép tự cập nhật") }
            Spacer(Modifier.padding(horizontal = 4.dp))
        }
        TextButton(onClick = { Updater.checkNow(context, force = true) }) { Text("Kiểm tra ngay") }
    }
}

// ───────────────────────────── Màn hình cài đặt ─────────────────────────────

@Composable
fun SettingsScreen(store: SettingsStore) {
    val s by store.flow.collectAsState()
    val scope = rememberCoroutineScope()
    var pingResult by remember { mutableStateOf("") }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
    ) {
        SectionTitle("Máy chủ")
        OutlinedTextField(
            value = s.baseUrl,
            onValueChange = { v -> store.update { it.copy(baseUrl = v) } },
            label = { Text("Địa chỉ backend") },
            supportingText = { Text("Ví dụ http://192.168.1.10:7860 (máy chạy docker compose, cùng mạng Wi-Fi)") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = {
                pingResult = "Đang kiểm tra..."
                scope.launch { pingResult = checkServer(s.baseUrl) }
            }) { Text("Kiểm tra kết nối") }
            Spacer(Modifier.padding(horizontal = 6.dp))
            Text(pingResult, style = MaterialTheme.typography.bodySmall)
        }

        SectionTitle("Cài đặt nâng cao của backend")
        Text(
            "Áp dụng từ câu kế tiếp mà app đọc truyện gửi sang.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SettingSlider(
            "CFG scale (bám giọng)",
            "1.0 là tắt. Cao hơn thì bám giọng gốc hơn nhưng tốn thêm CPU backend và dễ méo tiếng. Nghe truyện nên để 1.0.",
            s.cfgScale, 1f..4f, 0.1f, TtsSettings.DEF_CFG, { "%.1f".format(it) },
        ) { v -> store.update { it.copy(cfgScale = v) } }

        SettingSlider(
            "Temperature",
            "Thấp: giọng đều, ổn định. Cao: ngữ điệu sinh động hơn nhưng dễ nuốt hoặc sai chữ. Nên 0.7–0.8.",
            s.temperature, 0.1f..1.5f, 0.05f, TtsSettings.DEF_TEMPERATURE, { "%.2f".format(it) },
        ) { v -> store.update { it.copy(temperature = v) } }

        SettingSlider(
            "Top-k",
            "Mỗi bước chỉ chọn trong k phương án âm thanh khả dĩ nhất. Nhỏ: an toàn nhưng đơn điệu. Nên giữ 25.",
            s.topK.toFloat(), 1f..200f, 1f, TtsSettings.DEF_TOP_K.toFloat(), { it.roundToInt().toString() },
        ) { v -> store.update { it.copy(topK = v.roundToInt()) } }

        SettingSlider(
            "Top-p",
            "Lọc thêm theo tổng xác suất tích luỹ, áp sau Top-k. Thấp quá thì câu nghe cứng. Nên giữ 0.95.",
            s.topP, 0.1f..1f, 0.01f, TtsSettings.DEF_TOP_P, { "%.2f".format(it) },
        ) { v -> store.update { it.copy(topP = v) } }

        SettingSlider(
            "Repetition penalty",
            "Phạt việc lặp lại mã âm thanh. 1.2 là mức đã benchmark; 1.0 làm tăng lỗi và thêm khoảng lặng chết.",
            s.repetitionPenalty, 1f..2f, 0.05f, TtsSettings.DEF_REPETITION, { "%.2f".format(it) },
        ) { v -> store.update { it.copy(repetitionPenalty = v) } }

        SettingSlider(
            "Tail frames after stop",
            "Số khung giữ lại sau tín hiệu dừng của model, mỗi khung 0,08 giây, để khỏi cụt đuôi từ. Nên 1.",
            s.tailFrames.toFloat(), 0f..4f, 1f, TtsSettings.DEF_TAIL.toFloat(), { it.roundToInt().toString() },
        ) { v -> store.update { it.copy(tailFrames = v.roundToInt()) } }

        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
            Checkbox(
                checked = s.normalizeNumbers,
                onCheckedChange = { v -> store.update { it.copy(normalizeNumbers = v) } },
            )
            Column {
                Text("Đọc số, ngày giờ, viết tắt thành chữ", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Ví dụ 15h30, 1.250.000, 25%, TP.HCM. Tắt thì model nhận chữ số thô. Nên bật.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SettingSlider(
            "Độ dài tối đa mỗi đoạn",
            "Ngắn: ngắt nghỉ nhiều hơn, tiếng đầu ra sớm. Dài: liền mạch hơn. 15 giây tương đương khoảng 225 chữ.",
            s.maxSegmentSec.toFloat(), 5f..25f, 1f, TtsSettings.DEF_MAX_SEG.toFloat(),
            { "${it.roundToInt()} giây" },
        ) { v -> store.update { it.copy(maxSegmentSec = v.roundToInt()) } }

        SectionTitle("Engine")

        SettingSlider(
            "Khoảng lặng giữa câu",
            "Im lặng chèn giữa hai đoạn khi một câu dài bị engine chia nhỏ. Chỗ nối giữa hai câu do app đọc truyện quyết định.",
            s.gapMs.toFloat(), 0f..600f, 10f, TtsSettings.DEF_GAP.toFloat(), { "${it.roundToInt()} ms" },
        ) { v -> store.update { it.copy(gapMs = v.roundToInt()) } }

        SectionTitle("Chẩn đoán lỗi")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(
                checked = s.diagAuto,
                onCheckedChange = { v ->
                    Diag.autoSend = v
                    store.update { it.copy(diagAuto = v) }
                },
            )
            Column {
                Text("Tự gửi log về backend", style = MaterialTheme.typography.titleSmall)
                Text(
                    "Gửi thông tin kỹ thuật (thời gian, kích thước audio, trạng thái player, lỗi) tới " +
                        "địa chỉ backend ở trên. Không gửi nội dung văn bản đang đọc, chỉ độ dài.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        var diagResult by remember { mutableStateOf("") }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = {
                diagResult = "Đang gửi..."
                scope.launch {
                    Diag.audioSnapshot(TtsApp.instance)
                    diagResult = Diag.flush(s.baseUrl, note = "người dùng bấm Gửi log ngay")
                }
            }) { Text("Gửi log ngay") }
            Spacer(Modifier.padding(horizontal = 6.dp))
            Text(diagResult, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        }

        Spacer(Modifier.height(8.dp))
        TextButton(onClick = {
            store.update { TtsSettings(baseUrl = it.baseUrl, voice = it.voice, diagAuto = it.diagAuto) }
        }) { Text("Khôi phục mặc định cho tất cả cài đặt trên") }
        Spacer(Modifier.height(24.dp))
    }
}

/**
 * Khi vBook đọc bằng ZeroTTS lúc tắt màn hình, Android có thể chặn mở foreground
 * service từ nền (EngineKeepAliveService). Bỏ tối ưu pin là ngoại lệ chính thức;
 * HyperOS còn có mục "Tiết kiệm pin" riêng nằm trong trang thông tin app.
 */
@Composable
private fun BatteryOptimizationRow() {
    val context = LocalContext.current
    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    var exempt by remember { mutableStateOf(pm.isIgnoringBatteryOptimizations(context.packageName)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        exempt = pm.isIgnoringBatteryOptimizations(context.packageName)
    }
    Text(
        if (exempt) "Tối ưu pin: đã tắt cho ZeroTTS."
        else "Tối ưu pin đang bật: khi app khác đọc lúc tắt màn hình, máy có thể đóng băng ZeroTTS giữa chừng.",
        style = MaterialTheme.typography.bodySmall,
        color = if (exempt) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(top = 8.dp),
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (!exempt) {
            OutlinedButton(onClick = {
                val req = Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:${context.packageName}"),
                )
                try {
                    launcher.launch(req)
                } catch (_: Exception) {
                    launcher.launch(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }) { Text("Tắt tối ưu pin") }
            Spacer(Modifier.padding(horizontal = 4.dp))
        }
        TextButton(onClick = {
            launcher.launch(
                Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:${context.packageName}"),
                ),
            )
        }) { Text("Mở cài đặt app") }
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
    )
}

@Composable
private fun VoicePicker(selected: String, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val label = VOICES.firstOrNull { it.first == selected }?.second ?: selected
    Box {
        OutlinedButton(onClick = { open = true }) { Text("Giọng: $label") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            VOICES.forEach { (id, name) ->
                DropdownMenuItem(
                    text = { Text(name) },
                    onClick = {
                        onSelect(id)
                        open = false
                    },
                )
            }
        }
    }
}

@Composable
private fun SettingSlider(
    title: String,
    hint: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    step: Float,
    default: Float,
    format: (Float) -> String,
    onChange: (Float) -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text(format(value), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
            TextButton(onClick = { onChange(default) }, enabled = abs(value - default) > 1e-4f) {
                Text("Mặc định")
            }
        }
        Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val steps = (((range.endInclusive - range.start) / step).roundToInt() - 1).coerceAtLeast(0)
        Slider(
            value = value.coerceIn(range),
            onValueChange = { onChange((it * 1000f).roundToInt() / 1000f) },
            valueRange = range,
            steps = steps,
        )
    }
}
