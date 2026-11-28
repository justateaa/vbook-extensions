package com.zerotts.reader

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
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
        /** 8s * 15 ký tự = 120 ký tự mỗi đoạn, render ~3-4s ở RTF ~0,65. */
        const val SYSTEM_SEGMENT_SEC = 8
        /** Im lặng sau đoạn cuối mỗi lần gọi; phát chồng lúc câu kế đang tổng hợp. */
        const val END_PAD_MS = 200
        /** Câu chỉ có "..." (cạn lời, lặng thinh): không có chữ để đọc, nhưng phải ngừng. */
        const val ELLIPSIS_ONLY_MS = 900
        /** Phần đuôi chưa ghi, đủ để cắt im lặng cuối đoạn (model để lại ~80-100ms). */
        const val HOLD = RATE * 150 / 1000
        /** Đệm trước lần ghi đầu của mỗi lần gọi, đổi ~0,3s độ trễ lấy độ mượt. */
        const val PREBUFFER = RATE * 400 / 1000
    }

    private val client = TtsClient(
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .build(),
    )
    private val decodeLock = Mutex()
    @Volatile private var current: Job? = null
    /** Hạ xuống false khi gặp backend cũ; thử lại khi service khởi động lại. */
    @Volatile private var streamSupported = true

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

    // Không tắt keep-alive ở đây: vBook gọi onStop mỗi lần bỏ qua câu, chuyển chương.
    override fun onStop() {
        current?.cancel()
    }

    override fun onDestroy() {
        EngineKeepAliveService.release()
        super.onDestroy()
    }

    override fun onSynthesizeText(request: SynthesisRequest, callback: SynthesisCallback) {
        val text = (request.charSequenceText ?: request.text)?.toString().orEmpty()
        val base = TtsApp.instance.settings.current
        val voice = request.voiceName?.takeIf { id -> VOICES.any { it.first == id } }
        val s = if (voice != null) base.copy(voice = voice) else base

        // Giữ tiến trình khỏi bị HyperOS đóng băng trong lúc chờ backend (xem EngineKeepAliveService).
        EngineKeepAliveService.touch(this)
        val t0 = System.currentTimeMillis()
        val startRc = callback.start(RATE, AudioFormat.ENCODING_PCM_16BIT, 1)
        Diag.i(
            "tts",
            "onSynthesizeText ${text.length} ký tự voice=${s.voice} lang=${request.language}-${request.country} " +
                "rate=${request.speechRate} pitch=${request.pitch} callbackStart=$startRc maxBuf=${callback.maxBufferSize}",
        )
        var bytesOut = 0L
        var firstAudioMs = -1L
        try {
            runBlocking {
                current = coroutineContext[Job]
                val segments = TextSegmenter.split(text, minOf(s.maxSegmentSec, SYSTEM_SEGMENT_SEC))
                // Trước đây câu như `“...”` cho 0 đoạn và trả về ngay: người nghe không thấy
                // chỗ lặng nào, câu sau đọc dính vào câu trước.
                if (segments.isEmpty() && (text.contains("...") || text.contains('…'))) {
                    bytesOut += write(callback, AudioShaper.silence(RATE, ELLIPSIS_ONLY_MS))
                }
                // Producer stream TỪNG đoạn một, nối tiếp, vào channel; luồng này ghi ra
                // callback. audioAvailable() chặn theo tốc độ phát, còn producer chạy theo
                // tốc độ render (RTF ~0,7), nên nó tự đi trước mà không tranh CPU backend
                // với chính đoạn đang phát như khi gửi song song nhiều đoạn.
                // write()/done() ở lại luồng tổng hợp vì SynthesisCallback không an toàn đa luồng.
                val events = Channel<Ev>(Channel.UNLIMITED)
                launch(Dispatchers.IO) {
                    try {
                        for ((i, seg) in segments.withIndex()) produce(i, seg, s, events)
                        events.close()
                    } catch (e: Throwable) {
                        events.close(e)
                    }
                }
                // Chưa ghi: chỉ giữ lại [HOLD_MS] cuối để cắt đuôi im lặng và ra dần khi
                // biết đoạn đã hết. Trước đây giữ nguyên mẩu cuối, mà mẩu dài tới 16 khung
                // (1,28s), nên player luôn thiếu đúng phần đệm cần nhất -> vấp khi RTF ~1.
                var tail = ShortArray(0)
                var segStart = true
                var started = false
                for (ev in events) {
                    when (ev) {
                        is Ev.Chunk -> {
                            if (segStart) {
                                AudioShaper.fadeEdges(ev.samples, RATE, outMs = 0)
                                segStart = false
                            }
                            tail += ev.samples
                            // Lần ghi đầu chờ đủ PREBUFFER_MS: model ra mẩu đầu rất sớm nhưng
                            // nhịp các mẩu kế còn sát tốc độ phát, chút đệm này hấp thụ dao động.
                            val keep = HOLD
                            val need = keep + if (started) 0 else PREBUFFER
                            if (tail.size > need) {
                                if (!started) {
                                    started = true
                                    firstAudioMs = System.currentTimeMillis() - t0
                                }
                                bytesOut += write(callback, tail.copyOfRange(0, tail.size - keep))
                                tail = tail.copyOfRange(tail.size - keep, tail.size)
                            }
                        }
                        is Ev.End -> {
                            if (tail.isNotEmpty()) {
                                val last = AudioShaper.trimTrailingSilence(tail, RATE)
                                AudioShaper.fadeEdges(last, RATE, inMs = 0)
                                if (!started) {
                                    started = true
                                    firstAudioMs = System.currentTimeMillis() - t0
                                }
                                bytesOut += write(callback, last)
                            }
                            tail = ShortArray(0)
                            segStart = true
                            // Đoạn cuối cũng có đuôi im lặng: nếu hệ thống/app gọi cắt phần cuối
                            // lúc kết thúc phát thì nó ăn vào im lặng chứ không ăn vào chữ cuối.
                            // Hết câu thì nghỉ theo dấu câu. vBook gửi từng câu, nên đây chính là
                            // khoảng ngừng giữa hai câu.
                            val sentencePause = TextSegmenter.sentencePauseMs(segments[ev.index])
                            val pad = if (ev.index < segments.size - 1) {
                                sentencePause ?: s.gapMs
                            } else {
                                maxOf(END_PAD_MS, sentencePause ?: 0)
                            }
                            bytesOut += write(callback, AudioShaper.silence(RATE, pad))
                        }
                    }
                }
            }
            val rc = callback.done()
            Diag.i("tts", "xong: ${bytesOut}B PCM (${bytesOut / 2 * 1000 / RATE}ms), tiếng đầu sau ${firstAudioMs}ms, tổng ${System.currentTimeMillis() - t0}ms, done()=$rc")
        } catch (_: CancellationException) {
            Diag.i("tts", "bị dừng (onStop) sau ${System.currentTimeMillis() - t0}ms, đã gửi ${bytesOut}B")
        } catch (e: Exception) {
            Diag.e("tts", "tổng hợp lỗi, gọi callback.error()", e)
            callback.error()
        } finally {
            current = null
            // Đếm thời gian rảnh từ lúc câu này xong, không phải từ lúc nó bắt đầu.
            EngineKeepAliveService.touch(this)
        }
    }

    private sealed class Ev {
        class Chunk(val samples: ShortArray) : Ev()
        class End(val index: Int) : Ev()
    }

    /**
     * Stream một đoạn vào [out], kết thúc bằng [Ev.End]. Lỗi trước khi có mẩu
     * nào thì thử lại một lần; lỗi giữa chừng thì không thử lại (sẽ đọc lặp phần
     * đã phát), chỉ kết thúc đoạn sớm. Backend cũ không có /stream thì tải cả file.
     */
    private suspend fun produce(index: Int, text: String, s: TtsSettings, out: Channel<Ev>) {
        var lastError: Exception? = null
        repeat(2) { attempt ->
            var sent = 0L
            try {
                if (streamSupported) {
                    val t0 = System.currentTimeMillis()
                    var firstMs = -1L
                    client.stream(s.baseUrl, text, s, RATE) { pcm ->
                        if (firstMs < 0) firstMs = System.currentTimeMillis() - t0
                        sent += pcm.size
                        out.send(Ev.Chunk(pcm))
                    }
                    Diag.i(
                        "tts",
                        "đoạn $index: ${text.length} ký tự, mẩu đầu sau ${firstMs}ms, " +
                            "${sent * 1000 / RATE}ms audio trong ${System.currentTimeMillis() - t0}ms",
                    )
                } else {
                    out.send(Ev.Chunk(fetchWhole(text, s)))
                }
                out.send(Ev.End(index))
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: StreamUnsupportedException) {
                Diag.w("tts", "backend chưa có /stream, dùng đường tải cả file")
                streamSupported = false
                out.send(Ev.Chunk(fetchWhole(text, s)))
                out.send(Ev.End(index))
                return
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Diag.e("tts", "đoạn $index lỗi lần ${attempt + 1}, đã nhận ${sent * 1000 / RATE}ms", e)
                if (sent > 0) {
                    out.send(Ev.End(index))
                    return
                }
                lastError = e
                delay(600)
            }
        }
        throw IllegalStateException("backend không trả audio cho đoạn $index", lastError)
    }

    /** Đường cũ qua Gradio: chờ tổng hợp xong cả đoạn rồi tải MP3. */
    private suspend fun fetchWhole(text: String, s: TtsSettings): ShortArray {
        val result = client.synthesize(s.baseUrl, text, s)
        val pcm = decodeLock.withLock { Mp3Decoder.decode(result.mp3) }
        val peak = pcm.samples.maxOfOrNull { kotlin.math.abs(it.toInt()) } ?: 0
        Diag.i("tts", "giải mã ${result.mp3.size}B -> ${pcm.samples.size} mẫu @${pcm.sampleRate}Hz peak=$peak")
        if (peak < 200) Diag.e("tts", "audio backend trả về gần như im lặng (peak=$peak)")
        return AudioShaper.resample(pcm.samples, pcm.sampleRate, RATE)
    }

    /** Trả số byte đã ghi. */
    private fun write(callback: SynthesisCallback, samples: ShortArray): Long {
        if (samples.isEmpty()) return 0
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
        return bytes.size.toLong()
    }
}
