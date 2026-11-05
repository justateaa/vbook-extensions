package com.zerotts.reader

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Mọi tham số đều khớp tên và khoảng giá trị của Gradio UI backend
 * (backend/app.py), cộng thêm vài tham số riêng của app để phát liền mạch.
 */
data class TtsSettings(
    val baseUrl: String = "http://192.168.1.10:7860",
    val voice: String = "maichi",

    // --- Advanced settings của backend ---
    val cfgScale: Float = DEF_CFG,
    val temperature: Float = DEF_TEMPERATURE,
    val topK: Int = DEF_TOP_K,
    val topP: Float = DEF_TOP_P,
    val repetitionPenalty: Float = DEF_REPETITION,
    val tailFrames: Int = DEF_TAIL,
    val normalizeNumbers: Boolean = true,
    val maxSegmentSec: Int = DEF_MAX_SEG,

    // --- Riêng của app ---
    val speed: Float = DEF_SPEED,
    val prefetch: Int = DEF_PREFETCH,
    val preBufferSec: Float = DEF_PREBUFFER,
    val gapMs: Int = DEF_GAP,
    val diagAuto: Boolean = true,
) {
    companion object {
        const val DEF_CFG = 1.0f
        const val DEF_TEMPERATURE = 0.8f
        const val DEF_TOP_K = 25
        const val DEF_TOP_P = 0.95f
        const val DEF_REPETITION = 1.2f
        const val DEF_TAIL = 1
        const val DEF_MAX_SEG = 15
        const val DEF_SPEED = 1.0f
        const val DEF_PREFETCH = 3
        const val DEF_PREBUFFER = 3.0f
        const val DEF_GAP = 150
    }
}

/** 8 giọng dựng sẵn của backend: id gửi đi, nhãn hiển thị. */
val VOICES: List<Pair<String, String>> = listOf(
    "maichi" to "Mai Chi",
    "baotrang" to "Bảo Trang",
    "hamy" to "Hà My",
    "kimoanh" to "Kim Oanh",
    "giahuy" to "Gia Huy",
    "huuduc" to "Hữu Đức",
    "quangminh" to "Quang Minh",
    "tiendat" to "Tiến Đạt",
)

class SettingsStore(context: Context) {
    private val sp = context.getSharedPreferences("zerotts", Context.MODE_PRIVATE)
    private val _flow = MutableStateFlow(load())
    val flow: StateFlow<TtsSettings> = _flow.asStateFlow()

    val current: TtsSettings get() = _flow.value

    fun update(change: (TtsSettings) -> TtsSettings) {
        val next = change(_flow.value)
        _flow.value = next
        save(next)
    }

    private fun load(): TtsSettings {
        val d = TtsSettings()
        return TtsSettings(
            baseUrl = sp.getString("baseUrl", d.baseUrl) ?: d.baseUrl,
            voice = sp.getString("voice", d.voice) ?: d.voice,
            cfgScale = sp.getFloat("cfgScale", d.cfgScale),
            temperature = sp.getFloat("temperature", d.temperature),
            topK = sp.getInt("topK", d.topK),
            topP = sp.getFloat("topP", d.topP),
            repetitionPenalty = sp.getFloat("repetitionPenalty", d.repetitionPenalty),
            tailFrames = sp.getInt("tailFrames", d.tailFrames),
            normalizeNumbers = sp.getBoolean("normalizeNumbers", d.normalizeNumbers),
            maxSegmentSec = sp.getInt("maxSegmentSec", d.maxSegmentSec),
            speed = sp.getFloat("speed", d.speed),
            prefetch = sp.getInt("prefetch", d.prefetch),
            preBufferSec = sp.getFloat("preBufferSec", d.preBufferSec),
            gapMs = sp.getInt("gapMs", d.gapMs),
            diagAuto = sp.getBoolean("diagAuto", d.diagAuto),
        )
    }

    private fun save(s: TtsSettings) {
        sp.edit()
            .putString("baseUrl", s.baseUrl)
            .putString("voice", s.voice)
            .putFloat("cfgScale", s.cfgScale)
            .putFloat("temperature", s.temperature)
            .putInt("topK", s.topK)
            .putFloat("topP", s.topP)
            .putFloat("repetitionPenalty", s.repetitionPenalty)
            .putInt("tailFrames", s.tailFrames)
            .putBoolean("normalizeNumbers", s.normalizeNumbers)
            .putInt("maxSegmentSec", s.maxSegmentSec)
            .putFloat("speed", s.speed)
            .putInt("prefetch", s.prefetch)
            .putFloat("preBufferSec", s.preBufferSec)
            .putInt("gapMs", s.gapMs)
            .putBoolean("diagAuto", s.diagAuto)
            .apply()
    }
}
