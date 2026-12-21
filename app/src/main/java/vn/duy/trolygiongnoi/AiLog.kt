package vn.duy.trolygiongnoi

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Nhật ký hoạt động để anh kiểm tra từng bước: AI nào làm việc gì, API trả về gì.
 * Mỗi dòng: thời gian, ai làm, việc gì (ngắn, ≤ 15 từ), chi tiết (dữ liệu API, thời gian chờ...).
 */
object AiLog {
    data class Entry(val at: Long, val who: String, val what: String, val detail: String)

    private const val MAX = 400
    private val items = ArrayDeque<Entry>()
    private var file: File? = null
    private val FMT = SimpleDateFormat("dd/MM HH:mm:ss", Locale.US)

    fun init(ctx: Context) {
        val f = File(ctx.filesDir, "ai_log.jsonl"); file = f
        runCatching {
            if (f.isFile) f.readLines().takeLast(MAX).forEach { l ->
                val o = JSONObject(l); items += Entry(o.optLong("t"), o.optString("w"), o.optString("a"), o.optString("d"))
            }
        }
    }

    fun add(who: String, what: String, detail: String = "") {
        val shortWhat = if (who == "Hỏi" || who == "Trả lời") what else what.split(Regex("\\s+")).take(15).joinToString(" ")
        val e = Entry(System.currentTimeMillis(), who, shortWhat, detail.take(1200))
        Log.i("AiLog", "$who: $shortWhat | $detail")
        synchronized(items) {
            items += e
            while (items.size > MAX) items.removeFirst()
        }
        runCatching {
            val f = file ?: return
            f.appendText(JSONObject().put("t", e.at).put("w", e.who).put("a", e.what).put("d", e.detail).toString() + "\n")
            if (f.length() > 400_000) f.writeText(snapshot().takeLast(MAX).joinToString("") {
                JSONObject().put("t", it.at).put("w", it.who).put("a", it.what).put("d", it.detail).toString() + "\n"
            })
        }
    }

    fun snapshot(): List<Entry> = synchronized(items) { items.toList() }

    fun clear() { synchronized(items) { items.clear() }; runCatching { file?.writeText("") } }

    private val DAY = SimpleDateFormat("dd/MM", Locale.US)
    private val HM = SimpleDateFormat("HH:mm", Locale.US)

    private fun line(e: Entry): String {
        val d = e.detail.replace("\n", " ").let { if (it.length > 220) it.take(220) + "…" else it }
        return when (e.who) {
            "Trả lời" -> "   → Trả lời: " + e.what.let { w -> (w + if (d.isNotBlank()) " $d" else "").let { if (it.length > 240) it.take(240) + "…" else it } }
            else -> "   · ${e.who}: ${e.what}" + if (d.isNotBlank()) " — $d" else ""
        }
    }

    /**
     * Gọn, dễ kiểm tra: mỗi câu anh hỏi là một khối (giờ:phút, câu hỏi, cách hiểu, từng bước, câu trả lời),
     * khối mới nhất ở trên cùng, có dòng ngày khi sang ngày khác.
     */
    fun text(withDetail: Boolean = true): String {
        val blocks = ArrayList<MutableList<Entry>>()
        for (e in snapshot()) {
            if (e.who == "Hỏi" || blocks.isEmpty()) blocks += mutableListOf(e) else blocks.last() += e
        }
        val sb = StringBuilder()
        var lastDay = ""
        for (blk in blocks.asReversed()) {
            val h = blk.first()
            val day = DAY.format(Date(h.at))
            if (day != lastDay) { sb.append("── ").append(day).append(" ──\n"); lastDay = day }
            if (h.who == "Hỏi") {
                sb.append(HM.format(Date(h.at))).append("  “").append(h.what).append("”\n")
                if (h.detail.isNotBlank()) sb.append("   · ").append(h.detail).append('\n')
                blk.drop(1).forEach { sb.append(if (withDetail) line(it) else line(it.copy(detail = ""))).append('\n') }
            } else blk.forEach { sb.append(HM.format(Date(it.at))).append(line(it).replaceFirst("   ", " ")).append('\n') }
            sb.append('\n')
        }
        return sb.toString().trimEnd()
    }
}

/** AI nào đang trả lời, để màn hình chính chỉ hiện một dòng gọn. */
object AiStatus {
    /** [main]: AI chính ("Gemini" hoặc tên Gemma). [failed]: AI chính lỗi (gạch ngang). [via]: AI đang thực sự làm việc. */
    data class S(val main: String, val failed: Boolean = false, val via: String? = null)

    private val _s = MutableStateFlow(S("Gemini"))
    val state: StateFlow<S> = _s

    fun base(app: App) = if (app.gemini.enabled) "Gemini" else nameOf(app, app.butler)

    fun nameOf(app: App, l: LlmManager) = if (l === app.llmSmart) "Gemma E4B" else "Gemma E2B"

    /** AI chính trả lời được. */
    fun ok(app: App) { _s.value = S(base(app)) }
    /** Gemini lỗi, chuyển sang [to]. */
    fun fellBack(to: String) { _s.value = S("Gemini", failed = true, via = to) }
    /** Việc đọc báo / phân tích nhanh giao cho E2B (đúng thiết kế, không phải lỗi). */
    fun delegated(app: App, to: String) {
        val cur = _s.value
        _s.value = S(base(app), failed = app.gemini.enabled && app.gemini.coolingDown && cur.failed, via = to.takeIf { it != base(app) })
    }
    fun refresh(app: App) { val c = _s.value; _s.value = c.copy(main = if (c.failed) "Gemini" else base(app)) }
}
