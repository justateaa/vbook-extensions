package com.zerotts.reader

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Một AudioTrack MODE_STREAM sống suốt phiên đọc, một luồng ghi liên tục.
 *
 * Chống "bụp" bằng ba việc:
 *  1. KHÔNG tạo/dừng track giữa các câu. Mỗi lần start/stop/underrun của track
 *     là một bước nhảy biên độ nghe thành tiếng nổ.
 *  2. Hết hàng đợi thì ghi im lặng thay vì để track cạn (underrun).
 *  3. Mọi thay đổi trạng thái (tạm dừng, nhảy đoạn, dừng) đi qua một đường
 *     tăng/giảm âm lượng 20ms ngay trong dữ liệu, rồi mới pause()/bỏ dữ liệu.
 *
 * Bộ đệm track chỉ ~250ms nên đường giảm âm lượng nằm gần đúng thời điểm nghe.
 */
class PcmPlayer(
    private val sampleRate: Int,
    speed: Float,
    private val listener: Listener,
) {
    interface Listener {
        fun onSegmentStarted(id: Int)
        fun onStarved(starved: Boolean)
        fun onDrained()
        fun onError(message: String)
    }

    private class Item(val id: Int, val pcm: ShortArray?, val gen: Int)

    private val queue = LinkedBlockingQueue<Item>()
    private val queuedSamples = AtomicLong(0)
    private val lock = ReentrantLock()
    private val wake = lock.newCondition()

    @Volatile private var gen = 0
    @Volatile private var paused = false
    @Volatile private var interrupted = false
    @Volatile private var stopping = false
    @Volatile private var begun = false

    private val track: AudioTrack
    private val bufferFrames: Int
    private val framesWritten = AtomicLong(0)
    @Volatile private var windowPeak = 0
    @Volatile private var starvedNow = false
    @Volatile private var finished = false

    init {
        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        val bytes = maxOf(minBytes, sampleRate * 2 / 4)
        bufferFrames = bytes / 2
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(bytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (speed != 1f) {
            try {
                track.playbackParams = PlaybackParams().setSpeed(speed).setPitch(1f)
            } catch (_: Exception) {
                // Máy không hỗ trợ đổi tốc độ: đọc tốc độ thường.
            }
        }
        Diag.i(
            "player",
            "tạo AudioTrack rate=$sampleRate minBuf=${minBytes}B buf=${bytes}B state=${track.state} speed=$speed",
        )
        Thread({ writerMain() }, "pcm-writer").start()
        Thread({ watchdog() }, "pcm-watchdog").apply { isDaemon = true }.start()
    }

    /**
     * Luồng ghi có thể kẹt cứng trong track.write() nếu track ngừng tiêu thụ, nên
     * việc phát hiện "đứng" phải nằm ở luồng riêng. Head position không tăng dù
     * đang phát = track không ra tiếng; head tăng mà peak = 0 = đang phát im lặng.
     */
    private fun watchdog() {
        var lastHead = -1
        var same = 0
        var tick = 0
        while (!finished) {
            try {
                Thread.sleep(1000)
                tick++
                if (!begun || paused || stopping || finished) {
                    same = 0
                    continue
                }
                val head = track.playbackHeadPosition
                val written = framesWritten.get()
                same = if (head == lastHead) same + 1 else 0
                lastHead = head
                if (same == 3) {
                    Diag.e(
                        "player",
                        "ĐỨNG: head=$head không tăng 3s dù đã ghi $written khung, " +
                            "playState=${track.playState} underrun=${if (android.os.Build.VERSION.SDK_INT >= 24) track.underrunCount else -1}",
                    )
                }
                if (tick % 5 == 0) {
                    val peak = windowPeak
                    windowPeak = 0
                    Diag.i(
                        "player",
                        "health head=$head written=$written queued=${"%.1f".format(queuedSeconds())}s " +
                            "starved=$starvedNow peak=$peak playState=${track.playState}" +
                            if (peak == 0 && !starvedNow) " (đang phát nhưng toàn im lặng!)" else "",
                    )
                }
            } catch (_: Exception) {
                return
            }
        }
    }

    // ---- API gọi từ luồng điều khiển ----

    val generation: Int get() = gen

    fun queuedSeconds(): Double = queuedSamples.get().toDouble() / sampleRate

    fun enqueue(id: Int, pcm: ShortArray, generation: Int) {
        if (generation != gen) return
        queuedSamples.addAndGet(pcm.size.toLong())
        queue.put(Item(id, pcm, generation))
    }

    fun enqueueEnd(generation: Int) {
        if (generation != gen) return
        queue.put(Item(-1, null, generation))
    }

    /** Bắt đầu phát; trước đó dữ liệu chỉ nằm trong hàng đợi. */
    fun begin() {
        lock.withLock {
            begun = true
            wake.signalAll()
        }
    }

    fun setPaused(value: Boolean) {
        lock.withLock {
            paused = value
            wake.signalAll()
        }
    }

    /**
     * Bỏ mọi thứ chưa phát: giảm âm lượng đoạn đang phát rồi vứt phần còn lại.
     * Trả về thế hệ mới; dữ liệu của pipeline cũ gửi sau đó bị bỏ qua.
     */
    fun interrupt(): Int {
        synchronized(this) {
            gen += 1
            queue.clear()
            queuedSamples.set(0)
            interrupted = true
            return gen
        }
    }

    fun release() {
        lock.withLock {
            stopping = true
            wake.signalAll()
        }
    }

    // ---- Luồng ghi ----

    private fun writerMain() {
        try {
            loop()
        } catch (e: Exception) {
            Diag.e("player", "luồng ghi chết", e)
            listener.onError(e.message ?: "lỗi phát âm thanh")
        } finally {
            finished = true
            Diag.i("player", "kết thúc: đã ghi ${framesWritten.get()} khung")
            try {
                track.stop()
            } catch (_: Exception) {
            }
            track.release()
        }
    }

    private fun loop() {
        lock.withLock {
            while (!begun && !stopping) wake.await()
        }
        if (stopping) return
        track.play()
        Diag.i("player", "track.play() -> playState=${track.playState} state=${track.state}")

        val block = ShortArray(sampleRate / 50) // 20ms
        val rampStep = 1f / (sampleRate * 0.02f)
        var gain = 0f
        var cur: ShortArray? = null
        var pos = 0
        var starved = false

        while (true) {
            if (interrupted && gain <= 0f) {
                cur = null
                interrupted = false
            }
            val target = if (paused || interrupted || stopping) 0f else 1f

            if (gain <= 0f && target == 0f) {
                if (stopping) {
                    drainSilence()
                    return
                }
                if (paused) {
                    parkPaused()
                    continue
                }
            }

            var c = cur
            if (c == null) {
                val item = queue.poll(20, TimeUnit.MILLISECONDS)
                if (item == null || item.gen != gen) {
                    if (item == null && !starved) {
                        starved = true
                        starvedNow = true
                        Diag.w("player", "hàng đợi cạn, đang ghi im lặng (queued=${"%.1f".format(queuedSeconds())}s)")
                        listener.onStarved(true)
                    }
                    // Giữ track luôn có dữ liệu: im lặng thay vì underrun.
                    // Gain về 0 để đoạn kế tiếp luôn vào dần từ im lặng (và để
                    // dừng/tạm dừng khi đang chờ không bị kẹt ở gain 1).
                    gain = 0f
                    java.util.Arrays.fill(block, 0)
                    writeAll(block, block.size)
                    continue
                }
                if (starved) {
                    starved = false
                    starvedNow = false
                    Diag.i("player", "hết cạn, có câu ${item.id}")
                    listener.onStarved(false)
                }
                val pcm = item.pcm
                if (pcm == null) {
                    drainSilence()
                    listener.onDrained()
                    return
                }
                queuedSamples.addAndGet(-pcm.size.toLong())
                cur = pcm
                pos = 0
                listener.onSegmentStarted(item.id)
                continue
            }

            val n = minOf(block.size, c.size - pos)
            for (i in 0 until n) {
                gain = if (gain < target) minOf(target, gain + rampStep) else maxOf(target, gain - rampStep)
                val v = (c[pos + i] * gain).toInt()
                block[i] = v.toShort()
                val a = if (v < 0) -v else v
                if (a > windowPeak) windowPeak = a
            }
            writeAll(block, n)
            pos += n
            if (pos >= c.size) cur = null
        }
    }

    private fun writeAll(buf: ShortArray, count: Int) {
        var off = 0
        while (off < count) {
            val w = track.write(buf, off, count - off)
            if (w < 0) throw IllegalStateException("AudioTrack.write lỗi $w")
            off += w
            framesWritten.addAndGet(w.toLong())
        }
    }

    /** Ghi đủ im lặng để mọi thứ đã ghi trước đó phát hết khỏi bộ đệm. */
    private fun drainSilence() {
        writeAll(ShortArray(bufferFrames), bufferFrames)
    }

    private fun parkPaused() {
        drainSilence()
        track.pause()
        track.flush()
        lock.withLock {
            while (paused && !stopping) wake.await()
        }
        track.play()
    }
}
