package vn.duy.trolygiongnoi

import kotlin.math.roundToInt

/**
 * Bộ quy tắc phân loại kẹt xe (Duy chốt 2026-12-21). Không gọi mạng, để kiểm thử được.
 * Dữ liệu vào là các đoạn tốc độ trên tuyến (đã đổi ra mét tính từ điểm xuất phát).
 */
object TrafficRules {
    enum class Speed { NORMAL, SLOW, JAM }
    enum class Level { CLEAR, BUSY, LIGHT, HEAVY }

    /** [severe] = Vietmap ghi mức "severe" (kẹt cứng), nặng hơn "heavy". */
    data class Interval(val startM: Double, val endM: Double, val speed: Speed, val severe: Boolean = false) { val len get() = endM - startM }
    /** [severeM]: số mét kẹt cứng trong đoạn; [extraS]: riêng đoạn này làm chậm thêm bao nhiêu giây (ước tính). */
    data class Jam(val startM: Double, val endM: Double, val severeM: Double = 0.0, val extraS: Double = 0.0) {
        val len get() = endM - startM; val midM get() = (startM + endM) / 2
    }

    /** Tốc độ ước tính (km/h) ở đoạn kẹt / kẹt cứng, để tính riêng từng đoạn làm chậm bao lâu. */
    const val HEAVY_KMH = 18.0
    const val SEVERE_KMH = 9.0

    data class Verdict(
        val level: Level,
        val delayMin: Int,
        val delayPct: Int,
        val suggestDetour: Boolean,
        val totalMin: Int,
        val remainingM: Double,
        val jamsAhead: List<Jam>,
        /** Đoạn kẹt gần nhất phía trước trong bán kính cảnh báo. */
        val attention: Jam?,
        /** Đoạn cần chú ý đủ dài để báo "sắp đến nơi kẹt nặng". */
        val attentionHeavy: Boolean,
        val attentionDistM: Double,
        val longTrip: Boolean,
    )

    /** Mức cũ (đến bản 0.29): Duy thấy quá khắt khe, hỏi đường nào cũng báo đông/kẹt. Còn lưu trong máy thì bỏ qua. */
    private val OLD_DEFAULTS = mapOf(
        "dong_xe_cham" to 10.0, "dong_xe_slow" to 30.0, "ket_nhe_cham" to 20.0, "ket_nhe_doan" to 5.0,
        "ket_nang_cham" to 30.0, "ket_nang_doan" to 10.0, "dong_xe_phut_min" to 2.0, "ket_phut_min" to 3.0,
        "ket_nhe_phut" to 10.0, "ket_nang_phut" to 20.0, "bo_doan_ngan_m" to 300.0,
    )

    // Nới từ bản 0.30 (Duy dặn): đông xe khi chậm ≥20% và ≥3 phút; kẹt khi chậm ≥35% và ≥5 phút; kẹt nặng ≥60%.
    // Đổi đường vẫn chỉ khi chậm trên 50% và ≥5 phút.
    const val DEFAULT_SPEC = """dong_xe_cham = 20
dong_xe_slow = 50
ket_nhe_cham = 35
ket_nhe_doan = 10
ket_nang_cham = 60
ket_nang_doan = 20
doi_duong_cham = 50
dong_xe_phut_min = 3
ket_phut_min = 5
doi_duong_phut_min = 5
chuyen_dai_km = 50
ket_nhe_phut = 15
ket_nang_phut = 30
ket_nang_phut_min = 5
pho_ngan_km = 3
ngan_dong_phut = 3
ngan_ket_phut = 5
ngan_nang_phut = 10
doan_nang_phut = 3
doan_nang_cung_m = 300
tam_xet_km = 30
canh_bao_pho_km = 3
canh_bao_quoc_lo_km = 5
canh_bao_cao_toc_km = 8
doan_nang_pho_m = 500
doan_nang_m = 1000
doan_nang_pct = 15
bo_doan_ngan_m = 400
gop_doan_m = 200"""

    class Spec(map: Map<String, Double>) {
        private val m = parse(DEFAULT_SPEC) + map.filter { (k, v) -> OLD_DEFAULTS[k] != v }
        operator fun get(k: String) = m[k] ?: 0.0
    }

    fun parse(text: String): Map<String, Double> = text.lines().mapNotNull { line ->
        val p = line.substringBefore('#').split('=', ':').map { it.trim() }
        if (p.size == 2) p[1].replace(',', '.').toDoubleOrNull()?.let { p[0] to it } else null
    }.toMap()

    fun spec(text: String) = Spec(parse(text))

    /** Gộp các đoạn kẹt cách nhau dưới [gap] mét, rồi bỏ đoạn ngắn hơn [minLen] mét. */
    fun cleanJams(intervals: List<Interval>, gap: Double, minLen: Double, freeMs: Double = 0.0): List<Jam> {
        val out = mutableListOf<Jam>()
        for (i in intervals.filter { it.speed == Speed.JAM && it.len > 0 }.sortedBy { it.startM }) {
            val v = (if (i.severe) SEVERE_KMH else HEAVY_KMH) / 3.6
            val extra = if (freeMs > v) i.len / v - i.len / freeMs else 0.0
            val sev = if (i.severe) i.len else 0.0
            val last = out.lastOrNull()
            if (last != null && i.startM - last.endM < gap) out[out.lastIndex] = Jam(last.startM, maxOf(last.endM, i.endM), last.severeM + sev, last.extraS + extra)
            else out += Jam(i.startM, i.endM, sev, extra)
        }
        return out.filter { it.len >= minLen }
    }

    private fun clip(startM: Double, endM: Double, from: Double, to: Double) = (minOf(endM, to) - maxOf(startM, from)).coerceAtLeast(0.0)

    /**
     * Phân loại chuyến đi.
     * [posM]: vị trí hiện tại trên tuyến (mét từ điểm đầu), [speedKmh]: tốc độ GPS (null nếu không đo được).
     */
    fun judge(
        totalM: Double, durationS: Double, staticS: Double, intervals: List<Interval>,
        posM: Double = 0.0, speedKmh: Double? = null, s: Spec = Spec(emptyMap()),
    ): Verdict {
        val remaining = (totalM - posM).coerceAtLeast(0.0)
        val longTrip = totalM >= s["chuyen_dai_km"] * 1000
        // Chuyến dài chỉ xét phần phía trước trong tầm [tam_xet_km]: kẹt ở quá xa thì tới nơi có thể đã hết
        val windowEnd = if (longTrip) minOf(totalM, posM + s["tam_xet_km"] * 1000) else totalM
        val considered = (windowEnd - posM).coerceAtLeast(1.0)
        val jams = cleanJams(intervals, s["gop_doan_m"], s["bo_doan_ngan_m"], if (staticS > 0) totalM / staticS else 0.0).filter { it.endM > posM }
        val jamM = jams.sumOf { clip(it.startM, it.endM, posM, windowEnd) }
        val slowM = intervals.filter { it.speed == Speed.SLOW }.sumOf { clip(it.startM, it.endM, posM, windowEnd) }
        val jamPct = jamM / considered * 100
        val slowPct = slowM / considered * 100

        val delayS = (durationS - staticS).coerceAtLeast(0.0)
        val delayPct = if (staticS > 0) delayS / staticS * 100 else 0.0
        val delayMin = (delayS / 60).roundToInt()

        // Bảng Duy chốt (bản 0.30.2): mức kẹt chỉ xét theo thời gian chậm.
        //  - Tuyến dưới 3 km: chỉ tính phút (đông ≥3, kẹt ≥5, kẹt nặng ≥10).
        //  - Từ 3 km: đủ cả % và phút (đông ≥20% và 3 phút, kẹt ≥35% và 5 phút, nặng ≥60% và 5 phút).
        //  - Chuyến trên 50 km: thêm kẹt ≥15 phút, nặng ≥30 phút.
        //  Đoạn kẹt/chậm dài mà chậm ít thì chỉ lên tới "hơi đông".
        val short = totalM < s["pho_ngan_km"] * 1000
        val min = delayS / 60
        var level = Level.CLEAR
        if (short) {
            if (min >= s["ngan_dong_phut"]) level = Level.BUSY
            if (min >= s["ngan_ket_phut"]) level = Level.LIGHT
            if (min >= s["ngan_nang_phut"]) level = Level.HEAVY
        } else {
            if (delayPct >= s["dong_xe_cham"] && min >= s["dong_xe_phut_min"]) level = Level.BUSY
            if (delayPct >= s["ket_nhe_cham"] && min >= s["ket_phut_min"]) level = Level.LIGHT
            if (delayPct >= s["ket_nang_cham"] && min >= s["ket_nang_phut_min"]) level = Level.HEAVY
        }
        if (longTrip && delayMin >= s["ket_nhe_phut"] && level < Level.LIGHT) level = Level.LIGHT
        if (longTrip && delayMin >= s["ket_nang_phut"]) level = Level.HEAVY
        if (level == Level.CLEAR && (slowPct >= s["dong_xe_slow"] || jamPct >= s["ket_nhe_doan"])) level = Level.BUSY

        // Bán kính cảnh báo theo tốc độ: phố 3 km, quốc lộ 5 km, cao tốc 8 km
        val city = when {
            speedKmh != null -> speedKmh <= 40
            else -> !longTrip
        }
        val radius = when {
            speedKmh != null && speedKmh > 70 -> s["canh_bao_cao_toc_km"]
            speedKmh != null && speedKmh > 40 -> s["canh_bao_quoc_lo_km"]
            speedKmh == null && longTrip -> s["canh_bao_quoc_lo_km"]
            else -> s["canh_bao_pho_km"]
        } * 1000
        val att = jams.firstOrNull { it.startM - posM <= radius }
        val attDist = att?.let { (it.startM - posM).coerceAtLeast(0.0) } ?: 0.0
        val heavyLen = if (city) s["doan_nang_pho_m"] else s["doan_nang_m"]
        // Đoạn kẹt nặng phía trước (để anh né), xét riêng từng đoạn, không phụ thuộc mức cả tuyến:
        //  - riêng đoạn đó làm chậm thêm từ 3 phút, hoặc
        //  - có từ 300 m Vietmap ghi "kẹt cứng" (severe), hoặc
        //  - cả tuyến đang kẹt nặng và đoạn đủ dài (như trước).
        val attHeavy = att != null && (att.extraS >= s["doan_nang_phut"] * 60 || att.severeM >= s["doan_nang_cung_m"] ||
            (level == Level.HEAVY && (att.len >= heavyLen || att.len >= totalM * s["doan_nang_pct"] / 100)))

        return Verdict(
            level = level, delayMin = delayMin, delayPct = delayPct.roundToInt(),
            suggestDetour = delayPct > s["doi_duong_cham"] && delayS >= s["doi_duong_phut_min"] * 60,
            totalMin = (durationS / 60).roundToInt(), remainingM = remaining,
            jamsAhead = jams, attention = att, attentionHeavy = attHeavy, attentionDistM = attDist, longTrip = longTrip,
        )
    }

    /** Đọc quãng đường cho tự nhiên: "800 mét", "2,5 ki lô mét". */
    fun distText(m: Double): String = when {
        m < 950 -> "${(maxOf(m, 50.0) / 50).roundToInt() * 50} mét"
        m < 9_950 -> {
            val km = (m / 100).roundToInt() / 10.0
            if (km % 1.0 == 0.0) "${km.toInt()} ki lô mét" else "${km.toString().replace('.', ',')} ki lô mét"
        }
        else -> "${(m / 1000).roundToInt()} ki lô mét"
    }

    fun minText(min: Int): String = when {
        min < 1 -> "chưa tới 1 phút"
        min < 60 -> "$min phút"
        min % 60 == 0 -> "${min / 60} tiếng"
        else -> "${min / 60} tiếng ${min % 60} phút"
    }
}
