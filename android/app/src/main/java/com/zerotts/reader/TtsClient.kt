package com.zerotts.reader

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class SynthResult(val mp3: ByteArray, val report: String?)

/** Backend chưa có route /stream (bản cũ). */
class StreamUnsupportedException : IOException("backend chưa hỗ trợ /stream")

/**
 * Gọi đúng 3 bước extension vBook đang dùng (extensions/zerotts/src/tts.js):
 *   1. POST /gradio_api/call/v2/synthesize  -> event_id
 *   2. GET  /gradio_api/call/synthesize/{event_id}  (SSE) -> đường dẫn file
 *   3. GET  /gradio_api/file=<path>  -> MP3
 */
class TtsClient(private val http: OkHttpClient) {

    suspend fun synthesize(base: String, text: String, s: TtsSettings): SynthResult = withContext(Dispatchers.IO) {
        val root = base.trim().trimEnd('/')
        val tStart = System.currentTimeMillis()

        val json = params(text, s)

        val submit = Request.Builder()
            .url("$root/gradio_api/call/v2/synthesize")
            .header("Accept", "application/json")
            .header("X-ZeroTTS-Ext", "android-0.1")
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val eventId = http.newCall(submit).await().use { r ->
            if (!r.isSuccessful) throw IOException("submit HTTP ${r.code}")
            JSONObject(r.body?.string().orEmpty()).optString("event_id")
        }
        if (eventId.isEmpty()) throw IOException("không có event_id")

        val tSubmit = System.currentTimeMillis()
        val stream = Request.Builder()
            .url("$root/gradio_api/call/synthesize/$eventId")
            .header("Accept", "text/event-stream")
            .build()
        val sse = http.newCall(stream).await().use { r ->
            if (!r.isSuccessful) throw IOException("đọc kết quả HTTP ${r.code}")
            r.body?.string().orEmpty()
        }
        val (path, report) = parseSse(sse)
        val tRender = System.currentTimeMillis()

        val file = Request.Builder().url("$root/gradio_api/file=$path").build()
        val bytes = http.newCall(file).await().use { r ->
            if (!r.isSuccessful) throw IOException("tải audio HTTP ${r.code}")
            r.body?.bytes() ?: ByteArray(0)
        }
        if (bytes.size < 100) throw IOException("audio rỗng")
        Diag.i(
            "net",
            "synth ${text.length} ký tự: submit ${tSubmit - tStart}ms, render ${tRender - tSubmit}ms, " +
                "tải ${System.currentTimeMillis() - tRender}ms, ${bytes.size}B | $report",
        )
        SynthResult(bytes, report)
    }

    /**
     * POST /stream: backend trả PCM s16le mono ở [rate] ngay khi model sinh xong
     * vài khung đầu, thay vì chờ tổng hợp cả câu như [synthesize]. [onChunk] được
     * gọi theo từng lần đọc mạng, đúng thứ tự. Trả số mẫu đã nhận.
     *
     * Backend cũ chưa có route này thì ném [StreamUnsupportedException] để bên gọi
     * quay về [synthesize].
     */
    suspend fun stream(
        base: String,
        text: String,
        s: TtsSettings,
        rate: Int,
        onChunk: suspend (ShortArray) -> Unit,
    ): Long = withContext(Dispatchers.IO) {
        val root = base.trim().trimEnd('/')
        val req = Request.Builder()
            .url("$root/stream")
            .header("X-ZeroTTS-Ext", "android-stream")
            .post(params(text, s).put("rate", rate).toString().toRequestBody("application/json".toMediaType()))
            .build()
        val call = http.newCall(req)
        var total = 0L
        coroutineScope {
        // execute()/read() chặn luồng nên không tự thấy coroutine bị huỷ. Một coroutine
        // canh trên luồng IO khác huỷ call ngay khi bị huỷ, read() ném lỗi và thoát.
        // (invokeOnCompletion không dùng được: job chỉ "complete" sau khi read() trả về.)
        val watcher = launch { try { awaitCancellation() } finally { call.cancel() } }
        try {
            call.execute().use { r ->
                if (r.code == 404 || r.code == 405) throw StreamUnsupportedException()
                if (!r.isSuccessful) throw IOException("stream HTTP ${r.code}: ${r.body?.string().orEmpty().take(200)}")
                val got = r.header("X-Sample-Rate")?.toIntOrNull()
                if (got != null && got != rate) throw IOException("backend trả $got Hz, cần $rate Hz")
                val src = r.body?.source() ?: throw IOException("stream không có body")
                val buf = ByteArray(16 * 1024)
                var hasCarry = false // còn dư một byte lẻ từ lần đọc trước
                var carry = 0
                while (true) {
                    ensureActive()
                    val n = src.read(buf)
                    if (n < 0) break
                    var off = 0
                    val avail = n + if (hasCarry) 1 else 0
                    val out = ShortArray(avail / 2)
                    var k = 0
                    if (hasCarry && n > 0) {
                        out[k++] = ((carry and 0xff) or (buf[0].toInt() shl 8)).toShort()
                        off = 1
                        hasCarry = false
                    }
                    while (off + 1 < n) {
                        out[k++] = ((buf[off].toInt() and 0xff) or (buf[off + 1].toInt() shl 8)).toShort()
                        off += 2
                    }
                    if (off < n) {
                        carry = buf[off].toInt()
                        hasCarry = true
                    }
                    if (k > 0) {
                        total += k
                        onChunk(if (k == out.size) out else out.copyOf(k))
                    }
                }
            }
        } finally {
            watcher.cancel()
        }
        }
        total
    }

    private fun params(text: String, s: TtsSettings): JSONObject = JSONObject()
        .put("text", text)
        .put("voice", s.voice)
        .put("cfg_scale", s.cfgScale.toDouble())
        .put("temperature", s.temperature.toDouble())
        .put("top_k", s.topK)
        .put("top_p", s.topP.toDouble())
        .put("repetition_penalty", s.repetitionPenalty.toDouble())
        .put("eoa_extra_frames", s.tailFrames)
        .put("normalize_numbers", s.normalizeNumbers)
        .put("max_chunk_sec", s.maxSegmentSec)

    /** Gradio SSE: cặp "event:" rồi "data:"; bản ghi cuối mới là kết quả. */
    private fun parseSse(body: String): Pair<String, String?> {
        var event = ""
        var finalEvent = ""
        var finalData: String? = null
        for (raw in body.lines()) {
            val line = raw.trimEnd('\r')
            if (line.startsWith("event:")) {
                event = line.substring(6).trim()
            } else if (line.startsWith("data:")) {
                finalData = line.substring(5).trim()
                finalEvent = event
            }
        }
        if (finalEvent == "error" || finalEvent == "cancel") {
            throw IOException("backend báo $finalEvent")
        }
        if (finalData == null || finalData == "null") throw IOException("backend không sinh audio")

        val arr = JSONArray(finalData)
        val file = arr.optJSONObject(0) ?: throw IOException("thiếu thông tin file")
        val path = file.optString("path")
        if (path.isEmpty()) throw IOException("thiếu path")
        return path to arr.optString(1).ifEmpty { null }
    }

    suspend fun ping(base: String): String = withContext(Dispatchers.IO) {
        val root = base.trim().trimEnd('/')
        val req = Request.Builder().url("$root/gradio_api/info").build()
        http.newCall(req).await().use { r ->
            if (r.isSuccessful) "Kết nối được backend." else "Backend trả HTTP ${r.code}."
        }
    }
}

private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (cont.isActive) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            if (cont.isActive) cont.resume(response) else response.close()
        }
    })
}
