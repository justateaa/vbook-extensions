package com.zerotts.reader

/**
 * Cắt văn bản thành các đoạn gửi lên backend.
 *
 * Mỗi đoạn là MỘT request và backend đọc nó thành MỘT segment, nên đoạn phải
 * nhỏ hơn max_chunk_sec * 15 ký tự (backend/zerotts dùng 15 ký tự mỗi giây,
 * xem chunking.py). Vượt thì backend tự cắt thêm và nối bằng 0,15s im lặng
 * ngay trong file, app không điều khiển được chỗ nối đó.
 *
 * Đoạn đầu cố tình ngắn hơn để tiếng đầu tiên ra sớm.
 */
object TextSegmenter {
    const val CHARS_PER_SEC = 15
    private const val FIRST_SEGMENT_CHARS = 110

    // Cắt sau dấu kết câu, kể cả khi có ngoặc đóng ngay sau (`à?” Cậu`), nhưng không
    // cắt khi chữ sau viết thường: `Anh… anh về` là ngập ngừng, `“Thật à?” cô hỏi`
    // là một câu. Backend tự tách câu và đặt nghỉ bên trong một đoạn.
    private val sentenceEnd = Regex("(?<=[.!?…][\"”’']?)\\s+(?!\\p{Ll})")
    private val commaSplit = Regex("(?<=,)\\s+")
    private const val ENDS = ".!?…,;:\"'”’)]}"
    private const val TRAILING_QUOTES = "\"'”’)]} "

    /**
     * Khoảng nghỉ sau một đoạn kết thúc bằng dấu kết câu, null nếu đoạn bị cắt giữa
     * câu. Khớp SENTENCE_PAUSE_SEC của backend: nghỉ 0,15-0,2s nghe như đọc một mạch.
     */
    fun sentencePauseMs(segment: String): Int? {
        val t = segment.trimEnd { it in TRAILING_QUOTES }
        return when {
            t.endsWith("…") || t.endsWith("...") -> 500
            t.endsWith(".") -> 450
            t.endsWith("!") || t.endsWith("?") -> 500
            else -> null
        }
    }

    private val fullWidth = mapOf(
        '！' to '!', '？' to '?', '。' to '.', '，' to ',', '、' to ',', '：' to ':', '；' to ';',
        '（' to '(', '）' to ')', '「' to '"', '」' to '"', '『' to '"', '』' to '"',
    )

    private fun toAsciiPunct(text: String): String =
        String(CharArray(text.length) { i -> fullWidth[text[i]] ?: text[i] })

    fun split(text: String, maxChunkSec: Int): List<String> {
        val maxChars = (maxChunkSec * CHARS_PER_SEC).coerceAtLeast(60)

        // Backend đổi xuống dòng thành dấu chấm nếu dòng chưa có dấu câu; làm
        // trước ở đây để lời thoại/tiêu đề ngắn không dính vào câu sau.
        // Dấu toàn khổ (truyện dịch từ tiếng Trung) đổi về ASCII trước, nếu không thì
        // không cắt câu và không nghỉ cuối đoạn được. Backend cũng đổi y như vậy.
        val prepared = toAsciiPunct(text).replace("\r", "")
            .split('\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" ") { line ->
                if (line.last() in ENDS) line else "$line."
            }

        val atoms = prepared.split(sentenceEnd)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .flatMap { atomize(it, maxChars) }

        val packed = pack(atoms, maxChars)
        return rebalanceFirst(packed, maxChars).filter { seg -> seg.any { it.isLetterOrDigit() } }
    }

    /** Tách đoạn đầu nếu quá dài để giảm độ trễ tiếng đầu. */
    private fun rebalanceFirst(segments: List<String>, maxChars: Int): List<String> {
        if (segments.isEmpty()) return segments
        val first = segments[0]
        if (first.length <= FIRST_SEGMENT_CHARS) return segments
        val head = pack(atomizeAll(first, FIRST_SEGMENT_CHARS), FIRST_SEGMENT_CHARS)
        if (head.size <= 1) return segments
        // Gom phần còn lại của đoạn đầu với đoạn sau cho khỏi sinh đoạn lẻ.
        val rest = pack(head.drop(1) + segments.drop(1), maxChars)
        return listOf(head[0]) + rest
    }

    private fun atomizeAll(text: String, maxChars: Int): List<String> =
        text.split(sentenceEnd).map { it.trim() }.filter { it.isNotEmpty() }
            .flatMap { atomize(it, maxChars) }

    private fun atomize(text: String, maxChars: Int): List<String> {
        val t = text.trim()
        if (t.isEmpty()) return emptyList()
        if (t.length <= maxChars) return listOf(t)

        val commaParts = t.split(commaSplit).map { it.trim() }.filter { it.isNotEmpty() }
        if (commaParts.size > 1) return commaParts.flatMap { atomize(it, maxChars) }

        if (t.contains(' ')) {
            val out = mutableListOf<String>()
            for (piece in pack(t.split(Regex("\\s+")), maxChars)) {
                if (piece.length <= maxChars) out += piece else out += piece.chunked(maxChars)
            }
            return out
        }
        return t.chunked(maxChars)
    }

    private fun pack(pieces: List<String>, maxChars: Int): List<String> {
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        for (p in pieces) {
            if (cur.isNotEmpty() && cur.length + 1 + p.length > maxChars) {
                out += cur.toString()
                cur.setLength(0)
            }
            if (cur.isNotEmpty()) cur.append(' ')
            cur.append(p)
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }
}
