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
        /** Đệm tối thiểu trước lần ghi đầu của MỖI đoạn, hấp thụ dao động nhịp mẩu. */
        const val PREBUFFER_MIN_MS = 400
        /** Trần đệm: quá mức này thì thà vấp còn hơn bắt người nghe chờ. */
        const val PREBUFFER_MAX_MS = 3000
        /** Ước lượng độ dài audio theo số ký tự (đo: 92 ký tự ~5,5s, câu ngắn chậm hơn). */
        const val MS_PER_CHAR = 65
        /** Lệch quá mức này giữa đồng hồ phát và lượng đã ghi thì coi là đã cạn đệm. */
        const val STALL_LOG_MS = 50
    }

    /**
     * RTF (thời gian render / độ dài audio) đo được ở các đoạn gần nhất, giữ qua các
     * lần gọi. Log máy cho thấy RTF dao động 0,6-1,5 tuỳ tải backend; khi > 1 mà đệm
     * cố định 400ms thì AudioTrack cạn giữa câu, phát tiếp từ chỗ dở -> tiếng "bụp".
     */
    @Volatile private var rtfEma = 1.0
    @Volatile private var rtfLast = 1.0

    /**
     * Đệm cần để đọc hết đoạn không cạn: bắt đầu phát ở thời điểm T thì cần
     * T + a >= rtf * a với mọi vị trí a <= D, tức T >= (rtf - 1) * D; lượng audio đã có
     * lúc đó là T / rtf = (1 - 1/rtf) * D.
     */
    private fun prebufferSamples(text: String): Int {
        // +0,15: nhịp mẩu dao động quanh RTF trung bình. Mô phỏng với thời điểm nhận
        // thật: RTF 0,9 mà chỉ đệm 400ms vẫn cạn 4 lần trong câu 12s; đệm ~800ms thì 0.
        val rtf = maxOf(rtfEma, rtfLast) + 0.15
        val estMs = text.length * MS_PER_CHAR
        val needMs = PREBUFFER_MIN_MS + (maxOf(0.0, 1.0 - 1.0 / rtf) * estMs).toInt()
        return RATE * needMs.coerceIn(PREBUFFER_MIN_MS, PREBUFFER_MAX_MS) / 1000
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
        // Đồng hồ phát ước lượng: audioAvailable() chặn khi hàng đợi của framework đầy,
        // nên từ lần ghi đầu, thời gian thực ~ vị trí phát. Đồng hồ chạy vượt lượng đã
        // ghi nghĩa là AudioTrack đã cạn (mỗi lần cạn giữa câu là một tiếng "bụp").
        var playStartMs = -1L
        var stallMs = 0L
        var stalls = 0 // chỉ đếm lần cạn GIỮA đoạn, là lần nghe được
        var curSeg = 0
        /** Audio đã ghi mà chưa phát, theo đồng hồ trên (0 nếu chưa phát gì). */
        fun leadMs(): Long =
            if (playStartMs < 0) 0
            else maxOf(0L, bytesOut / 2 * 1000 / RATE - (System.currentTimeMillis() - playStartMs - stallMs))
        /** [midSegment]: false khi cạn ở đây chỉ kéo dài một khoảng lặng, không gây bụp. */
        fun out(samples: ShortArray, what: String, midSegment: Boolean) {
            val now = System.currentTimeMillis()
            if (playStartMs < 0) {
                playStartMs = now
            } else {
                val deficit = (now - playStartMs - stallMs) - bytesOut / 2 * 1000 / RATE
                if (deficit > STALL_LOG_MS) {
                    stallMs += deficit
                    if (midSegment) {
                        stalls++
                        Diag.w("tts", "cạn đệm ~${deficit}ms trước $what ở đoạn $curSeg, ${bytesOut / 2 * 1000 / RATE}ms đã ghi")
                    }
                }
            }
            bytesOut += write(callback, samples)
        }
        try {
            runBlocking {
                current = coroutineContext[Job]
                val segments = TextSegmenter.split(text, minOf(s.maxSegmentSec, SYSTEM_SEGMENT_SEC))
                // Trước đây câu như `“...”` cho 0 đoạn và trả về ngay: người nghe không thấy
                // chỗ lặng nào, câu sau đọc dính vào câu trước.
                if (segments.isEmpty() && (text.contains("...") || text.contains('…'))) {
                    out(AudioShaper.silence(RATE, ELLIPSIS_ONLY_MS), "lặng", midSegment = false)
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
                // Đoạn hiện tại đã ghi gì chưa. Đặt lại ở mỗi Ev.End: trước đây chỉ đoạn
                // đầu của mỗi lần gọi được đệm, đoạn sau bắt đầu phát với ~0 đệm.
                var segWritten = false
                var segPrebuffer = prebufferSamples(segments.getOrElse(0) { "" })
                for (ev in events) {
                    when (ev) {
                        is Ev.Chunk -> {
                            tail += ev.samples
                            // Lần ghi đầu của đoạn chờ đủ đệm: model ra mẩu đầu rất sớm nhưng
                            // nhịp các mẩu kế sát (hoặc chậm hơn) tốc độ phát.
                            val keep = HOLD
                            // Đoạn sau trong cùng lần gọi: khoảng nghỉ vừa ghi chưa phát hết cũng
                            // là đệm, trừ đi để không cộng dồn thêm vào khoảng nghỉ giữa hai đoạn.
                            val need = keep + if (segWritten) 0 else maxOf(0, segPrebuffer - (leadMs() * RATE / 1000).toInt())
                            if (tail.size > need) {
                                val chunk = tail.copyOfRange(0, tail.size - keep)
                                // Đầu đoạn: lệch đồng hồ chỉ làm khoảng nghỉ trước đó dài ra, không gây bụp.
                                val mid = segWritten
                                if (!segWritten) {
                                    // Vào dần trên phần đã gom, không trên mẩu mạng đầu
                                    // (có thể chỉ vài mẫu, khi đó dốc 6ms bị cắt cụt).
                                    AudioShaper.fadeEdges(chunk, RATE, outMs = 0)
                                    segWritten = true
                                    if (firstAudioMs < 0) firstAudioMs = System.currentTimeMillis() - t0
                                }
                                out(chunk, "mẩu", midSegment = mid)
                                tail = tail.copyOfRange(tail.size - keep, tail.size)
                            }
                        }
                        is Ev.End -> {
                            if (tail.isNotEmpty()) {
                                val last = AudioShaper.trimTrailingSilence(tail, RATE)
                                AudioShaper.fadeEdges(last, RATE, inMs = if (segWritten) 0 else 6)
                                if (firstAudioMs < 0) firstAudioMs = System.currentTimeMillis() - t0
                                out(last, "đuôi", midSegment = segWritten)
                            }
                            tail = ShortArray(0)
                            segWritten = false
                            curSeg = ev.index + 1
                            segPrebuffer = prebufferSamples(segments.getOrElse(ev.index + 1) { "" })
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
                            Diag.i("tts", "nghỉ ${pad}ms sau đoạn ${ev.index}")
                            out(AudioShaper.silence(RATE, pad), "khoảng nghỉ", midSegment = false)
                        }
                    }
                }
            }
            val rc = callback.done()
            Diag.i("tts", "xong: ${bytesOut}B PCM (${bytesOut / 2 * 1000 / RATE}ms), tiếng đầu sau ${firstAudioMs}ms, cạn đệm giữa đoạn $stalls lần, đồng hồ lệch ${stallMs}ms, tổng ${System.currentTimeMillis() - t0}ms, done()=$rc")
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
                    val wallMs = System.currentTimeMillis() - t0
                    val audioMs = sent * 1000 / RATE
                    // Tính từ mẩu đầu: đệm chỉ phải bù nhịp ra mẩu sau đó, còn thời gian chờ
                    // mẩu đầu nằm ngoài. Đoạn quá ngắn thì RTF đo được không đại diện.
                    if (audioMs >= 1000 && firstMs >= 0) {
                        rtfLast = (wallMs - firstMs).toDouble() / audioMs
                        rtfEma = 0.7 * rtfEma + 0.3 * rtfLast
                    }
                    Diag.i(
                        "tts",
                        "đoạn $index: ${text.length} ký tự, mẩu đầu sau ${firstMs}ms, " +
                            "${audioMs}ms audio trong ${wallMs}ms (RTF ~${"%.2f".format(rtfEma)})",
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
