package com.zerotts.reader

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private var sharedText by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        consumeShare(intent)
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
                Root(sharedText = sharedText, onSharedConsumed = { sharedText = null })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        consumeShare(intent)
    }

    private fun consumeShare(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
        }
    }
}

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme(),
        content = content,
    )
}

private fun startReading(context: Context, text: String, from: Int = 0) {
    val app = TtsApp.instance
    app.engine.play(text, app.settings.current, from)
    ContextCompat.startForegroundService(
        context,
        Intent(context, PlaybackService::class.java).setAction(PlaybackService.ACTION_START),
    )
}

@Composable
fun Root(sharedText: String?, onSharedConsumed: () -> Unit) {
    val app = TtsApp.instance
    var tab by rememberSaveable { mutableStateOf(0) }
    var text by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(sharedText) {
        if (!sharedText.isNullOrEmpty()) {
            text = sharedText
            tab = 0
            onSharedConsumed()
        }
    }

    Scaffold(
        bottomBar = {
            NavigationBar {
                NavigationBarItem(selected = tab == 0, onClick = { tab = 0 }, icon = {}, label = { Text("Đọc") })
                NavigationBarItem(selected = tab == 1, onClick = { tab = 1 }, icon = {}, label = { Text("Cài đặt") })
            }
        },
    ) { inner ->
        Box(Modifier.padding(inner).fillMaxSize()) {
            if (tab == 0) {
                ReaderScreen(text = text, onTextChange = { text = it })
            } else {
                SettingsScreen(store = app.settings)
            }
        }
    }
}

// ───────────────────────────── Màn hình đọc ─────────────────────────────

@Composable
fun ReaderScreen(text: String, onTextChange: (String) -> Unit) {
    val engine = TtsApp.instance.engine
    val state by engine.state.collectAsState()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    val active = state.phase == Phase.PLAYING || state.phase == Phase.PAUSED

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        if (!active) {
            OutlinedTextField(
                value = text,
                onValueChange = onTextChange,
                label = { Text("Văn bản cần đọc") },
                placeholder = { Text("Dán hoặc gõ chương truyện vào đây") },
                modifier = Modifier.fillMaxWidth().weight(1f),
            )
            Spacer(Modifier.height(8.dp))
            if (state.message.isNotEmpty()) {
                Text(
                    state.message,
                    color = if (state.phase == Phase.ERROR) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(8.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { clipboard.getText()?.text?.let(onTextChange) },
                    modifier = Modifier.weight(1f),
                ) { Text("Dán") }
                OutlinedButton(
                    onClick = { onTextChange("") },
                    enabled = text.isNotEmpty(),
                    modifier = Modifier.weight(1f),
                ) { Text("Xoá") }
                Button(
                    onClick = { startReading(context, text) },
                    enabled = text.isNotBlank(),
                    modifier = Modifier.weight(2f),
                ) { Text("Đọc") }
            }
        } else {
            StatusLine(state)
            Spacer(Modifier.height(8.dp))

            val listState = rememberLazyListState()
            LaunchedEffect(state.current) {
                if (state.current in state.segments.indices) {
                    listState.animateScrollToItem(maxOf(0, state.current - 1))
                }
            }
            LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth()) {
                itemsIndexed(state.segments) { i, seg ->
                    val isCurrent = i == state.current
                    val failed = i in state.failed
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .background(
                                if (isCurrent) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
                            )
                            .clickable { engine.jumpTo(i) }
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                    ) {
                        Text(
                            seg,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (failed) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurface,
                        )
                        if (failed) {
                            Text(
                                "Câu này lỗi, đã bỏ qua",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    HorizontalDivider()
                }
            }

            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                FilledTonalButton(onClick = { engine.previous() }, modifier = Modifier.weight(1f)) { Text("Trước") }
                Button(onClick = { engine.togglePause() }, modifier = Modifier.weight(1.5f)) {
                    Text(if (state.phase == Phase.PAUSED) "Tiếp tục" else "Tạm dừng")
                }
                FilledTonalButton(onClick = { engine.next() }, modifier = Modifier.weight(1f)) { Text("Tiếp") }
                OutlinedButton(onClick = { engine.stop() }, modifier = Modifier.weight(1f)) { Text("Dừng") }
            }
        }
    }
}

@Composable
private fun StatusLine(state: PlayerUiState) {
    val total = state.segments.size
    val head = buildString {
        append("Câu ${(state.current + 1).coerceAtLeast(1)}/$total")
        if (state.phase == Phase.PAUSED) append(" · tạm dừng")
        else if (state.buffering) append(" · đang đệm, chờ backend...")
    }
    Column {
        Text(head, style = MaterialTheme.typography.titleSmall)
        state.lastRtf?.let { rtf ->
            val slow = rtf >= 1.0f
            Text(
                "RTF backend gần nhất: ${"%.2f".format(rtf)}×" +
                    if (slow) " — chậm hơn thời gian thực, dễ bị ngắt. Tăng \"Đệm trước\" trong Cài đặt." else "",
                style = MaterialTheme.typography.bodySmall,
                color = if (slow) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (state.message.isNotEmpty()) {
            Text(
                state.message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ───────────────────────────── Màn hình cài đặt ─────────────────────────────

@Composable
fun SettingsScreen(store: SettingsStore) {
    val s by store.flow.collectAsState()
    val engine = TtsApp.instance.engine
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
                scope.launch { pingResult = engine.checkServer(s.baseUrl) }
            }) { Text("Kiểm tra kết nối") }
            Spacer(Modifier.padding(horizontal = 6.dp))
            Text(pingResult, style = MaterialTheme.typography.bodySmall)
        }

        SectionTitle("Giọng đọc")
        VoicePicker(selected = s.voice) { v -> store.update { it.copy(voice = v) } }
        Text(
            "Dùng trong vBook hoặc app khác: Cài đặt Android > Chuyển văn bản thành giọng nói > " +
                "Công cụ > chọn ZeroTTS. Giọng và các cài đặt dưới đây áp dụng cho cả cách đó.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )

        SectionTitle("Cài đặt nâng cao của backend")
        Text(
            "Áp dụng từ lần bấm Đọc hoặc nhảy câu kế tiếp.",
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

        SectionTitle("Phát liền mạch (chỉ có trong app)")

        SettingSlider(
            "Tốc độ đọc",
            "Đổi tốc độ ngay trong app, giữ nguyên cao độ giọng. Không tốn thêm tài nguyên backend.",
            s.speed, 0.7f..1.8f, 0.05f, TtsSettings.DEF_SPEED, { "%.2f×".format(it) },
        ) { v -> store.update { it.copy(speed = v) } }

        SettingSlider(
            "Đệm trước",
            "Số giây audio phải sẵn sàng trước khi bắt đầu phát. Cao hơn thì ít bị ngắt giữa chừng nhưng chờ lâu hơn lúc đầu. Backend chậm (RTF gần 1) thì tăng lên.",
            s.preBufferSec, 0f..15f, 0.5f, TtsSettings.DEF_PREBUFFER, { "%.1f giây".format(it) },
        ) { v -> store.update { it.copy(preBufferSec = v) } }

        SettingSlider(
            "Tổng hợp trước song song",
            "Số câu gửi lên backend cùng lúc. Đặt vượt số worker của backend (ZEROTTS_CONCURRENCY) chỉ làm hàng đợi dài thêm.",
            s.prefetch.toFloat(), 1f..6f, 1f, TtsSettings.DEF_PREFETCH.toFloat(), { it.roundToInt().toString() },
        ) { v -> store.update { it.copy(prefetch = v.roundToInt()) } }

        SettingSlider(
            "Khoảng lặng giữa câu",
            "Im lặng chèn giữa hai câu liền nhau.",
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
