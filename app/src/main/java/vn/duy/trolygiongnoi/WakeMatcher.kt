package vn.duy.trolygiongnoi

/**
 * Tìm tiếng gọi "Elantra" trong câu mà bộ nghe tiếng Việt viết ra.
 * Người Việt đọc "Elantra" thành "ê lan tra", "e lăng cha", "en lan trà"..., nên so theo âm:
 * bỏ dấu, gộp các âm hay lẫn (tr = ch, ng/nh cuối = n, d/gi/v = z...), rồi so theo cấu trúc [ê/anh] + [lan/lên] + [tra/cha].
 * Cộng thêm những cách viết riêng đã học từ giọng anh lúc huấn luyện.
 */
object WakeMatcher {

    data class Hit(val start: Int, val end: Int, val stop: Boolean, val command: String)

    private val FILLER = setOf("oi", "nay", "hey", "he", "hay", "ey", "a", "e", "wake", "uk", "up", "ap", "op", "nhe", "nha", "di")
    private val STOP_WORDS = setOf("tat", "stop", "sop", "top", "xop", "dung", "thoi", "im", "huy", "nghi")

    /** Chuẩn hoá một tiếng theo âm. */
    fun phon(word: String): String {
        var w = Assistant.fold(word.lowercase()).replace(Regex("[^a-z]"), "")
        if (w.isEmpty()) return w
        w = w.replace(Regex("^tr"), "ch").replace(Regex("^(gi|d|v|r)"), "z").replace(Regex("^(c|q)(?!h)"), "k")
            .replace(Regex("^ngh"), "ng").replace(Regex("^gh"), "g").replace(Regex("^ph"), "f")
            .replace(Regex("(ng|nh)$"), "n").replace(Regex("c$|ch$"), "k").replace(Regex("^k(?=h)"), "k")
            .replace("y", "i")
        return w
    }

    private fun dist(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev = d[0]; d[0] = i
            for (j in 1..b.length) {
                val t = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = t
            }
        }
        return d[b.length]
    }

    // Cấu trúc âm của "Elantra" khi người Việt đọc: [ê/e/en/anh/i…] + [lan/len/lăn/lam…] + [tra/cha/ta/trà…]
    private val HEAD = Regex("^(e|en|em|el|i|in|an|a|ai|ay|ei|he|hey|di|thi|nay|ni|li)$")
    private val MID = Regex("^l[aeo]n?m?$|^lan$|^len$|^lam$|^lem$")
    private val TAIL = Regex("^(cha|chan|ta|tan|za|da|ra)$")
    private val ONE = Regex("^(e|en|an|a|i)?l[ae][nm]?(ch|t|d|z)?r?a$")

    private fun isName(syl: List<String>, aliases: Set<String>): Boolean {
        val joined = syl.joinToString("")
        if (joined in aliases) return true
        return when (syl.size) {
            1 -> joined.length >= 5 && ONE.matches(joined)
            2 -> MID.matches(syl[0]) && TAIL.matches(syl[1]) ||
                (HEAD.matches(syl[0]) && Regex("^l[ae]n?(ch|t|d|z)?r?a$").matches(syl[1])) // "e lantra", "anh lăntra"
            3 -> HEAD.matches(syl[0]) && MID.matches(syl[1]) && TAIL.matches(syl[2])
            else -> false
        }
    }

    /** Trả về vị trí tên trong câu (theo số từ), có phải lệnh dừng không, và phần lệnh nói tiếp sau tên. */
    fun find(text: String, aliases: Set<String> = emptySet()): Hit? {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return null
        val ph = words.map { phon(it) }
        for (len in 3 downTo 1) {
            for (i in 0..ph.size - len) {
                val syl = ph.subList(i, i + len)
                if (!isName(syl, aliases)) continue
                val end = i + len
                val before = ph.subList(maxOf(0, i - 2), i)
                val after = ph.subList(end, minOf(ph.size, end + 2))
                val stop = before.any { it in STOP_WORDS } || after.any { it in STOP_WORDS }
                var k = end
                while (k < words.size && ph[k] in FILLER) k++
                val command = words.subList(k, words.size).joinToString(" ").trim(',', '.', ' ')
                return Hit(i, end, stop, command)
            }
        }
        return null
    }

    /** Lúc huấn luyện: rút ra cách viết tên trong câu gọi, bỏ các từ đệm, để nhận chuẩn hơn lần sau. */
    fun learnAlias(transcript: String): String? {
        val ph = transcript.trim().split(Regex("\\s+")).map { phon(it) }.filter { it.isNotEmpty() && it !in FILLER && it !in STOP_WORDS }
        val core = ph.take(3)
        if (core.isEmpty()) return null
        val joined = core.joinToString("")
        return joined.takeIf { it.length in 4..14 }
    }
}
