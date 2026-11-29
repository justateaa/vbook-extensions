package com.zerotts.reader

import kotlin.math.abs

/**
 * Xử lý PCM từng đoạn trước khi đưa vào AudioTrack, để chỗ nối giữa hai đoạn
 * không có bước nhảy biên độ (nguồn của tiếng "bụp").
 */
object AudioShaper {

    /**
     * Backend đệm mọi clip ngắn hơn 2,0s bằng im lặng (ZEROTTS_MIN_SEC, viết
     * cho player của vBook). App không cần, và cái đuôi đó thành khoảng hở lạ
     * giữa hai câu. Cắt phần im lặng cuối, chừa lại [keepMs] cho tự nhiên.
     */
    fun trimTrailingSilence(s: ShortArray, rate: Int, keepMs: Int = 40, threshold: Int = 350): ShortArray {
        var end = s.size
        while (end > 0 && abs(s[end - 1].toInt()) < threshold) end--
        val newLen = minOf(s.size, end + rate * keepMs / 1000)
        return if (newLen >= s.size) s else s.copyOf(newLen.coerceAtLeast(1))
    }

    /** Vào dần và ra dần tuyến tính, tại chỗ. */
    fun fadeEdges(s: ShortArray, rate: Int, inMs: Int = 6, outMs: Int = 30) {
        val nIn = minOf(s.size / 2, rate * inMs / 1000)
        for (i in 0 until nIn) s[i] = (s[i] * (i.toFloat() / nIn)).toInt().toShort()
        val nOut = minOf(s.size / 2, rate * outMs / 1000)
        for (i in 0 until nOut) {
            val idx = s.size - 1 - i
            s[idx] = (s[idx] * (i.toFloat() / nOut)).toInt().toShort()
        }
    }

    /**
     * Khoảng lặng KHÔNG phải số 0 tuyệt đối: nhiễu ±16 (~-66 dBFS), tai không nghe
     * ra. Tầng âm thanh của HyperOS theo dõi riêng luồng toàn-zero
     * ("[audioTrackData][zero]", xem backend/app.py), và khoảng nghỉ toàn-zero giữa
     * các câu nghe như không có: đọc một mạch dù PCM đã có đủ 450-500ms nghỉ.
     */
    fun silence(rate: Int, ms: Int): ShortArray {
        val rnd = java.util.Random(ms.toLong())
        return ShortArray(rate * ms / 1000) { (rnd.nextInt(33) - 16).toShort() }
    }

    /** Nội suy tuyến tính; chỉ dùng khi backend trả sample rate khác 24 kHz. */
    fun resample(s: ShortArray, from: Int, to: Int): ShortArray {
        if (from == to || s.isEmpty()) return s
        val outLen = (s.size.toLong() * to / from).toInt().coerceAtLeast(1)
        val out = ShortArray(outLen)
        val ratio = from.toDouble() / to
        for (i in 0 until outLen) {
            val pos = i * ratio
            val i0 = pos.toInt().coerceAtMost(s.size - 1)
            val i1 = (i0 + 1).coerceAtMost(s.size - 1)
            val frac = pos - i0
            out[i] = (s[i0] * (1 - frac) + s[i1] * frac).toInt().toShort()
        }
        return out
    }
}
