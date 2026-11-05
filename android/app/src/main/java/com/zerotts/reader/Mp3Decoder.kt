package com.zerotts.reader

import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.IOException
import java.nio.ByteOrder

class Pcm(val samples: ShortArray, val sampleRate: Int)

/**
 * MP3 -> PCM 16-bit mono, giải mã hết trong bộ nhớ.
 *
 * Mỗi lần gọi tạo và GIẢI PHÓNG đúng một MediaCodec (khối finally). docs/
 * playback-stall.md ghi vBook tạo 30 codec nhưng chỉ giải phóng 15 rồi đứng;
 * ở đây cấm rò rỉ kiểu đó, và PlaybackEngine còn khoá để chỉ một codec sống
 * tại một thời điểm.
 */
object Mp3Decoder {
    private const val TIMEOUT_US = 10_000L
    private const val DEADLINE_MS = 20_000L

    fun decode(mp3: ByteArray): Pcm {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(ByteArraySource(mp3))
            if (extractor.trackCount < 1) throw IOException("MP3 không có track")
            val inFormat = extractor.getTrackFormat(0)
            val mime = inFormat.getString(MediaFormat.KEY_MIME) ?: throw IOException("thiếu mime")
            extractor.selectTrack(0)

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(inFormat, null, null, 0)
            codec.start()

            var rate = inFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = inFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            var out = ShortArray(maxOf(8192, mp3.size * 8))
            var outLen = 0

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val deadline = System.currentTimeMillis() + DEADLINE_MS

            while (!outputDone) {
                if (System.currentTimeMillis() > deadline) throw IOException("giải mã MP3 quá lâu")

                if (!inputDone) {
                    val idx = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (idx >= 0) {
                        val buf = codec.getInputBuffer(idx)!!
                        val n = extractor.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(idx, 0, n, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }

                val o = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    o >= 0 -> {
                        if (info.size > 0) {
                            val ob = codec.getOutputBuffer(o)!!
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            val shorts = ob.order(ByteOrder.nativeOrder()).asShortBuffer()
                            val count = shorts.remaining()
                            if (outLen + count > out.size) {
                                out = out.copyOf(maxOf(out.size * 2, outLen + count))
                            }
                            shorts.get(out, outLen, count)
                            outLen += count
                        }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                }
            }

            val mono = if (channels <= 1) {
                out.copyOf(outLen)
            } else {
                val frames = outLen / channels
                ShortArray(frames) { i ->
                    var sum = 0
                    for (c in 0 until channels) sum += out[i * channels + c]
                    (sum / channels).toShort()
                }
            }
            if (mono.isEmpty()) throw IOException("MP3 giải mã ra rỗng")
            return Pcm(mono, rate)
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            try {
                codec?.release()
            } catch (_: Exception) {
            }
            extractor.release()
        }
    }

    private class ByteArraySource(private val data: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= data.size) return -1
            val n = minOf(size, data.size - position.toInt())
            System.arraycopy(data, position.toInt(), buffer, offset, n)
            return n
        }

        override fun getSize(): Long = data.size.toLong()
        override fun close() {}
    }
}
