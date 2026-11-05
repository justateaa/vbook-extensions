package com.zerotts.reader

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class Phase { IDLE, PLAYING, PAUSED, FINISHED, ERROR }

data class PlayerUiState(
    val segments: List<String> = emptyList(),
    val current: Int = -1,
    val failed: Set<Int> = emptySet(),
    val phase: Phase = Phase.IDLE,
    /** Đang chờ backend: hàng đợi cạn hoặc chưa đủ đệm để bắt đầu. */
    val buffering: Boolean = false,
    val message: String = "",
    val lastRtf: Float? = null,
)

/**
 * Điều phối: cắt văn bản -> gọi backend song song (có giới hạn) -> giải mã ->
 * chỉnh biên -> đưa vào PcmPlayer theo ĐÚNG thứ tự câu.
 *
 * Streaming ở đây nghĩa là tiếng đầu ra ngay khi câu đầu xong, còn các câu sau
 * được tổng hợp trước trong lúc đang phát. Backend trả cả file MP3 cho mỗi câu
 * (Gradio không phát từng khung), nên đơn vị streaming là câu.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackEngine(private val app: Context) {

    private companion object {
        const val RATE = 24_000          // khớp ZEROTTS_MP3_RATE mặc định của backend
        const val AHEAD_LIMIT_SEC = 40.0 // không tổng hợp quá xa phía trước chỗ đang nghe
        const val MAX_CONSECUTIVE_FAILURES = 3
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ctl = Dispatchers.Default.limitedParallelism(1)

    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()
    private val client = TtsClient(http)
    private val decodeLock = Mutex()

    private val _state = MutableStateFlow(PlayerUiState())
    val state: StateFlow<PlayerUiState> = _state.asStateFlow()

    private val epoch = AtomicInteger(0)
    private var player: PcmPlayer? = null
    private var pipeline: Job? = null
    @Volatile private var begun = false
    private var segments: List<String> = emptyList()
    private var settings = TtsSettings()
    private var lastText = ""

    // ---- Audio focus ----
    private val audioManager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var resumeOnFocusGain = false
    private val focusRequest: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        .setOnAudioFocusChangeListener { change ->
            Diag.w("audio", "audio focus đổi: $change")
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS -> {
                    resumeOnFocusGain = false
                    pause()
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    resumeOnFocusGain = _state.value.phase == Phase.PLAYING
                    pause()
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    if (resumeOnFocusGain) {
                        resumeOnFocusGain = false
                        resume()
                    }
                }
            }
        }
        .build()

    // ---- API công khai ----

    fun play(text: String, s: TtsSettings, from: Int = 0) {
        lastText = text
        settings = s
        val token = epoch.incrementAndGet()
        // Đặt trạng thái ngay (đồng bộ) để service foreground không thấy IDLE.
        _state.value = PlayerUiState(phase = Phase.PLAYING, buffering = true, message = "Đang chuẩn bị...")
        scope.launch(ctl) {
            stopInternal()
            if (epoch.get() != token) return@launch
            val segs = TextSegmenter.split(text, s.maxSegmentSec)
            if (segs.isEmpty()) {
                _state.value = PlayerUiState(phase = Phase.IDLE, message = "Không có chữ nào để đọc.")
                return@launch
            }
            segments = segs
            val start = from.coerceIn(0, segs.size - 1)
            _state.value = PlayerUiState(
                segments = segs, current = start, phase = Phase.PLAYING,
                buffering = true, message = "Đang đệm...",
            )
            val focus = audioManager.requestAudioFocus(focusRequest)
            Diag.i(
                "play",
                "bắt đầu: ${segs.size} câu, ${text.length} ký tự, từ câu $start, voice=${s.voice} " +
                    "cfg=${s.cfgScale} temp=${s.temperature} topk=${s.topK} topp=${s.topP} rep=${s.repetitionPenalty} " +
                    "tail=${s.tailFrames} maxSeg=${s.maxSegmentSec}s speed=${s.speed} prefetch=${s.prefetch} " +
                    "preBuffer=${s.preBufferSec}s gap=${s.gapMs}ms audioFocus=${if (focus == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) "granted" else "KHÔNG ($focus)"}",
            )
            if (focus != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) Diag.w("play", "không được audio focus")
            Diag.audioSnapshot(app)
            val p = PcmPlayer(RATE, s.speed, PlayerListener(token))
            player = p
            begun = false
            startPipeline(p, s, segs, start, p.generation)
        }
    }

    fun pause() {
        scope.launch(ctl) {
            val p = player ?: return@launch
            Diag.i("play", "tạm dừng")
            p.setPaused(true)
            _state.update { if (it.phase == Phase.PLAYING) it.copy(phase = Phase.PAUSED) else it }
        }
    }

    fun resume() {
        scope.launch(ctl) {
            val p = player ?: return@launch
            Diag.i("play", "tiếp tục")
            p.setPaused(false)
            _state.update { if (it.phase == Phase.PAUSED) it.copy(phase = Phase.PLAYING) else it }
        }
    }

    fun togglePause() {
        if (_state.value.phase == Phase.PAUSED) resume() else pause()
    }

    fun stop() {
        epoch.incrementAndGet()
        scope.launch(ctl) {
            stopInternal()
            _state.value = PlayerUiState()
        }
    }

    fun jumpTo(index: Int) {
        scope.launch(ctl) {
            Diag.i("play", "nhảy tới câu $index")
            val p = player
            if (p == null) {
                // Đã hết/đã dừng: đọc lại từ đoạn đó.
                if (lastText.isNotEmpty()) play(lastText, settings, index)
                return@launch
            }
            if (index !in segments.indices) return@launch
            cancelPipeline()
            val g = p.interrupt()
            p.setPaused(false)
            _state.update {
                it.copy(current = index, phase = Phase.PLAYING, buffering = true, message = "Đang đệm...")
            }
            startPipeline(p, settings, segments, index, g)
        }
    }

    fun next() = jumpTo(_state.value.current + 1)
    fun previous() = jumpTo((_state.value.current - 1).coerceAtLeast(0))

    suspend fun checkServer(base: String): String = try {
        client.ping(base)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        "Không kết nối được: ${e.javaClass.simpleName} ${e.message ?: ""}"
    }

    // ---- Nội bộ ----

    private suspend fun stopInternal() {
        cancelPipeline()
        player?.release()
        player = null
        begun = false
        audioManager.abandonAudioFocusRequest(focusRequest)
    }

    private suspend fun cancelPipeline() {
        pipeline?.cancelAndJoin()
        pipeline = null
    }

    private fun startPipeline(p: PcmPlayer, s: TtsSettings, segs: List<String>, from: Int, gen: Int) {
        pipeline = scope.launch { runPipeline(p, s, segs, from, gen) }
    }

    private suspend fun runPipeline(p: PcmPlayer, s: TtsSettings, segs: List<String>, from: Int, gen: Int) =
        coroutineScope {
            val inflight = Channel<Pair<Int, Deferred<ShortArray?>>>(s.prefetch.coerceIn(1, 6))

            val producer = launch {
                for (i in from until segs.size) {
                    val job = async(Dispatchers.IO) { fetchSegment(i, segs[i], s) }
                    inflight.send(i to job) // đầy hàng đợi thì chờ: giới hạn số request song song
                }
                inflight.close()
            }

            var failures = 0
            var bufferedSec = 0.0
            for ((i, job) in inflight) {
                val pcm = job.await()
                val samples: ShortArray
                if (pcm == null) {
                    failures += 1
                    Diag.e("pipeline", "câu $i bị bỏ qua (thất bại liên tiếp: $failures)")
                    _state.update { it.copy(failed = it.failed + i) }
                    if (failures >= MAX_CONSECUTIVE_FAILURES) {
                        producer.cancel()
                        _state.update {
                            it.copy(
                                phase = Phase.ERROR, buffering = false,
                                message = "Backend lỗi $failures câu liên tiếp. Kiểm tra địa chỉ máy chủ.",
                            )
                        }
                        p.enqueueEnd(gen)
                        if (!begun) {
                            begun = true
                            p.begin()
                        }
                        return@coroutineScope
                    }
                    samples = AudioShaper.silence(RATE, 400) // bỏ qua câu hỏng, không đứng
                } else {
                    failures = 0
                    samples = pcm + AudioShaper.silence(RATE, s.gapMs)
                }

                // Không tổng hợp quá xa: người dùng có thể dừng bất cứ lúc nào.
                while (p.queuedSeconds() > AHEAD_LIMIT_SEC) delay(250)

                p.enqueue(i, samples, gen)
                Diag.i("pipeline", "đưa câu $i vào player (${samples.size * 1000 / RATE}ms, đã đợi ${"%.1f".format(p.queuedSeconds())}s, begun=$begun)")
                if (!begun) {
                    bufferedSec += samples.size.toDouble() / RATE
                    if (bufferedSec >= s.preBufferSec) {
                        begun = true
                        Diag.i("pipeline", "đủ đệm ${"%.1f".format(bufferedSec)}s -> begin()")
                        p.begin()
                    }
                }
            }
            if (!begun) {
                begun = true
                p.begin()
            }
            p.enqueueEnd(gen)
        }

    /** Tải, giải mã, chỉnh biên một đoạn. Thử 2 lần; thất bại trả null. */
    private suspend fun fetchSegment(index: Int, text: String, s: TtsSettings): ShortArray? {
        repeat(2) { attempt ->
            try {
                val result = client.synthesize(s.baseUrl, text, s)
                val t0 = System.currentTimeMillis()
                val pcm = decodeLock.withLock {
                    withContext(Dispatchers.Default) { Mp3Decoder.decode(result.mp3) }
                }
                val decodeMs = System.currentTimeMillis() - t0
                val rawPeak = pcm.samples.maxOfOrNull { kotlin.math.abs(it.toInt()) } ?: 0
                var samples = AudioShaper.resample(pcm.samples, pcm.sampleRate, RATE)
                samples = AudioShaper.trimTrailingSilence(samples, RATE)
                AudioShaper.fadeEdges(samples, RATE)
                Diag.i(
                    "decode",
                    "câu $index: mp3=${result.mp3.size}B -> pcm ${pcm.samples.size} mẫu @${pcm.sampleRate}Hz " +
                        "(${pcm.samples.size * 1000L / pcm.sampleRate}ms), peak=$rawPeak, sau cắt=${samples.size} mẫu, " +
                        "giải mã ${decodeMs}ms, ${text.length} ký tự" +
                        if (rawPeak < 200) " — AUDIO GẦN NHƯ IM LẶNG" else "",
                )
                if (rawPeak < 200) Diag.e("decode", "câu $index: audio backend trả về gần như im lặng (peak=$rawPeak)")
                parseRtf(result.report)?.let { rtf -> _state.update { it.copy(lastRtf = rtf) } }
                return samples
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diag.e("fetch", "câu $index lỗi lần ${attempt + 1}", e)
                _state.update { it.copy(message = "Câu ${index + 1} lỗi (lần ${attempt + 1}):${e.javaClass.simpleName} ${e.message ?: ""}") }
                delay(600)
            }
        }
        return null
    }

    private fun parseRtf(report: String?): Float? =
        report?.let { Regex("RTF ([0-9.]+)x").find(it)?.groupValues?.get(1)?.toFloatOrNull() }

    private inner class PlayerListener(private val token: Int) : PcmPlayer.Listener {
        private fun alive() = epoch.get() == token

        override fun onSegmentStarted(id: Int) {
            if (!alive()) return
            Diag.i("player", "bắt đầu phát câu $id")
            _state.update {
                it.copy(
                    current = id, buffering = false,
                    phase = if (it.phase == Phase.PAUSED) Phase.PAUSED else Phase.PLAYING,
                    message = "",
                )
            }
        }

        override fun onStarved(starved: Boolean) {
            if (!alive()) return
            _state.update { it.copy(buffering = starved) }
        }

        override fun onDrained() {
            if (!alive()) return
            Diag.i("player", "phát hết hàng đợi")
            scope.launch(ctl) {
                if (!alive()) return@launch
                val wasError = _state.value.phase == Phase.ERROR
                stopInternal()
                _state.update {
                    it.copy(
                        phase = if (wasError) Phase.ERROR else Phase.FINISHED,
                        buffering = false,
                        message = if (wasError) it.message else "Đã đọc xong.",
                    )
                }
            }
        }

        override fun onError(message: String) {
            if (!alive()) return
            Diag.e("player", "lỗi từ player: $message")
            scope.launch(ctl) {
                if (!alive()) return@launch
                stopInternal()
                _state.update { it.copy(phase = Phase.ERROR, buffering = false, message = message) }
            }
        }
    }
}
