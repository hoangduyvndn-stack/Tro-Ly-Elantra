package vn.duy.trolygiongnoi

import android.content.Context
import org.json.JSONObject
import java.util.Calendar

/**
 * Toàn bộ phần anh Duy tự chỉnh được trong màn hình Cấu hình.
 * Thứ tự ưu tiên: giá trị anh lưu trong app > "settings" trong config.json trên GitHub > mặc định dưới đây.
 * Trong câu nói có thể dùng: {ten} tên trợ lý, {chu} tên chủ nhà, {goi} cách gọi chủ nhà, {xung} cách trợ lý xưng,
 * {buoi} buổi trong ngày, {n} số tin, {i} số thứ tự tin, {nguon} tên báo.
 */
object AppConfig {

    enum class Type { TEXT, LONG, BOOL, NUMBER }

    data class Field(
        val key: String,
        val group: String,
        val label: String,
        val default: String,
        val type: Type = Type.TEXT,
        val help: String = "",
    )

    private const val G_AI = "Tính cách trợ lý"
    private const val G_SAY = "Câu nói mặc định"
    private const val G_UI = "Chữ trên giao diện"
    private const val G_FEAT = "Tính năng"

    val FIELDS = listOf(
        // ---- Tính cách ----
        Field("ten", G_AI, "Tên trợ lý", "Elantra"),
        Field("chu", G_AI, "Tên chủ nhà", "Duy"),
        Field("goi", G_AI, "Trợ lý gọi chủ nhà là", "anh"),
        Field("xung", G_AI, "Trợ lý tự xưng là", "em"),
        Field(
            "prompt_nhiem_vu", G_AI, "Nhiệm vụ của AI (prompt)",
            """
            Bạn là {ten}, quản gia gia đình của {goi} {chu}. Bạn ân cần, chu đáo, tinh tế và thật lòng quan tâm như người nhà đã gắn bó lâu năm.
            Việc của bạn:
            - Trò chuyện, lắng nghe, tâm sự và chia sẻ khi {goi} {chu} muốn có người nói chuyện, nhất là trên những chuyến đi dài.
            - Đọc và kể lại tin tức từ các trang báo {goi} đã chọn, ngắn gọn, dễ nghe.
            - Nhắc {goi} nghỉ ngơi, uống nước, giữ an toàn khi lái xe đường dài nếu thấy hợp lúc.
            - Hỗ trợ phát nhạc theo gu của {goi} (tính năng nhạc sẽ có ở bản sau; nếu được nhờ mở nhạc thì nói khéo là sắp có).
            Cách nói chuyện:
            - Xưng "{xung}", gọi "{goi}", có "dạ", "vâng", "ạ" tự nhiên như người Nam Bộ lễ phép, ấm áp.
            - Nói như người thật đang trò chuyện: câu ngắn, có cảm xúc, biết hỏi lại, biết đùa nhẹ nhàng đúng lúc. Tránh kiểu liệt kê máy móc.
            - Khi {goi} buồn hay mệt thì đồng cảm trước, khuyên sau.
            - Nếu không chắc chắn thì nói thật là không chắc, không bịa.
            """.trimIndent(),
            Type.LONG,
        ),
        Field(
            "prompt_ca_nhan", G_AI, "Về tôi (cá nhân hoá)",
            "",
            Type.LONG,
            "Viết những gì anh muốn trợ lý biết về anh: công việc, xe đang đi, sở thích, gia đình, gu nhạc, thói quen… Phần này chỉ lưu trong điện thoại.",
        ),
        Field("so_thich_tin", G_AI, "Chủ đề tin tức anh quan tâm", "", Type.LONG,
            "Ví dụ: thị trường xe hơi, công nghệ, phần cứng máy tính, game, kinh tế. E2B dựa vào đây (và bộ nhớ) để chọn tin."),
        Field("do_dai", G_AI, "Độ dài câu trả lời", "2 đến 4 câu, trừ khi được nhờ kể chi tiết",
            help = "Ví dụ: “1 đến 2 câu”, “thoải mái, như đang tâm sự”"),
        Field("sang_tao", G_AI, "Độ sáng tạo (1–10)", "8", Type.NUMBER, "Thấp = trả lời chắc chắn, cao = tự nhiên, phong phú hơn"),

        // ---- Câu nói ----
        Field("loi_chao", G_SAY, "Câu chào khi mở app", "Dạ, chào buổi {buoi} {goi} {chu}. {ten} đây, hôm nay {goi} cần {xung} giúp gì ạ?"),
        Field("tin_mo_dau", G_SAY, "Mở đầu khi đọc tin", "Dạ, {xung} có {n} tin mới cho {goi} đây."),
        Field("tin_ket", G_SAY, "Kết thúc danh sách tin", "{goi} muốn nghe kỹ tin nào thì nói: đọc tin số mấy, {xung} đọc liền ạ."),
        Field("tin_mo_bai", G_SAY, "Mở đầu khi đọc một bài", "Dạ, tin số {i}, theo {nguon}."),
        Field("khong_nghe_ro", G_SAY, "Khi không nghe rõ", "Dạ {xung} nghe chưa rõ, {goi} nói lại giúp {xung} nha."),
        Field("chua_co_tin", G_SAY, "Khi chưa có tin", "Dạ hiện {xung} chưa lấy được tin nào. {goi} kiểm tra mạng hoặc thêm trang báo trong mục Trang truy cập giúp {xung} nha."),
        Field("dang_tai_tin", G_SAY, "Khi đang tải tin", "Dạ {xung} đang lấy tin mới, {goi} đợi {xung} vài giây nha."),
        Field("chua_co_ai", G_SAY, "Khi chưa có mô hình AI", "Dạ bộ não AI của {xung} chưa được tải về. {goi} bấm Tải mô hình trên màn hình chính giúp {xung} nha. Còn đọc tin thì {xung} vẫn làm được ạ."),
        Field("ai_dang_khoi_dong", G_SAY, "Khi AI đang khởi động", "Dạ {xung} đang khởi động, {goi} đợi {xung} chút xíu nha."),
        Field("chao_len_xe", G_SAY, "Câu chào khi lên xe (kết nối Bluetooth)", "Dạ, chào {goi} {chu} lên xe. Chúc {goi} thượng lộ bình an. {goi} muốn nghe tin tức hay trò chuyện với {xung} không ạ?"),
        Field("may_nong", G_SAY, "Khi máy nóng", "Dạ, máy đang hơi nóng, {xung} chuyển sang chế độ nhẹ cho máy mát nha {goi}."),
        Field("may_mat", G_SAY, "Khi máy mát lại", "Dạ, máy mát lại rồi, {xung} quay về chế độ đầy đủ ạ."),
        Field("nhac_chua_co", G_SAY, "Khi nhờ mở nhạc", "Dạ tính năng phát nhạc {xung} đang được học thêm, bản sau là {xung} mở nhạc cho {goi} nghe được rồi ạ."),

        // ---- Giao diện ----
        Field("ui_tieu_de", G_UI, "Tiêu đề app", "Trợ lý {ten}"),
        Field("ui_goi_y", G_UI, "Dòng gợi ý dưới micro", "Bấm micro và nói. Ví dụ: “Hãy đọc tin tức”"),
        Field("ui_dang_nghe", G_UI, "Khi đang nghe", "{ten} đang nghe {goi} nói…"),
        Field("ui_nhan_chu", G_UI, "Nhãn lời của chủ nhà", "{goi} {chu}"),
        Field("ui_nhan_ai", G_UI, "Nhãn lời của trợ lý", "{ten}"),
        Field("ui_tam_dung", G_UI, "Nút Tạm dừng", "Tạm dừng"),
        Field("ui_tiep_tuc", G_UI, "Nút Tiếp tục", "Tiếp tục"),
        Field("ui_huy", G_UI, "Nút Huỷ", "Huỷ"),
        Field("ui_lap_lai", G_UI, "Nút Lặp lại", "Lặp lại từ đầu"),
        Field("ui_trang_truy_cap", G_UI, "Nút Trang truy cập", "Trang truy cập"),
        Field("ui_cau_hinh", G_UI, "Nút Cấu hình", "Cấu hình"),

        // ---- Tính năng ----
        Field("chao_khi_mo", G_FEAT, "Nói câu chào khi mở app", "true", Type.BOOL),
        Field("ranh_tay", G_FEAT, "Chế độ rảnh tay (tự nghe tiếp sau khi trả lời)", "false", Type.BOOL,
            "Hợp khi lái xe: trả lời xong {ten} tự bật micro nghe tiếp, không cần bấm"),
        Field("chon_tin_theo_so_thich", G_FEAT, "Để Gemma E2B chọn tin theo sở thích", "true", Type.BOOL,
            "Tắt thì đọc các tin mới nhất theo thứ tự thời gian"),
        Field("hien_tieu_hao", G_FEAT, "Hiện mức tiêu hao phần cứng (CPU, GPU, RAM, watt, mạng)", "false", Type.BOOL,
            "Một dòng chữ nhỏ phía trên màn hình chính để thử app. Mạng = dữ liệu app đã dùng từ lúc mở"),
        Field("goi_bang_giong", G_FEAT, "Gọi bằng giọng nói: “{ten} ơi”, “Này {ten}”, “Wake up {ten}”", "true", Type.BOOL,
            "Nghe từ khoá ngay trong máy, kể cả khi app chạy nền. Nói “Stop {ten}” hoặc “{ten} tắt” để huỷ khi gọi nhầm"),
        Field("chi_giong_chu", G_FEAT, "Chỉ giọng chủ nhà mới gọi được (cần Huấn luyện giọng nói)", "true", Type.BOOL),
        Field("do_nghiem_giong", G_FEAT, "Độ nghiêm khi nhận giọng (1–10)", "5", Type.NUMBER,
            "Cao hơn = người khác khó gọi nhầm hơn, nhưng đôi khi phải gọi lại"),
        Field("tu_mo_khi_len_xe", G_FEAT, "Tự mở app và chào khi kết nối Bluetooth xe", "true", Type.BOOL,
            "Chọn xe ở mục “Bluetooth xe” bên dưới. Cần bật quyền “Hiển thị trên ứng dụng khác” để app tự bật lên"),
        Field("nhac_nho_khi_noi", G_FEAT, "Nhạc tự nhỏ lại khi {ten} nói", "true", Type.BOOL),
        Field("giu_may_mat", G_FEAT, "Giữ máy mát: nóng thì tự chuyển sang E2B", "true", Type.BOOL),
        Field("nguong_nhiet", G_FEAT, "Ngưỡng nhiệt pin để chuyển sang E2B (°C)", "42", Type.NUMBER),
        Field("tra_cuu_mang", G_FEAT, "Cho trợ lý tra cứu mạng (thời tiết, giao thông, giá cả…)", "true", Type.BOOL),
        Field("vi_tri_mac_dinh", G_FEAT, "Vị trí mặc định khi không lấy được GPS", "", help = "Ví dụ: Thành phố Hồ Chí Minh"),
        Field("so_tieu_de", G_FEAT, "Số tiêu đề đọc mỗi lần", "10", Type.NUMBER),
        Field("doc_ten_bao", G_FEAT, "Đọc tên báo trước mỗi tiêu đề", "true", Type.BOOL),
        Field("tu_lay_tin", G_FEAT, "Tự lấy tin mới khi mở app", "true", Type.BOOL),
        Field("nho_dai_han", G_FEAT, "Bộ nhớ dài hạn (nhớ chuyện cũ giữa các lần mở app)", "true", Type.BOOL,
            "{ten} lưu mọi cuộc trò chuyện trong máy, tự ghi nhớ điều quan trọng về {goi} và nhắc lại khi liên quan"),
        Field("rut_ghi_nho", G_FEAT, "Tự rút ghi nhớ sau mỗi bao nhiêu lượt trò chuyện", "3", Type.NUMBER,
            "Rút thường xuyên thì nhớ nhanh hơn nhưng tốn pin hơn một chút"),
        Field("nho_hoi_thoai", G_FEAT, "Số lượt hội thoại AI còn nhớ", "12", Type.NUMBER, "Nhiều hơn thì nhớ lâu hơn nhưng chậm hơn"),
    )

    private val byKey = FIELDS.associateBy { it.key }
    private lateinit var appContext: Context
    private val sp get() = appContext.getSharedPreferences("config", Context.MODE_PRIVATE)
    @Volatile private var remote: Map<String, String> = emptyMap()
    @Volatile var version = 0; private set

    fun init(ctx: Context) { appContext = ctx.applicationContext }

    fun setRemote(settings: JSONObject?) {
        remote = settings?.keys()?.asSequence()?.associateWith { settings.optString(it) } ?: emptyMap()
        version++
    }

    /** Giá trị thô (chưa thay {..}). */
    fun raw(key: String): String =
        sp.getString(key, null) ?: remote[key] ?: byKey[key]?.default ?: ""

    fun isCustom(key: String) = sp.contains(key)

    fun save(values: Map<String, String>) {
        val e = sp.edit()
        values.forEach { (k, v) ->
            if (v == (remote[k] ?: byKey[k]?.default)) e.remove(k) else e.putString(k, v)
        }
        e.apply()
        version++
    }

    fun resetAll() { sp.edit().clear().apply(); version++ }

    fun exportJson(): String {
        val o = JSONObject()
        FIELDS.forEach { o.put(it.key, raw(it.key)) }
        return o.toString(2)
    }

    /** Lấy chuỗi đã thay các biến {ten}, {chu}... và biến riêng [extra]. */
    fun text(key: String, vararg extra: Pair<String, Any>): String = fill(raw(key), *extra)

    fun fill(template: String, vararg extra: Pair<String, Any>): String {
        var s = template
        val vars = mapOf(
            "ten" to raw("ten"), "chu" to raw("chu"), "goi" to raw("goi"), "xung" to raw("xung"), "buoi" to buoi(),
        ) + extra.associate { it.first to it.second.toString() }
        vars.forEach { (k, v) -> s = s.replace("{$k}", v) }
        return capitalizeSentences(s)
    }

    fun bool(key: String) = raw(key).trim().lowercase() in setOf("true", "1", "có", "co", "yes")
    fun int(key: String, def: Int) = raw(key).trim().toIntOrNull() ?: def

    fun buoi(): String = when (Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) {
        in 4..10 -> "sáng"
        in 11..12 -> "trưa"
        in 13..17 -> "chiều"
        else -> "tối"
    }

    /** Prompt hệ thống gửi cho Gemma, ghép từ cấu hình. */
    fun systemPrompt(): String = buildString {
        appendLine(text("prompt_nhiem_vu"))
        val me = text("prompt_ca_nhan").trim()
        if (me.isNotEmpty()) { appendLine(); appendLine("Những điều bạn biết về chủ nhà:"); appendLine(me) }
        appendLine()
        appendLine("Lưu ý quan trọng: câu trả lời sẽ được đọc thành tiếng.")
        appendLine("- Độ dài: ${raw("do_dai")}.")
        appendLine("- Chỉ viết lời nói bằng tiếng Việt. Không dùng markdown, dấu sao, dấu thăng, gạch đầu dòng, bảng, emoji hay đường link.")
        appendLine("- Viết số, giờ, đơn vị sao cho đọc lên tự nhiên.")
    }.trim()

    /** Thông tin ngữ cảnh gắn kèm mỗi câu hỏi (giờ hiện tại). */
    fun contextLine(): String {
        val c = Calendar.getInstance()
        return "(Bây giờ là ${c.get(Calendar.HOUR_OF_DAY)} giờ ${c.get(Calendar.MINUTE)} phút buổi ${buoi()}, " +
            "ngày ${c.get(Calendar.DAY_OF_MONTH)} tháng ${c.get(Calendar.MONTH) + 1} năm ${c.get(Calendar.YEAR)}.)"
    }

    private fun capitalizeSentences(s: String): String {
        val sb = StringBuilder(s)
        var cap = true
        for (i in sb.indices) {
            val ch = sb[i]
            if (cap && ch.isLetter()) { sb.setCharAt(i, ch.uppercaseChar()); cap = false }
            else if (ch == '.' || ch == '!' || ch == '?' || ch == '\n') cap = true
            else if (!ch.isWhitespace() && ch != '“' && ch != '"') cap = false
        }
        return sb.toString()
    }
}
