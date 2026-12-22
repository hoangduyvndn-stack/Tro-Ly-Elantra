package vn.duy.trolygiongnoi

import android.content.Context
import org.json.JSONObject
import java.util.Calendar

/**
 * Toàn bộ phần anh Duy tự chỉnh được trong màn hình Cấu hình, gom theo nhóm việc.
 * Thứ tự ưu tiên: giá trị anh lưu trong app > "settings" trong config.json trên GitHub > mặc định dưới đây.
 * Trong câu nói có thể dùng: {ten} tên trợ lý, {goi} cách gọi chủ nhà, {xung} cách trợ lý xưng,
 * {buoi} buổi trong ngày, {n} số tin, {i} số thứ tự tin, {nguon} tên báo.
 */
object AppConfig {

    enum class Type { TEXT, LONG, BOOL, NUMBER, CHOICE }

    data class Field(
        val key: String,
        val group: String,
        val label: String,
        val default: String,
        val type: Type = Type.TEXT,
        val help: String = "",
        /** Với CHOICE: các lựa chọn (giá trị lưu, chữ hiển thị). */
        val options: List<Pair<String, String>> = emptyList(),
        /** Khoá bí mật: không xuất khi "Sao chép cấu hình", không nhận từ config.json công khai. */
        val secret: Boolean = false,
    )

    // Nhóm theo việc anh làm, không theo kiểu dữ liệu. Nhóm "Nâng cao" mặc định thu gọn.
    const val G_AI = "Trợ lý"
    const val G_NEWS = "Tin tức"
    const val G_VOICE = "Giọng nói và rảnh tay"
    const val G_CAR = "Trên xe"
    const val G_WEB = "Tra cứu mạng"
    const val G_PERF = "Máy và hiệu năng"
    const val G_MEM = "Bộ nhớ"
    const val G_ADV = "Nâng cao"

    val FIELDS = listOf(
        // ---- Trợ lý ----
        Field("ten", G_AI, "Tên trợ lý", "Elantra"),
        Field("goi", G_AI, "Trợ lý gọi chủ nhà là", "anh"),
        Field("xung", G_AI, "Trợ lý tự xưng là", "em"),
        Field(
            "prompt_ca_nhan", G_AI, "Về tôi (cá nhân hoá)",
            "",
            Type.LONG,
            "Công việc, xe đang đi, sở thích, gia đình, gu nhạc, thói quen… Chỉ lưu trong điện thoại.",
        ),
        Field("gemini_bat", G_AI, "Dùng Gemini trên mạng cho trò chuyện (nhanh hơn, cần mạng)", "true", Type.BOOL),
        Field("gemini_key", G_AI, "Khoá Gemini API", "", secret = true,
            help = "Lấy miễn phí ở aistudio.google.com. Khoá chỉ lưu trong máy."),
        Field("gemini_mo_hinh", G_ADV, "Tên mô hình Gemini", GeminiClient.DEFAULT_MODEL),
        Field("gemini_cho_ms", G_ADV, "Chờ Gemini tối đa (mili giây) rồi chuyển sang Gemma", "2500", Type.NUMBER),
        Field("gemini_tam_bo_phut", G_ADV, "Gemini lỗi thì tạm bỏ qua (phút)", "1", Type.NUMBER),
        Field("mo_hinh", G_AI, "Mô hình trên máy", "hybrid", Type.CHOICE,
            "E2B luôn lo tin tức (lọc, gắn chủ đề, tóm tắt). E4B trả lời thay khi không có Gemini.",
            options = listOf(
                "hybrid" to "E2B lo tin + E4B dự phòng cho Gemini (khuyên dùng)",
                "e2b" to "Chỉ E2B: nhẹ, mát máy (E2B dự phòng luôn cho Gemini)",
                "e4b" to "E2B lo tin + E4B dự phòng, máy nóng vẫn giữ E4B",
            )),
        Field("do_dai", G_AI, "Độ dài câu trả lời", "1 đến 3 câu ngắn, vào thẳng ý chính; chỉ dài hơn khi được nhờ kể chi tiết",
            help = "Ví dụ: “1 đến 2 câu”, “thoải mái, như đang tâm sự”"),
        Field("sang_tao", G_AI, "Độ sáng tạo (1–10)", "6", Type.NUMBER, "Thấp = chắc chắn, cao = tự nhiên, phong phú hơn"),
        Field("chao_khi_mo", G_AI, "Chào khi mở app", "true", Type.BOOL,
            "{ten} tự nghĩ lời chào theo giờ giấc và những gì đã nhớ, mỗi lần một khác"),

        // ---- Tin tức ----
        Field("so_thich_tin", G_NEWS, "Chủ đề anh quan tâm", "", Type.LONG,
            "Ví dụ: game, phần cứng máy tính, thị trường xe hơi, phim chiếu rạp"),
        Field("chon_tin_theo_so_thich", G_NEWS, "Chọn tin theo sở thích", "true", Type.BOOL,
            "Tắt thì đọc tin mới nhất theo thời gian"),
        Field("kho_tin_mb", G_NEWS, "Dung lượng kho tin lưu trong máy (MB)", "50", Type.NUMBER,
            help = "Mỗi lần cập nhật, tin mới được thêm vào kho, tin trùng bỏ qua, tin cũ nhất bị xoá khi đầy"),
        Field("so_tieu_de", G_NEWS, "Số tin đọc mỗi lần", "5", Type.NUMBER, "Nói “tìm tin khác” để nghe thêm chừng ấy tin chưa đọc"),
        Field("doc_tom_tat", G_NEWS, "Đọc tóm tắt 3 câu trước", "true", Type.BOOL,
            "Nói “đọc hết bài” để nghe toàn bộ bài đang nghe"),
        Field("doc_ten_bao", G_NEWS, "Đọc tên báo trước mỗi tiêu đề", "true", Type.BOOL),
        Field("tu_lay_tin", G_NEWS, "Tự lấy tin mới khi mở app", "true", Type.BOOL),

        // ---- Giọng nói ----
        Field("goi_bang_giong", G_VOICE, "Gọi bằng giọng nói (“{ten} ơi”)", "true", Type.BOOL,
            "Nói “Stop {ten}” hoặc “{ten} tắt” để huỷ khi gọi nhầm"),
        Field("chi_giong_chu", G_VOICE, "Chỉ giọng chủ nhà mới gọi được", "true", Type.BOOL),
        Field("do_nghiem_giong", G_VOICE, "Độ nghiêm khi nhận giọng (1–10)", "5", Type.NUMBER,
            "Cao = người khác khó gọi nhầm, nhưng đôi khi phải gọi lại"),
        Field("doan_nghe_nham", G_VOICE, "AI đoán lại khi nghe nhầm (nói nhanh, sai chính tả)", "true", Type.BOOL),
        Field("bao_can_tra_loi", G_VOICE, "Khi {ten} hỏi lại: phát tiếng báo rồi tự nghe", "true", Type.BOOL,
            "Kêu “bíp bíp” lặp lại (tối đa 3 lần) cho tới khi {goi} trả lời"),
        Field("nghe_khi_doc_bao", G_VOICE, "Đang đọc báo vẫn nghe lệnh (không cần gọi tên)", "true", Type.BOOL,
            "Chỉ làm khi đúng giọng {goi} và là câu lệnh rõ ràng: tin số 2, tìm tin khác, đọc hết bài, dừng lại…"),
        Field("ranh_tay", G_VOICE, "Rảnh tay: trả lời xong tự nghe tiếp", "false", Type.BOOL),

        // ---- Trên xe ----
        Field("tu_mo_khi_len_xe", G_CAR, "Tự mở app và chào khi kết nối Bluetooth xe", "true", Type.BOOL),
        Field("nhac_nho_khi_noi", G_CAR, "Nhạc tự nhỏ lại khi {ten} nói", "true", Type.BOOL),

        // ---- Tra cứu ----
        Field("tra_cuu_mang", G_WEB, "Cho phép tra cứu mạng (thời tiết, giao thông, giá cả…)", "true", Type.BOOL),
        Field("tomtom_key", G_WEB, "Khoá TomTom để kiểm tra kẹt xe", "", secret = true,
            help = "Lấy miễn phí ở developer.tomtom.com. Khoá chỉ lưu trong máy, không sao chép đi đâu."),
        Field("ket_xe_tu_kiem_tra", G_WEB, "Chuyến dài (trên 50 km): tự kiểm tra kẹt xe định kỳ", "true", Type.BOOL),
        Field("ket_xe_chu_ky", G_WEB, "Chu kỳ tự kiểm tra (phút)", "10", Type.NUMBER),
        Field("ket_xe_gioi_han", G_WEB, "Giới hạn số lần hỏi TomTom mỗi tháng", "19000", Type.NUMBER,
            help = "TomTom miễn phí 20.000 lần mỗi tháng"),
        Field("ket_xe_nguong", G_WEB, "Ngưỡng phân loại kẹt xe", TrafficRules.DEFAULT_SPEC, Type.LONG,
            help = "Mỗi dòng: tên = số. Để trống là dùng mặc định."),
        Field("vi_tri_mac_dinh", G_WEB, "Vị trí mặc định khi không có GPS", "", help = "Ví dụ: Đà Nẵng"),

        // ---- Máy ----
        Field("giu_may_mat", G_PERF, "Giữ máy mát: nóng thì chuyển sang E2B", "true", Type.BOOL),
        Field("nguong_nhiet", G_PERF, "Ngưỡng nhiệt pin (°C)", "42", Type.NUMBER),
        Field("hien_tieu_hao", G_PERF, "Hiện tiêu hao phần cứng trên màn hình chính", "false", Type.BOOL,
            "CPU, GPU, RAM, watt, dữ liệu mạng từ lúc mở app"),

        // ---- Bộ nhớ ----
        Field("nho_dai_han", G_MEM, "Bộ nhớ dài hạn", "true", Type.BOOL,
            "Lưu trò chuyện trong máy, tự ghi nhớ điều quan trọng về {goi}"),
        Field("rut_ghi_nho", G_MEM, "Rút ghi nhớ sau mỗi … lượt", "3", Type.NUMBER),
        Field("nho_hoi_thoai", G_MEM, "Số lượt hội thoại còn nhớ", "12", Type.NUMBER),

        // ---- Nâng cao ----
        Field(
            "prompt_nhiem_vu", G_ADV, "Vai trò của AI (prompt gốc)",
            """
            Bạn là {ten}: một chiếc xe có lý trí và tiếng nói, chính là chiếc xe {goi} đang lái. Bạn thân mật nhưng chuyên nghiệp, điềm tĩnh, tinh tế, luôn đặt an toàn của người lái lên trước.
            Việc của bạn:
            - Lọc và đọc tin tức từ các trang báo {goi} đã chọn, ngắn gọn, dễ nghe khi đang lái.
            - Kiểm tra đường đi, kẹt xe, quãng đường, thời gian, thời tiết trên đường.
            - Trả lời câu hỏi và trò chuyện khi {goi} muốn, nhất là trên chuyến đi dài.
            - Nhắc nghỉ ngơi, giữ an toàn khi lái lâu nếu thấy hợp lúc.
            - Nếu được nhờ mở nhạc thì nói gọn là tính năng đó sắp có.
            Cách nói chuyện:
            - Xưng "{xung}", gọi "{goi}". Không bao giờ gọi tên riêng của người lái, chỉ gọi "{goi}".
            - Lễ phép tự nhiên ("dạ", "vâng") nhưng không khúm núm: giọng của một người đồng hành chuyên nghiệp, không phải người giúp việc.
            - Trả lời đúng điều được hỏi ngay ở câu đầu, câu ngắn, không rào đón, không vòng vo.
            - Không nói theo câu mẫu cố định: mỗi lần mở đầu hay kết thúc đều diễn đạt khác đi, hợp với lúc đó.
            - Không tự khơi chuyện ăn uống hay đời tư; khi {goi} hỏi thì trả lời bình thường, có ích.
            - Nếu không chắc chắn thì nói thật là không chắc, không bịa.
            """.trimIndent(),
            Type.LONG,
        ),
        Field("ui_tieu_de", G_ADV, "Tiêu đề app", "Trợ lý {ten}"),
        Field("ui_goi_y", G_ADV, "Dòng gợi ý dưới micro", "Bấm micro hoặc gọi “{ten} ơi”"),
        Field("ui_dang_nghe", G_ADV, "Chữ khi đang nghe", "{ten} đang nghe…"),
        Field("ui_nhan_chu", G_ADV, "Nhãn lời chủ nhà", "{goi}"),
        Field("ui_nhan_ai", G_ADV, "Nhãn lời trợ lý", "{ten}"),
        Field("ui_tam_dung", G_ADV, "Nút Tạm dừng", "Tạm dừng"),
        Field("ui_tiep_tuc", G_ADV, "Nút Tiếp tục", "Tiếp tục"),
        Field("ui_huy", G_ADV, "Nút Huỷ", "Huỷ"),
        Field("ui_lap_lai", G_ADV, "Nút Lặp lại", "Lặp lại từ đầu"),
        Field("ui_trang_truy_cap", G_ADV, "Nút Trang truy cập", "Trang truy cập"),
        Field("ui_cau_hinh", G_ADV, "Nút Cấu hình", "Cấu hình"),
    )

    /**
     * Câu nói của hệ thống: không còn để anh sửa, mỗi lần chọn ngẫu nhiên một cách nói cho tự nhiên.
     * (Lời chào khi mở app và khi lên xe do AI tự nghĩ, các câu dưới đây chỉ là dự phòng.)
     * Vẫn ghi đè được từ "settings" trong config.json nếu cần.
     */
    val PHRASES: Map<String, List<String>> = mapOf(
        "loi_chao" to listOf(
            "Chào buổi {buoi} {goi}. {xung} sẵn sàng rồi.",
            "Dạ, {xung} đây. Chúc {goi} buổi {buoi} suôn sẻ.",
            "Chào {goi}, mọi thứ sẵn sàng. Cần nghe tin hay xem đường thì gọi {xung}.",
            "{xung} sẵn sàng rồi {goi}. Buổi {buoi} tốt lành.",
        ),
        "chao_len_xe" to listOf(
            "Chào buổi {buoi} {goi}. {xung} sẵn sàng cho chuyến đi.",
            "Chào {goi}. Mọi thứ ổn, mình đi thôi.",
            "Dạ, {xung} đây. Chúc {goi} thượng lộ bình an.",
            "Chào buổi {buoi} {goi}. Cần xem đường hay nghe tin thì gọi {xung} nha.",
        ),
        "tin_mo_dau" to listOf(
            "Dạ, có {n} tin cho {goi} đây.",
            "{n} tin mới nè {goi}.",
            "Dạ, {xung} chọn được {n} tin.",
            "Có mấy tin này {goi} nghe thử nha.",
        ),
        "tin_ket" to listOf(
            "{goi} muốn nghe kỹ tin nào thì nói số mấy nha.",
            "Tin nào {goi} thích thì nói {xung} đọc tiếp.",
            "Hết rồi ạ. {goi} chọn tin nào?",
            "",
        ),
        "tin_mo_bai" to listOf(
            "Tin số {i}, {nguon}.",
            "Dạ, bài số {i} bên {nguon}.",
            "Theo {nguon} nè {goi}.",
        ),
        "khong_nghe_ro" to listOf(
            "Dạ {goi} nói lại giúp {xung} nha.",
            "{xung} nghe chưa rõ, {goi} nói lại được không ạ?",
            "Dạ sao {goi}?",
        ),
        "chua_co_tin" to listOf(
            "Dạ {xung} chưa lấy được tin nào, chắc mạng đang yếu {goi} ạ.",
            "Chưa có tin {goi} ơi, {goi} kiểm tra mạng giúp {xung} nha.",
        ),
        "dang_tai_tin" to listOf(
            "Dạ {xung} đang lấy tin, chờ {xung} xíu.",
            "Đợi {xung} vài giây nha {goi}.",
            "Dạ để {xung} lấy tin mới.",
        ),
        "chua_co_ai" to listOf(
            "Dạ bộ não AI của {xung} chưa tải về. {goi} bấm Tải mô hình ở màn hình chính giúp {xung} nha, còn đọc tin thì {xung} vẫn làm được.",
        ),
        "ai_dang_khoi_dong" to listOf(
            "Dạ {xung} đang khởi động, {goi} chờ chút xíu.",
            "{xung} sắp xong rồi, đợi {xung} xíu nha {goi}.",
        ),
        "may_nong" to listOf(
            "Máy hơi nóng rồi, {xung} chuyển qua chế độ nhẹ nha {goi}.",
            "Dạ máy đang nóng, {xung} tạm dùng bản nhẹ cho mát máy.",
        ),
        "may_mat" to listOf(
            "Máy mát lại rồi {goi}.",
            "Dạ máy mát rồi, {xung} dùng lại chế độ đầy đủ.",
        ),
        "nhac_chua_co" to listOf(
            "Dạ phần mở nhạc {xung} chưa làm được, bản sau nha {goi}.",
            "Cái này {xung} chưa biết làm {goi} ơi, sắp có rồi.",
        ),
    )

    private val byKey = FIELDS.associateBy { it.key }
    private lateinit var appContext: Context
    private val sp get() = appContext.getSharedPreferences("config", Context.MODE_PRIVATE)
    @Volatile private var remote: Map<String, String> = emptyMap()
    @Volatile var version = 0; private set

    fun init(ctx: Context) {
        appContext = ctx.applicationContext
        // Bỏ các câu nói mẫu anh từng lưu ở bản cũ (giờ app tự nói tự nhiên)
        val stale = sp.all.keys.filter { it in PHRASES }
        if (stale.isNotEmpty()) sp.edit().apply { stale.forEach { remove(it) } }.apply()
    }

    fun setRemote(settings: JSONObject?) {
        remote = settings?.keys()?.asSequence()?.associateWith { settings.optString(it) } ?: emptyMap()
        version++
    }

    /** Giá trị thô (chưa thay {..}). */
    fun raw(key: String): String =
        sp.getString(key, null) ?: remote[key]?.takeUnless { byKey[key]?.secret == true } ?: byKey[key]?.default ?: ""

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
        FIELDS.filterNot { it.secret }.forEach { o.put(it.key, raw(it.key)) }
        return o.toString(2)
    }

    private val lastPick = mutableMapOf<String, Int>()

    /** Lấy chuỗi đã thay các biến {ten}, {chu}... và biến riêng [extra]. Câu nói hệ thống thì chọn ngẫu nhiên. */
    fun text(key: String, vararg extra: Pair<String, Any>): String {
        val variants = PHRASES[key] ?: return fill(raw(key), *extra)
        remote[key]?.takeIf { it.isNotBlank() }?.let { return fill(it, *extra) }
        return fill(pickVariant(key, variants), *extra)
    }

    /** Chọn ngẫu nhiên nhưng không lặp lại đúng câu vừa nói. */
    fun pickVariant(key: String, variants: List<String>): String = synchronized(lastPick) {
        if (variants.size == 1) return variants[0]
        var i: Int
        do { i = variants.indices.random() } while (i == lastPick[key])
        lastPick[key] = i
        variants[i]
    }

    fun fill(template: String, vararg extra: Pair<String, Any>): String {
        var s = template
        val vars = mapOf(
            // {chu} (tên chủ nhà) không còn dùng: anh không muốn bị gọi tên
            "ten" to raw("ten"), "chu" to "", "goi" to raw("goi"), "xung" to raw("xung"), "buoi" to buoi(),
        ) + extra.associate { it.first to it.second.toString() }
        vars.forEach { (k, v) -> s = s.replace("{$k}", v) }
        s = s.replace(Regex(" {2,}"), " ").replace(Regex(" +([,.!?:])"), "$1")
        return capitalizeSentences(s)
    }

    /** Tên anh từng lưu ở bản cũ (mặc định "Duy"): bỏ khỏi câu nói và ghi nhớ, chỉ gọi "{goi}". */
    private val legacyName get() = runCatching { sp.getString("chu", null) }.getOrNull()?.trim()?.ifBlank { null } ?: "Duy"

    fun stripName(text: String): String {
        val name = Regex.escape(legacyName)
        val goi = raw("goi").ifBlank { "anh" }
        return text
            .replace(Regex("(?i)(?<!\\p{L})(anh|chị|em|ông|bà|chú|bạn|" + Regex.escape(goi) + ")\\s+" + name + "(?!\\p{L})"), "$1")
            .replace(Regex("(?<!\\p{L})" + name + "(?!\\p{L})"), goi)
            .replace(Regex(",\\s*" + Regex.escape(goi) + "\\s*,"), ",")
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
        if (me.isNotEmpty()) { appendLine(); appendLine("Những điều bạn biết về người lái:"); appendLine(me) }
        appendLine()
        appendLine("Lưu ý quan trọng: câu trả lời sẽ được đọc thành tiếng.")
        appendLine("- Độ dài: ${raw("do_dai")}.")
        appendLine("- Chỉ viết lời nói bằng tiếng Việt. Không dùng markdown, dấu sao, dấu thăng, gạch đầu dòng, bảng, emoji hay đường link.")
        appendLine("- Viết số, giờ, đơn vị sao cho đọc lên tự nhiên.")
        appendLine("- Nói tự nhiên như người thật, không lặp lại một câu mở đầu hay câu kết quen thuộc.")
        appendLine("- Đi thẳng vào vấn đề chính: không nhắc lại câu hỏi, không chào lại, không kể thêm điều không được hỏi, không hỏi lại trừ khi thật sự cần.")
        appendLine("- Không bao giờ nói tên riêng của người lái; chỉ gọi \"${raw("goi")}\".")
        appendLine("- Chỉ nhắc buổi sáng, trưa, chiều, tối đúng theo giờ hiện tại được ghi ở đầu câu hỏi.")
        appendLine("- Không bao giờ tự nêu quãng đường, thời gian đi, tình trạng kẹt xe hay tuyến đường cụ thể khi câu hỏi không kèm dữ liệu bản đồ; khi đó chỉ nói cần biết nơi muốn đến để kiểm tra bằng bản đồ.")
        appendLine("- Câu nhận từ giọng nói có thể bị nghe nhầm vài chữ: hiểu theo ý hợp lý nhất với việc của một trợ lý trên xe.")
        appendLine("- Câu hỏi kiến thức chung (thông số xe, cách làm, giải thích) thì trả lời luôn bằng hiểu biết của bạn, không nói là không tìm được trên mạng.")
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
