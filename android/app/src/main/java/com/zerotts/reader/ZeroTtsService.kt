package com.zerotts.reader

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Đăng ký ZeroTTS làm engine TTS của hệ thống để vBook và mọi app khác dùng được
 * (Cài đặt > Chuyển văn bản thành giọng nói > Công cụ).
 *
 * Hệ thống đưa từng câu một và tự phát; app chỉ trả PCM. Chỗ nối giữa các câu do
 * trình phát của app gọi quyết định, nên ở đây chỉ làm được phần của mình: mỗi
 * đoạn trả về đã được cắt đuôi im lặng và vào/ra dần để không tự gây tiếng "bụp".
 * Tốc độ đọc (speechRate) của app gọi chưa được áp dụng.
 */
class ZeroTtsService : TextToSpeechService() {

    private companion object {
        const val RATE = 24_000
    }

    private val client = TtsClient(
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .build(),
    )
    private val decodeLock = Mutex()
    @Volatile private var current: Job? = null

    // ---- Ngôn ngữ và giọng ----

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        val l = lang?.lowercase().orEmpty()
        if (l != "vie" && l != "vi") return TextToSpeech.LANG_NOT_SUPPORTED
        val c = country?.uppercase().orEmpty()
        return if (c == "VNM" || c == "VN") TextToSpeech.LANG_COUNTRY_AVAILABLE else TextToSpeech.LANG_AVAILABLE
    }

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int =
        onIsLanguageAvailable(lang, country, variant)

    override fun onGetLanguage(): Array<String> = arrayOf("vie", "VNM", "")

    override fun onGetVoices(): List<Voice> = VOICES.map { (id, _) ->
        Voice(id, Locale("vi", "VN"), Voice.QUALITY_HIGH, Voice.LATENCY_NORMAL, true, emptySet())
    }

    override fun onIsValidVoiceName(name: String?): Int =
        if (VOICES.any { it.first == name }) TextToSpeech.SUCCESS else TextToSpeech.ERROR

    override fun onLoadVoice(name: String?): Int = onIsValidVoiceName(name)

    override fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?): String? =
        if (onIsLanguageAvailable(lang, country, variant) == TextToSpeech.LANG_NOT_SUPPORTED) null
        else TtsApp.instance.settings.current.voice

    // ---- Tổng hợp ----

    override fun onStop() {
        current?.cancel()
    }

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        val text = (request.charSequenceText ?: request.text)?.toString().orEmpty()
        val base = TtsApp.instance.settings.current
        val voice = request.voiceName?.takeIf { id -> VOICES.any { it.first == id } }
        val s = if (voice != null) base.copy(voice = voice) else base

        val t0 = System.currentTimeMillis()
        val startRc = callback.start(RATE, AudioFormat.ENCODING_PCM_16BIT, 1)
        Diag.i(
            "tts",
            "onSynthesizeText ${text.length} ký tự voice=${s.voice} lang=${request.language}-${request.country} " +
                "rate=${request.speechRate} pitch=${request.pitch} callbackStart=$startRc maxBuf=${callback.maxBufferSize}",
        )
        var bytesOut = 0L
        try {
            runBlocking {
                current = coroutineContext[Job]
                val segments = TextSegmenter.split(text, s.maxSegmentSec)
                for ((i, seg) in segments.withIndex()) {
                    val pcm = fetch(seg, s) ?: throw IllegalStateException("backend không trả audio cho đoạn $i")
                    val out = if (i < segments.size - 1) pcm + AudioShaper.silence(RATE, s.gapMs) else pcm
                    write(callback, out)
                    bytesOut += out.size * 2L
                }
            }
            val rc = callback.done()
            Diag.i("tts", "xong: ${bytesOut}B PCM (${bytesOut / 2 * 1000 / RATE}ms) trong ${System.currentTimeMillis() - t0}ms, done()=$rc")
        } catch (_: CancellationException) {
            Diag.i("tts", "bị dừng (onStop) sau ${System.currentTimeMillis() - t0}ms, đã gửi ${bytesOut}B")
        } catch (e: Exception) {
            Diag.e("tts", "tổng hợp lỗi, gọi callback.error()", e)
            callback.error()
        } finally {
            current = null
        }
    }

    private suspend fun fetch(text: String, s: TtsSettings): ShortArray? {
        repeat(2) {
            try {
                val result = client.synthesize(s.baseUrl, text, s)
                val pcm = decodeLock.withLock { Mp3Decoder.decode(result.mp3) }
                val peak = pcm.samples.maxOfOrNull { kotlin.math.abs(it.toInt()) } ?: 0
                Diag.i("tts", "giải mã ${result.mp3.size}B -> ${pcm.samples.size} mẫu @${pcm.sampleRate}Hz peak=$peak")
                if (peak < 200) Diag.e("tts", "audio backend trả về gần như im lặng (peak=$peak)")
                var samples = AudioShaper.resample(pcm.samples, pcm.sampleRate, RATE)
                samples = AudioShaper.trimTrailingSilence(samples, RATE)
                AudioShaper.fadeEdges(samples, RATE)
                return samples
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diag.e("tts", "lấy audio lỗi", e)
                delay(600)
            }
        }
        return null
    }

    private fun write(callback: SynthesisCallback, samples: ShortArray) {
        val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            .also { it.asShortBuffer().put(samples) }.array()
        val max = callback.maxBufferSize
        var off = 0
        while (off < bytes.size) {
            val n = minOf(max, bytes.size - off)
            val rc = callback.audioAvailable(bytes, off, n)
            if (rc != TextToSpeech.SUCCESS) {
                Diag.w("tts", "audioAvailable trả $rc ở byte $off/${bytes.size}, coi như hệ thống đã dừng")
                throw CancellationException("hệ thống đã dừng")
            }
            off += n
        }
    }
}
