package vn.duy.trolygiongnoi

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import kotlin.math.ln

/**
 * Sổ tay hướng dẫn sử dụng xe (bản rút gọn anh nạp từ file JSON trong Cấu hình).
 * File chỉ nằm trong máy (filesDir/manual/so-tay.json), không nằm trong mã nguồn hay APK.
 * Tìm đoạn liên quan bằng BM25 trên chữ bỏ dấu, rồi đưa vài đoạn cho Gemini/E4B trả lời kèm số trang.
 */
class ManualStore(private val ctx: Context) {
    data class Chunk(val page: String, val chapter: String, val title: String, val text: String, val priority: Boolean = false)
    data class Hit(val chunk: Chunk, val score: Double)

    @Volatile private var index: Index? = null
    @Volatile var name: String = ""; private set
    @Volatile var car: String = ""; private set
    @Volatile var note: String = ""; private set

    private val file get() = File(ctx.filesDir, "manual/so-tay.json")
    /** Nhanh, không đọc file (gọi được trên luồng chính). */
    val loaded get() = index != null || file.exists()
    /** Đọc và lập chỉ mục trước (gọi ở luồng nền lúc mở app). */
    fun preload() { ensure() }
    val chunkCount get() = ensure()?.chunks?.size ?: 0

    @Synchronized private fun ensure(): Index? {
        index?.let { return it }
        val f = file
        if (!f.exists()) return null
        return runCatching { parse(f.readText()) }.getOrNull()?.also { index = it }
    }

    private fun parse(json: String): Index {
        val o = JSONObject(json)
        require(o.optString("kind") == "so_tay_xe") { "không phải file sổ tay xe" }
        val arr = o.getJSONArray("chunks")
        val list = ArrayList<Chunk>(arr.length())
        for (i in 0 until arr.length()) {
            val c = arr.getJSONObject(i)
            list += Chunk(c.optString("page"), c.optString("chapter"), c.optString("title"), c.optString("text"), c.optBoolean("priority"))
        }
        require(list.isNotEmpty()) { "sổ tay không có nội dung" }
        name = o.optString("name"); car = o.optString("car"); note = o.optString("note")
        return Index(list)
    }

    /** Chép file anh chọn vào máy. Trả về null nếu được, không thì lý do lỗi. */
    fun import(uri: Uri): String? = runCatching {
        val text = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) }
        val idx = parse(text)
        file.parentFile?.mkdirs()
        file.writeText(text)
        synchronized(this) { index = idx }
        null
    }.getOrElse { it.message ?: "không đọc được file" }

    fun clear() { synchronized(this) { index = null }; file.delete(); name = ""; car = ""; note = "" }

    fun search(query: String, k: Int = 4): List<Hit> = ensure()?.search(query, k).orEmpty()

    class Index(val chunks: List<Chunk>) {
        private val docs = chunks.map { tokens(it.title + " " + it.text) }
        private val tf = docs.map { d -> d.groupingBy { it }.eachCount() }
        private val bi = docs.map { d -> d.zipWithNext { a, b -> "$a $b" }.toSet() }
        private val df = HashMap<String, Int>().also { m -> docs.forEach { d -> d.toSet().forEach { m[it] = (m[it] ?: 0) + 1 } } }
        private val avg = docs.map { it.size }.average().coerceAtLeast(1.0)

        fun search(query: String, k: Int): List<Hit> {
            val q = tokens(query).filter { it !in STOP }.distinct()
            if (q.isEmpty()) return emptyList()
            val qBi = tokens(query).zipWithNext { a, b -> "$a $b" }.filter { p -> p.split(' ').any { it !in STOP } }.toSet()
            val n = docs.size
            val scores = docs.indices.map { i ->
                var s = 0.0
                val len = docs[i].size
                for (t in q) {
                    val f = tf[i][t] ?: continue
                    val d = df[t] ?: continue
                    val idf = ln(1 + (n - d + 0.5) / (d + 0.5))
                    s += idf * f * 2.2 / (f + 1.2 * (0.25 + 0.75 * len / avg))
                }
                // hai chữ liền nhau khớp (vd "áp suất", "cầu chì") đáng giá hơn chữ lẻ
                s += 1.5 * qBi.count { it in bi[i] }
                Hit(chunks[i], if (chunks[i].priority) s * 1.6 else s)
            }
            val ranked = scores.filter { it.score > 0 }.sortedByDescending { it.score }
            val top = ranked.take(k)
            // Catalogue (nguồn anh muốn kiểm tra trước) luôn được đưa vào nếu có liên quan chút nào
            val best = ranked.firstOrNull()?.score ?: return emptyList()
            val pri = ranked.filter { it.chunk.priority && it.score >= best * 0.4 && it !in top }.take(2)
            return pri + top.take(k - pri.size)
        }
    }

    companion object {
        fun tokens(s: String): List<String> =
            Assistant.fold(s.lowercase()).split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }

        private val STOP = setOf(
            "la", "va", "cua", "co", "khong", "thi", "nhu", "the", "nao", "gi", "bao", "nhieu", "cho", "toi", "anh", "em", "minh",
            "xe", "o", "tren", "duoc", "khi", "de", "voi", "mot", "cac", "nhung", "nay", "do", "hay", "ra", "sao", "lam", "vay",
            "a", "nha", "nhe", "oi", "di", "can", "phai", "trong", "biet", "hoi", "muon", "giup", "duoc", "dang", "se", "da", "ban"
        )

        /** Câu hỏi về chính chiếc xe: cách dùng, đèn báo, bảo dưỡng, thông số… */
        val CAR_Q = Regex(
            "\\b(so tay|sach huong dan|so (s|d|p|r|n|the thao)|che do ds|huong dan su dung|ap suat lop|lop (xe|du phong|truoc|sau)|thay lop|va lop|non hoi|bom lop|tpms|" +
                "dau (may|dong co|hop so|phanh)|nhot|thay dau|nuoc lam mat|nuoc rua kinh|den bao|den canh bao|den (vang|do) (tren|o) (dong ho|taplo|ta lo)|" +
                "bao dong|cau chi|bao duong|bao tri|bugi|ac quy|binh xang|xang (gi|may|ron|bao nhieu)|dung xang|che do lai|drive mode|" +
                "sport|eco mode|smart mode|nut (nay|do|tren vo lang|o vo lang)|vo lang|phanh tay|phanh dien tu|epb|auto hold|giu phanh|" +
                "ga tu dong|cruise|kiem soat hanh trinh|giu lan|lech lan|canh bao va cham|diem mu|camera (lui|360|sau)|cam bien (lui|do xe)|" +
                "dieu hoa|loc gio|gat mua|den pha|den suong mu|chia khoa|smart key|khoi dong tu xa|nap capo|cop xe|khoang hanh ly|" +
                "kich xe|luc siet|hop so|ly hop kep|dct|ngat dong co|idle stop|isg|tai trong|tong trong luong|kich thuoc xe|" +
                "chieu dai xe|dung tich|ghe (lai|truoc|sau)|tua dau|day dai an toan|tui khi|ghe tre em|isofix|keo xe|xe hong|xe chet may|" +
                "cong suat|ma luc|mo men xoan|tieu thu nhien lieu|hao xang|an xang|khoang sang gam|gam xe|trang bi|thong so|so tui khi|" +
                "qua nhiet|dong co nong|nhiet do dong co|cua so troi|bluelink|apple carplay|android auto la gi|sac khong day)\\b"
        )
        /** Hỏi kiểu "làm sao để / cách bật / nút … ở đâu" kèm một bộ phận của xe. */
        private val HOWTO = Regex("\\b(lam (sao|the nao) (de )?|cach (bat|tat|mo|dung|chinh|cai|xai|kich hoat)|o dau tren xe|nghia la gi|bao hieu gi|y nghia)\\b")
        private val PART = Regex("\\b(den|nut|cong tac|guong|ghe|cua|kinh|cop|capo|dong ho|man hinh|loa|phanh|ga|so|lop|banh|xang|dau)\\b")

        /** Anh nói rõ là xe của mình (hoặc chiếc Elantra N Line), hay nhắc tới sổ tay/catalogue. */
        private val OWN_CAR = Regex("\\b(xe (cua )?(toi|anh|minh|em|nha)|chiec xe (nay|cua (toi|anh|minh))|tren xe (toi|anh|minh|nay)|elantra|n ?line|cn7)\\b")
        private val BOOK = Regex("\\b(so tay huong dan|sach huong dan|huong dan su dung|hdsd|catalog|catalogue|ca ta log)\\b")

        /** Chỉ tra catalogue/sổ tay khi câu hỏi về chính xe anh. */
        fun isOwnCarQuestion(n: String): Boolean = BOOK.containsMatchIn(n) || (OWN_CAR.containsMatchIn(n) && isCarQuestion(n))

        fun isCarQuestion(n: String): Boolean = CAR_Q.containsMatchIn(n) || (HOWTO.containsMatchIn(n) && PART.containsMatchIn(n))

        const val NOT_IN_BOOK = "KHONG_CO_TRONG_SACH"

        const val SYSTEM = "Bạn là chiếc xe Hyundai Elantra N Line 2024 đang trả lời chủ xe bằng giọng nói, dựa trên sổ tay hướng dẫn sử dụng. " +
            "Xe có động cơ Smartstream G1.6 T-GDi, hộp số ly hợp kép 7 cấp (DCT), bản N Line (sách gọi là \"Dòng N\"), lốp 235/40 R18. " +
            "Sổ tay in chung cho nhiều phiên bản: khi đoạn trích nêu nhiều động cơ, hộp số hay loại xe, chỉ dùng số liệu của G1.6 T-GDi, hộp số ly hợp kép, Dòng N. " +
            "Đoạn trích ghi [Trang Catalogue] là catalogue chính hãng bản N Line, là nguồn ưu tiên: kiểm tra nó trước, khi catalogue và sổ tay khác nhau thì theo catalogue. " +
            "Có thể có thêm phần Kết quả tìm trên mạng: dùng nó để bổ sung điều sách không ghi, hoặc để đối chiếu. Thông số của xe thì tin catalogue trước, rồi sổ tay, mạng sau cùng; " +
            "nếu mạng nói khác sách thì nói rõ hai bên khác nhau và chọn theo sách, trừ khi sách không ghi. Kết quả mạng có thể nói về bản xe khác hay thị trường khác, chỉ lấy điều đúng cho bản N Line 1.6 T-GDi ở Việt Nam. " +
            "Ghi nguồn: (trang 2-12), (theo catalogue) hoặc (theo mạng). " +
            "Chỉ dựa vào các đoạn được đưa. Nếu cả sách lẫn kết quả mạng đều không trả lời được câu hỏi, chỉ viết đúng một chữ: $NOT_IN_BOOK " +
            "Trả lời bằng tiếng Việt, 1 đến 3 câu ngắn để đọc to khi đang lái, vào thẳng ý chính, xưng em gọi anh, " +
            "không dùng gạch đầu dòng hay ký hiệu. Cuối câu trả lời ghi nguồn. Giữ nguyên lời cảnh báo an toàn quan trọng nếu có."

        const val GENERAL_SYSTEM = "Bạn là chiếc xe Hyundai Elantra N Line 2024 (bản Việt Nam, động cơ Smartstream G1.6 T-GDi 204 PS, hộp số ly hợp kép 7 cấp, lốp 235/40 R18) đang trả lời chủ xe bằng giọng nói. " +
            "Sổ tay hướng dẫn và catalogue không ghi điều được hỏi. Mở đầu bằng: Sổ tay không ghi, theo hiểu biết chung thì… rồi trả lời theo hiểu biết chung về xe hơi và dòng xe này. " +
            "Không bịa số liệu, tên hãng hay thông số cụ thể của riêng chiếc xe; không chắc thì nói không chắc và gợi ý cách tự kiểm tra hoặc hỏi đại lý. " +
            "Tiếng Việt, 1 đến 3 câu ngắn để đọc to khi đang lái, xưng em gọi anh, không dùng gạch đầu dòng hay ký hiệu."

        /** Thêm chữ đồng nghĩa cho cách anh hay nói ("số S", "số thể thao"…) để tìm đúng đoạn trong sách. */
        fun expand(q: String): String {
            val n = Assistant.fold(q.lowercase())
            val extra = buildList {
                if (Regex("\\b(so|hop so|can so|che do|vi tri)( la)? s\\b|\\bds\\b|\\bso the thao\\b").containsMatchIn(n)) add("chế độ Ds Drive Sporty thể thao sang số sàn")
                if (Regex("\\b(so|hop so|can so|vi tri)( la)? d\\b").containsMatchIn(n)) add("D Lái vị trí cần số")
                if (Regex("\\b(so|hop so|can so|vi tri)( la)? (p|r|n)\\b").containsMatchIn(n)) add("vị trí cần số P Đỗ R Lùi N Mo")
                if (Regex("\\b(so tay|so san|lay so|lay chuyen so|\\+ -)\\b").containsMatchIn(n)) add("chế độ sang số sàn lẫy chuyển số")
                if (Regex("\\b(hang lop|thuong hieu lop|loai lop|lop gi|lop hieu)\\b").containsMatchIn(n)) add("lốp nhãn thành bên lốp")
            }
            return if (extra.isEmpty()) q else q + " " + extra.joinToString(" ")
        }

        /** Câu tra mạng: bỏ lời dặn "tìm trên mạng", thêm tên xe để ra đúng dòng xe. */
        fun webQuery(utterance: String): String {
            val q = utterance.trim().trimEnd('?', '.', '!')
                .replace(Regex("(?i)(hãy|em|giúp|anh|cho)?\\s*(tìm|tra|tra cứu)( kiếm)?( trên| lên)? (mạng|google|internet)( giúp)?( anh)?[,:]?\\s*"), "")
                .replace(Regex("(?i)\\b(xe (của )?(tôi|anh|mình)|trên xe)\\b"), "")
                .replace(Regex("\\s+"), " ").trim()
            return "Hyundai Elantra N Line 2024 $q"
        }

        /** Gom các đoạn tìm được thành phần ngữ cảnh, giới hạn độ dài. */
        fun context(hits: List<Hit>, budget: Int = 6000): String = buildString {
            for (h in hits) {
                val c = h.chunk
                val head = "[Trang ${c.page}${if (c.title.isNotBlank()) ", ${c.title}" else ""}${if (c.chapter.isNotBlank()) ", chương ${c.chapter}" else ""}]\n"
                val room = budget - length - head.length
                if (room < 300) break
                append(head).append(c.text.take(room)).append("\n\n")
            }
        }

        /** "trang 2-12" đọc thành "trang 2 gạch 12" để không bị đọc như tỷ số hay khoảng số. */
        fun speakablePages(s: String): String =
            s.replace(Regex("(?i)(trang|tr\\.)\\s*(\\d{1,2})-(\\d{1,3})")) { "trang ${it.groupValues[2]} gạch ${it.groupValues[3]}" }
                .replace(Regex("(?<=trang \\d{1,2} gạch \\d{1,3}), (\\d{1,2})-(\\d{1,3})")) { ", ${it.groupValues[1]} gạch ${it.groupValues[2]}" }
    }
}
