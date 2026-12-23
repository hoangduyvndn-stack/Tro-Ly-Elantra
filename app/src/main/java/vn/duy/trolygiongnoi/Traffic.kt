package vn.duy.trolygiongnoi

import android.content.Context
import android.location.Location
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import vn.duy.trolygiongnoi.TrafficRules.Interval
import vn.duy.trolygiongnoi.TrafficRules.Jam
import vn.duy.trolygiongnoi.TrafficRules.Level
import vn.duy.trolygiongnoi.TrafficRules.Speed
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Kiểm tra kẹt xe bằng Vietmap (Route v4 có mức kẹt từng đoạn, Search v4 + Place v4 tìm nơi đến, Reverse v4 tra tên đường).
 * Bản đồ Việt Nam, khoá lấy ở maps.vietmap.vn.
 */
class Traffic(private val app: App) {

    open class ApiError(msg: String) : Exception(msg)

    data class Step(val startM: Double, val endM: Double, val road: String?)

    data class Trip(
        val dest: String,
        val points: List<DoubleArray>,
        val cum: DoubleArray,
        val totalM: Double,
        val durationS: Double,
        val staticS: Double,
        val intervals: List<Interval>,
        val steps: List<Step>,
        val at: Long,
        val origin: Location,
        /** Vietmap có trả mức kẹt xe cho tuyến này không. */
        val hasTraffic: Boolean = true,
    )

    @Volatile var lastTrip: Trip? = null; private set
    private var monitor: Job? = null
    private val tools by lazy { WebTools(app) }
    private val sp = app.getSharedPreferences("traffic_vietmap", Context.MODE_PRIVATE)

    val hasKey get() = AppConfig.raw("vietmap_key").isNotBlank()
    private val spec get() = TrafficRules.spec(AppConfig.raw("ket_xe_nguong"))

    // ---------------- Câu hỏi của anh ----------------

    enum class Ask { TRAFFIC, DISTANCE, BEST }

    /** Nơi vừa tìm không ra (để câu anh nói tiếp, vd. "Ori Garden ở phường Hải Vân", được ghép vào tìm lại). */
    @Volatile var missing: Triple<String, Ask, Long>? = null; private set
    fun recentMissing(): Pair<String, Ask>? = missing?.takeIf { System.currentTimeMillis() - it.third < 60_000 }?.let { it.first to it.second }
    fun clearMissing() { missing = null }
    /** Anh nói "không phải" khi được hỏi lại nơi đến: chờ anh nói thêm tên đường/phường. */
    fun markMissing(dest: String, ask: Ask) { missing = Triple(dest, ask, System.currentTimeMillis()) }

    /** Nơi đến chưa khớp hẳn tên: hỏi anh "… phải không" trước khi báo đường. */
    class Confirm(val dest: String, val from: String?, val ask: Ask, val search: String, val label: String, val latLng: DoubleArray, val at: Long)
    @Volatile var confirm: Confirm? = null; private set
    fun recentConfirm(): Confirm? = confirm?.takeIf { System.currentTimeMillis() - it.at < 90_000 }
    /** Anh xác nhận đúng chỗ: nhớ toạ độ, lần sau hỏi tên đó không hỏi lại nữa. */
    fun acceptConfirm(): Confirm? {
        val c = recentConfirm() ?: return null
        confirm = null
        destCache[c.search.lowercase()] = c.latLng
        AiLog.add("Elantra", "anh xác nhận nơi đến “${c.dest}”", c.label)
        return c
    }
    fun rejectConfirm() { confirm?.let { AiLog.add("Elantra", "anh nói không phải “${it.label}”", "") }; confirm = null }
    private class NeedConfirm(msg: String, val label: String, val latLng: DoubleArray) : ApiError(msg)
    /** "Khởi động lại": quên tuyến vừa hỏi, nơi đang hỏi lại, thôi tự kiểm tra định kỳ. */
    fun reset() { missing = null; confirm = null; lastTrip = null; placeNote = null; stopMonitor(); destCache.clear() }
    /** Ghi chú khi nơi đến chỉ tìm được gần đúng (theo khu vực), đọc kèm câu trả lời. */
    @Volatile private var placeNote: String? = null

    /**
     * "Kiểm tra giao thông đoạn đi đến thành cổ Huế" / "tới Ori Garden cách bao xa" → câu trả lời.
     * Mặc định tính từ chỗ anh đang đứng (anh là người lái xe muốn đến đó). Chỉ khi anh nói "từ A đến B" thì [from] = A.
     */
    suspend fun checkRoute(dest: String, from: String? = null, ask: Ask = Ask.TRAFFIC, search: String = dest): String {
        placeNote = null
        val gps = tools.gpsFix()
        val loc: Location
        if (from == null) {
            AiLog.add("GPS", if (gps == null) "không lấy được vị trí" else "vị trí của anh", gps?.let { locText(it) }.orEmpty())
            loc = gps ?: return AppConfig.fill("Dạ, {xung} chưa lấy được vị trí GPS nên chưa tính đường được ạ.")
        } else {
            val p = try { withContext(Dispatchers.IO) { findPlace(from, gps) } } catch (e: ApiError) { return e.message.orEmpty() }
            loc = Location("place").apply { latitude = p[0]; longitude = p[1] }
        }
        confirm = null
        val trips = try { fetch(loc, dest, search, alternatives = ask == Ask.BEST) } catch (e: PlaceNotFound) {
            missing = Triple(dest, ask, System.currentTimeMillis()); return e.message.orEmpty()
        } catch (e: NeedConfirm) {
            confirm = Confirm(dest, from, ask, search, e.label, e.latLng, System.currentTimeMillis())
            missing = null
            return e.message.orEmpty()
        } catch (e: ApiError) { return e.message.orEmpty() }
        missing = null
        val trip = trips.first()
        val at = if (from == null) loc else Location("place").apply { latitude = trip.points[0][0]; longitude = trip.points[0][1] }
        val v = judge(trip, at)
        AiLog.add("Elantra", "kết luận: ${LEVEL_LABEL[v.level]}", verdictDetail(v))
        if (from == null) startMonitor(trip, v)
        val note = placeNote?.let { "$it " }.orEmpty()
        return note + when (ask) {
            Ask.DISTANCE -> describeDistance(trip, v, from)
            Ask.BEST -> describeBest(trips, at)
            // Không có dữ liệu kẹt xe thì nói thật, không bảo là "thông thoáng"
            else -> if (!trip.hasTraffic) AppConfig.fill("Dạ, tới ${trip.dest} khoảng ${TrafficRules.distText(trip.totalM)}, " +
                "chừng ${TrafficRules.minText(maxOf(1, (trip.staticS / 60).toInt()))} nếu đường thông. Vietmap chưa có dữ liệu kẹt xe trên tuyến này ạ.")
                else describe(trip, v)
        }
    }

    /** "Tuyến đường nào hợp lý nhất": so các tuyến Vietmap đưa ra (tính cả các đoạn kẹt), nói tuyến nhanh nhất đi qua đường nào. */
    private fun describeBest(trips: List<Trip>, at: Location): String {
        val ranked = trips.sortedBy { it.durationS }
        val best = ranked.first()
        val vb = judge(best, at)
        val bestRoads = mainRoads(best)
        val via = if (bestRoads.isEmpty()) "" else " qua ${bestRoads.joinToString(" rồi ")}"
        val state = when (vb.level) {
            Level.CLEAR -> "đường thông thoáng"
            Level.BUSY -> "hơi đông xe"
            Level.LIGHT -> "có đoạn kẹt, chậm khoảng ${TrafficRules.minText(maxOf(1, vb.delayMin))}"
            Level.HEAVY -> "đang kẹt nặng, chậm khoảng ${TrafficRules.minText(maxOf(1, vb.delayMin))}"
        }
        val head = AppConfig.fill("Dạ, tới ${best.dest} hợp lý nhất là đi$via, khoảng ${TrafficRules.distText(best.totalM)}, " +
            "mất chừng ${TrafficRules.minText(vb.totalMin)}, $state.")
        val others = ranked.drop(1).take(2).mapNotNull { t ->
            val roads = mainRoads(t).filter { it !in bestRoads }.ifEmpty { return@mapNotNull null }
            val extra = ((t.durationS - best.durationS) / 60).toInt()
            "Đi qua ${roads.joinToString(" và ")} thì lâu hơn khoảng ${TrafficRules.minText(maxOf(1, extra))}"
        }
        val tail = if (others.isEmpty()) AppConfig.fill(" Hiện không có tuyến khác tốt hơn ạ.") else " " + others.joinToString(". ") + " ạ."
        AiLog.add("Elantra", "so ${trips.size} tuyến", ranked.joinToString(" | ") { t ->
            "${mainRoads(t).joinToString(" → ").ifBlank { "?" }}: ${"%.1f".format(t.totalM / 1000)} km, ${(t.durationS / 60).toInt()} phút (thường ${(t.staticS / 60).toInt()})"
        })
        return head + tail
    }

    /** Hai, ba đường chính của tuyến (đoạn dài nhất), theo thứ tự đi qua. */
    private fun mainRoads(t: Trip): List<String> {
        val byRoad = t.steps.filter { it.road != null }.groupBy { roadLabel(it.road!!) }.mapValues { e -> e.value.sumOf { it.endM - it.startM } }
        val top = byRoad.entries.filter { it.value >= t.totalM * 0.12 }.sortedByDescending { it.value }.take(3).map { it.key }.toSet()
        return t.steps.mapNotNull { it.road?.let { r -> roadLabel(r) } }.distinct().filter { it in top }
    }

    private fun describeDistance(t: Trip, v: TrafficRules.Verdict, from: String?): String {
        val start = if (from == null) AppConfig.fill("từ chỗ {goi}") else "từ $from"
        val traffic = when (v.level) {
            Level.CLEAR -> ", đường đang thông thoáng"
            Level.BUSY -> ", đường hơi đông"
            Level.LIGHT -> ", có dấu hiệu kẹt xe, chậm khoảng ${TrafficRules.minText(maxOf(1, v.delayMin))}"
            Level.HEAVY -> ", đường kẹt nặng, chậm khoảng ${TrafficRules.minText(maxOf(1, v.delayMin))}"
        }
        return AppConfig.fill("Dạ, $start tới ${t.dest} khoảng ${TrafficRules.distText(t.totalM)}, đi mất chừng ${TrafficRules.minText(v.totalMin)}$traffic ạ.") +
            (if (v.suggestDetour) AppConfig.fill(" {goi} cân nhắc đi đường khác nha.") else "")
    }

    private fun locText(l: Location) = "%.5f, %.5f (±%d m)".format(l.latitude, l.longitude, if (l.hasAccuracy()) l.accuracy.toInt() else -1)

    /** "Khi nào sẽ gặp kẹt xe": đoạn kẹt gần nhất phía trước trên tuyến vừa hỏi. */
    suspend fun whenJam(): String {
        val (trip, loc) = fresh() ?: return noTrip()
        val v = judge(trip, loc)
        val j = v.jamsAhead.firstOrNull()
            ?: return AppConfig.fill("Dạ, từ đây tới ${trip.dest} không thấy đoạn kẹt nào đáng kể ạ.")
        val dist = (j.startM - posOn(trip, loc)).coerceAtLeast(0.0)
        val kmh = if (loc.hasSpeed() && loc.speed > 2) loc.speed * 3.6 else null
        val eta = kmh?.let { (dist / 1000 / it * 60).toInt() }
        val road = roadAt(trip, j)?.let { " ở $it" } ?: ""
        return if (dist < 150) AppConfig.fill("Dạ, {goi} đang ở ngay đoạn kẹt$road, dài khoảng ${TrafficRules.distText(j.len)} ạ.")
        else AppConfig.fill("Dạ, còn khoảng ${TrafficRules.distText(dist)}" + (eta?.let { ", chừng ${TrafficRules.minText(maxOf(it, 1))}" } ?: "") +
            " nữa {goi} sẽ gặp đoạn kẹt$road, dài khoảng ${TrafficRules.distText(j.len)} ạ.")
    }

    /** "Đoạn đường nào đang kẹt": tên đường (và thành phố) của các đoạn kẹt phía trước. */
    suspend fun whereJam(): String {
        val (trip, loc) = fresh() ?: return noTrip()
        val v = judge(trip, loc)
        if (v.jamsAhead.isEmpty()) return AppConfig.fill("Dạ, đường tới ${trip.dest} hiện không có đoạn kẹt nào đáng kể ạ.")
        // Tên đường: lấy từ chỉ dẫn của chính tuyến (đường gần nhất chưa chắc là đường trên tuyến); thiếu mới hỏi Vietmap địa chỉ ở giữa đoạn kẹt (tối đa 2 lần)
        val named = v.jamsAhead.sortedByDescending { it.len }.take(4).mapIndexed { i, j ->
            val name = roadAt(trip, j) ?: (if (i < 2) reverseName(pointAt(trip, j.midM)) else null)
            j to name
        }
        val byRoad = named.filter { it.second != null }.groupBy { it.second!! }
            .mapValues { e -> e.value.sumOf { it.first.len } }.entries.sortedByDescending { it.value }
        val total = v.jamsAhead.sumOf { it.len }
        if (byRoad.isEmpty()) return AppConfig.fill("Dạ, có ${v.jamsAhead.size} đoạn kẹt, tổng khoảng ${TrafficRules.distText(total)}, nhưng {xung} chưa lấy được tên đường ạ.")
        val main = byRoad.first()
        val rest = byRoad.drop(1).take(2).map { it.key }
        val most = if (main.value >= total * 0.5) "Phần lớn" else "Nhiều nhất"
        return "Dạ, $most nằm ở ${main.key}" + (if (rest.isNotEmpty()) ", ngoài ra còn ${rest.joinToString(" và ")}" else "") +
            ". Tổng các đoạn kẹt khoảng ${TrafficRules.distText(total)} ạ."
    }

    /**
     * "Đường Nguyễn Tất Thành có kẹt không" (khi đang có tuyến): xem riêng đoạn đường đó TRÊN tuyến anh đang chạy.
     * Tuyến không đi qua đường đó thì nói rõ, kèm các đường chính của tuyến.
     */
    suspend fun roadJam(road: String): String {
        val (trip, loc) = fresh() ?: return noTrip()
        val label = roadLabel(road)
        val key = Assistant.fold(road.lowercase()).replace(Regex("^(duong|pho)\\s+"), "").trim()
        val steps = trip.steps.filter { s -> s.road?.let { Assistant.fold(it.lowercase()).contains(key) } == true }
        val roads = mainRoads(trip)
        AiLog.add("Elantra", "xem $label trên tuyến tới ${trip.dest}", "tuyến đi qua: " + trip.steps.mapNotNull { it.road }.distinct().joinToString(" → ").ifBlank { "(Vietmap không ghi tên đường)" })
        if (steps.isEmpty()) return AppConfig.fill("Dạ, tuyến tới ${trip.dest} không đi qua $label" +
            (if (roads.isNotEmpty()) ", tuyến này chủ yếu đi ${roads.joinToString(", ")}" else "") + " ạ.")
        val pos = posOn(trip, loc)
        val ahead = steps.filter { it.endM > pos + 30 }
        if (ahead.isEmpty()) return AppConfig.fill("Dạ, {goi} đã đi qua đoạn $label trên tuyến rồi ạ.")
        val len = ahead.sumOf { it.endM - maxOf(it.startM, pos) }
        if (!trip.hasTraffic) return AppConfig.fill("Dạ, tuyến có đi qua $label, khoảng ${TrafficRules.distText(len)}, nhưng Vietmap chưa có dữ liệu kẹt xe đoạn này ạ.")
        fun overlaps(a: Double, b: Double) = ahead.any { b > maxOf(it.startM, pos) && a < it.endM }
        val v = judge(trip, loc)
        val jams = v.jamsAhead.filter { overlaps(it.startM, it.endM) }
        val slow = trip.intervals.filter { it.speed == Speed.SLOW && overlaps(it.startM, it.endM) }
        return when {
            jams.isNotEmpty() -> {
                val near = jams.minByOrNull { it.startM }!!
                val dist = (near.startM - pos).coerceAtLeast(0.0)
                AppConfig.fill("Dạ, đoạn $label trên tuyến có ${if (jams.size == 1) "một chỗ" else "${jams.size} chỗ"} kẹt, tổng khoảng ${TrafficRules.distText(jams.sumOf { it.len })}" +
                    (if (dist < 150) ", {goi} đang ở ngay đoạn kẹt" else ", chỗ gần nhất cách {goi} khoảng ${TrafficRules.distText(dist)}") + " ạ.")
            }
            slow.isNotEmpty() -> AppConfig.fill("Dạ, đoạn $label trên tuyến hơi đông, có chỗ chậm dài khoảng ${TrafficRules.distText(slow.sumOf { it.len })}, không kẹt ạ.")
            else -> AppConfig.fill("Dạ, đoạn $label trên tuyến tới ${trip.dest}, dài khoảng ${TrafficRules.distText(len)}, đang thông thoáng ạ.")
        }
    }

    private fun noTrip() = AppConfig.fill("Dạ, {goi} muốn đi đâu để {xung} kiểm tra đường? Ví dụ: kiểm tra giao thông đến thành cổ Huế.")

    /** Tuyến vừa hỏi, gọi lại nếu cũ hơn 3 phút. */
    private suspend fun fresh(): Pair<Trip, Location>? {
        val t = lastTrip ?: return null.also { AiLog.add("Elantra", "chưa có tuyến nào vừa kiểm tra", "") }
        AiLog.add("Elantra", "dùng tuyến vừa hỏi tới ${t.dest}", "")
        val loc = tools.gpsFix() ?: t.origin
        if (System.currentTimeMillis() - t.at <= 3 * 60_000) return t to loc
        return runCatching { fetch(loc, t.dest) to loc }.getOrElse { t to loc }
    }

    private fun judge(t: Trip, loc: Location) = TrafficRules.judge(
        t.totalM, t.durationS, t.staticS, t.intervals,
        posM = posOn(t, loc),
        speedKmh = if (loc.hasSpeed()) loc.speed * 3.6 else null,
        s = spec,
    )

    // ---------------- Câu nói ----------------

    internal fun describe(t: Trip, v: TrafficRules.Verdict): String {
        val dest = t.dest
        val total = TrafficRules.minText(v.totalMin)
        val late = TrafficRules.minText(maxOf(1, v.delayMin))
        val main = when (v.level) {
            Level.CLEAR -> AppConfig.pickVariant("ket_clear", listOf(
                "Dạ, đường tới $dest đang thông thoáng, khoảng $total là tới ạ.",
                "Dạ, đường đi $dest thông thoáng, không có gì đáng kể, chừng $total ạ.",
            ))
            Level.BUSY -> AppConfig.pickVariant("ket_busy", listOf(
                "Dạ, đường tới $dest hơi đông" + (if (v.delayMin >= 2) ", chậm hơn bình thường khoảng $late" else "") + ", mất chừng $total ạ.",
                "Dạ, đường đi $dest hơi đông xe, khoảng $total mới tới ạ.",
            ))
            Level.LIGHT -> AppConfig.pickVariant("ket_light", listOf(
                "Dạ, đường tới $dest có dấu hiệu kẹt xe, chậm khoảng $late, tổng cộng chừng $total ạ.",
                "Dạ, chuyến đi $dest có dấu hiệu kẹt xe, chậm hơn khoảng $late ạ.",
            ))
            Level.HEAVY -> AppConfig.pickVariant("ket_heavy", listOf(
                "Dạ, đường tới $dest kẹt nặng, chậm khoảng $late, mất chừng $total ạ.",
                "Dạ, đường đi $dest đang kẹt nặng, chậm hơn bình thường khoảng $late ạ.",
            ))
        }
        val detour = if (v.suggestDetour) AppConfig.fill(" {goi} cân nhắc đi đường khác nha.") else ""
        return AppConfig.fill(main) + attentionText(t, v) + detour
    }

    private fun attentionText(t: Trip, v: TrafficRules.Verdict): String {
        val j = v.attention ?: return ""
        val road = roadAt(t, j)?.let { " ở $it" } ?: ""
        val len = TrafficRules.distText(j.len)
        // Cả tuyến chỉ hơi đông (chậm ít) thì gọi là "đoạn xe đông", không gọi là kẹt
        val what = if (v.attentionHeavy) "đoạn kẹt nặng" else if (v.level < TrafficRules.Level.LIGHT) "đoạn xe đông" else "đoạn kẹt"
        return if (v.attentionDistM < 150) " Chú ý, {goi} đang vào $what$road, dài khoảng $len.".let { AppConfig.fill(it) }
        else if (v.attentionHeavy) AppConfig.fill(" Chú ý, còn khoảng ${TrafficRules.distText(v.attentionDistM)} nữa là tới đoạn kẹt nặng$road, dài khoảng $len.")
        else AppConfig.fill(" Còn khoảng ${TrafficRules.distText(v.attentionDistM)} nữa có $what$road, dài khoảng $len.")
    }

    // ---------------- Tự kiểm tra lại cho chuyến dài ----------------

    private fun startMonitor(trip: Trip, first: TrafficRules.Verdict) {
        monitor?.cancel()
        if (!first.longTrip || !AppConfig.bool("ket_xe_tu_kiem_tra")) return
        val everyMin = AppConfig.int("ket_xe_chu_ky", 10).coerceIn(5, 60)
        monitor = app.scope.launch {
            var lastLevel = first.level
            var warnedAt = if (first.attentionHeavy) System.currentTimeMillis() else 0L
            val started = System.currentTimeMillis()
            while (isActive && System.currentTimeMillis() - started < 6 * 3600_000L) {
                delay(everyMin * 60_000L)
                val loc = tools.gpsFix() ?: continue
                val t = runCatching { fetch(loc, trip.dest) }.getOrNull() ?: continue
                val v = judge(t, loc)
                if (v.remainingM < 2_000) break
                val worse = v.level > lastLevel && v.level >= Level.LIGHT
                // Đoạn kẹt nặng sắp tới: nhắc, nhưng không nhắc lại trong 15 phút
                val warnJam = v.attentionHeavy && System.currentTimeMillis() - warnedAt > 15 * 60_000L
                if (worse || warnJam) {
                    speakWhenFree(describe(t, v))
                    if (warnJam) warnedAt = System.currentTimeMillis()
                }
                lastLevel = v.level
            }
        }
    }

    fun stopMonitor() { monitor?.cancel(); monitor = null }

    private suspend fun speakWhenFree(text: String) {
        repeat(24) { if (app.speaker.state == Speaker.State.IDLE) { app.speaker.say(text); return }; delay(5_000) }
    }

    // ---------------- Gọi Vietmap ----------------

    private fun countCall(): Boolean {
        val month = java.text.SimpleDateFormat("yyyyMM", java.util.Locale.US).format(java.util.Date())
        val key = "calls_$month"
        val n = sp.getInt(key, 0)
        val limit = AppConfig.int("ket_xe_gioi_han", 0)
        if (limit in 1..n) return false
        sp.edit().putInt(key, n + 1).apply()
        return true
    }

    fun callsThisMonth(): Int = sp.getInt("calls_" + java.text.SimpleDateFormat("yyyyMM", java.util.Locale.US).format(java.util.Date()), 0)

    private val key get() = AppConfig.raw("vietmap_key").trim()
    /** Toạ độ nơi đến đã tìm, để kiểm tra lại không phải tìm lại. */
    private val destCache = java.util.concurrent.ConcurrentHashMap<String, DoubleArray>()

    private fun enc(s: String) = java.net.URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun get(url: String): Pair<Int, String> {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 15_000
        c.setRequestProperty("Accept", "application/json")
        return try {
            val code = c.responseCode
            code to ((if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty())
        } finally { c.disconnect() }
    }

    private fun httpError(code: Int, body: String, dest: String): ApiError {
        Log.w("Traffic", "HTTP $code ${body.take(300)}")
        AiLog.add("Vietmap", "lỗi HTTP $code", body.take(300))
        return ApiError(when (code) {
            400 -> AppConfig.fill("Dạ, chưa tìm được đường tới $dest, {goi} nói rõ tên nơi đến giúp {xung} nha.")
            401, 403 -> AppConfig.fill("Dạ, Vietmap từ chối khoá API. {goi} kiểm tra lại khoá Vietmap trong Cấu hình giúp {xung} nha.")
            429 -> AppConfig.fill("Dạ, Vietmap đang giới hạn số lần hỏi, {goi} thử lại sau chút nha.")
            else -> AppConfig.fill("Dạ, chưa kiểm tra được đường lúc này (lỗi $code) ạ.")
        })
    }

    /** Vietmap trả lỗi trong JSON (code khác OK, vd. OVER_DAILY_LIMIT) dù HTTP 200. */
    private fun apiCode(body: String): String? = runCatching {
        val t = body.trimStart()
        if (!t.startsWith("{")) return null
        val o = JSONObject(t)
        o.optString("code").takeIf { it.isNotBlank() && !it.equals("OK", true) }
    }.getOrNull()

    private fun codeError(code: String, body: String, dest: String): ApiError {
        AiLog.add("Vietmap", "lỗi $code", body.take(300))
        return ApiError(when (code.uppercase()) {
            "OVER_DAILY_LIMIT" -> AppConfig.fill("Dạ, hôm nay khoá Vietmap đã hết lượt hỏi, mai {xung} kiểm tra lại được ạ.")
            "ZERO_RESULTS", "NOT_FOUND" -> AppConfig.fill("Dạ, chưa tìm được đường tới $dest ạ.")
            else -> AppConfig.fill("Dạ, Vietmap báo lỗi ($code) nên {xung} chưa kiểm tra được đường ạ.")
        })
    }

    /**
     * Tìm nơi đến bằng Vietmap Search v4 (ưu tiên gần chỗ anh), rồi Place v4 lấy toạ độ.
     * Chỉ nhận kết quả có ĐỦ các chữ chính trong tên (bỏ chữ chung như "chung cư", "khu"), để không chọn nhầm chỗ gần mà sai tên.
     * Vietmap không có thì hỏi bản đồ của điện thoại (Geocoder). Vẫn không có thì hỏi lại anh, không đoán bừa.
     */
    class PlaceNotFound(msg: String) : ApiError(msg)

    private fun findPlace(dest: String, loc: Location?, nameKey: String = dest, confirmFuzzy: Boolean = false): DoubleArray {
        destCache[dest.lowercase()]?.let { return it }
        if (!countCall()) throw ApiError(AppConfig.fill("Dạ, tháng này đã dùng hết số lần kiểm tra đường {goi} đặt trong Cấu hình ạ."))
        val (code, body) = get("https://maps.vietmap.vn/api/search/v4?apikey=${enc(key)}&text=${enc(dest)}&display_type=5" +
            (loc?.let { "&focus=${it.latitude},${it.longitude}" } ?: ""))
        if (code !in 200..299) throw httpError(code, body, dest)
        apiCode(body)?.let { if (!it.equals("ZERO_RESULTS", true)) throw codeError(it, body, dest) }
        val cands = parseSearch(body)
        val here = loc?.let { doubleArrayOf(it.latitude, it.longitude) }
        fun km(c: Place) = c.km?.let { "%.1f km".format(it) } ?: c.latLng?.let { p -> here?.let { "%.1f km".format(haversine(it, p) / 1000) } } ?: "?"
        var match = cands.firstOrNull { nameMatches(nameKey, "${it.name} ${it.address}") }
        // Nghe nhầm một chữ ("350 điệp biên phủ"): nhận kết quả gần giống (số nhà phải đúng), đọc rõ tên thật để anh biết
        if (match == null) cands.firstOrNull { nameNearlyMatches(nameKey, "${it.name} ${it.address}") }?.let { near ->
            match = near
            placeNote = AppConfig.fill("Dạ, {xung} tính tới ${shortAddr(near.label)} nha.")
            AiLog.add("Vietmap", "“$dest” gần giống “${near.label}”", "nhận vì chỉ khác một chữ (có thể nghe nhầm)")
        }
        val good = match
        val tried = cands.take(3).joinToString(", ") { "${it.label} (${km(it)})" }.ifBlank { "không có kết quả" }
        if (good != null) {
            val p = good.latLng ?: placeLatLng(good.refId)
            if (p != null) {
                AiLog.add("Vietmap", "tìm “$dest”", "→ ${good.label}, cách ${km(good)}" + if (good !== cands.first()) "; bỏ kết quả gần mà sai tên: ${cands.first().label}" else "")
                // Đúng tên nhưng ở xa (trên 80 km) mà anh không nói tỉnh/thành: có thể trùng tên chỗ khác, hỏi lại cho chắc
                val farKm = here?.let { haversine(it, p) / 1000 } ?: 0.0
                if (confirmFuzzy && farKm > 80 && areaTokens(dest).isEmpty())
                    throw NeedConfirm(AppConfig.fill("Dạ, {xung} thấy $nameKey ở ${shortAddr(good.label)}, cách khoảng ${farKm.toInt()} km. Có đúng chỗ đó không {goi}?"), good.label, p)
                return p.also { destCache[dest.lowercase()] = it }
            }
        }
        // Vietmap không có đúng tên: thử bản đồ của điện thoại
        val geo = geocode(dest, here, nameKey)
        if (geo.found != null) {
            val (label, p, exact) = geo.found
            AiLog.add("Bản đồ máy", "tìm “$dest”", "→ $label" + (if (!exact) " (khớp theo khu vực, không đúng tên)" else "") + "; Vietmap chỉ có: $tried")
            if (!exact && confirmFuzzy)
                throw NeedConfirm(AppConfig.fill("Dạ, {xung} chưa thấy đúng tên $nameKey. Có phải chỗ ở ${shortAddr(label)} không {goi}?"), label, p)
            if (!exact) placeNote = AppConfig.fill("Dạ, {xung} chưa có đúng vị trí $nameKey, bản đồ chỉ tới ${shortAddr(label)}, {xung} tính tới đó nha.")
            return p.also { destCache[dest.lowercase()] = it }
        }
        AiLog.add("Vietmap", "không tìm thấy đúng tên “$dest”", "chỉ có: $tried; bản đồ máy: ${geo.tried}")
        throw PlaceNotFound(AppConfig.fill("Dạ, {xung} chưa tìm thấy chỗ nào đúng tên $nameKey. {goi} nói thêm tên đường hoặc phường giúp {xung} nha."))
    }

    /** Place v4: toạ độ của một kết quả tìm kiếm. */
    private fun placeLatLng(refId: String): DoubleArray? {
        if (refId.isBlank() || !countCall()) return null
        val (code, body) = get("https://maps.vietmap.vn/api/place/v4?apikey=${enc(key)}&refid=${enc(refId)}")
        if (code !in 200..299) { AiLog.add("Vietmap", "lỗi lấy toạ độ HTTP $code", body.take(200)); return null }
        return parsePlace(body)
    }

    data class GeoResult(val found: Triple<String, DoubleArray, Boolean>?, val tried: String)

    /**
     * Hỏi Geocoder của điện thoại (dữ liệu bản đồ trên máy, không tốn lượt Vietmap).
     * Ưu tiên kết quả đúng tên; nếu anh có nói phường/quận thì nhận kết quả nằm đúng khu vực đó (báo rõ là gần đúng).
     */
    private fun geocode(dest: String, here: DoubleArray?, nameKey: String): GeoResult = runCatching {
        if (!android.location.Geocoder.isPresent()) return GeoResult(null, "máy không có dịch vụ tìm địa chỉ")
        @Suppress("DEPRECATION")
        val list = android.location.Geocoder(app, java.util.Locale.forLanguageTag("vi-VN")).getFromLocationName(dest, 5).orEmpty()
        val items = list.map { a ->
            val label = listOfNotNull(a.featureName, a.getAddressLine(0)).distinct().joinToString(", ")
            label to doubleArrayOf(a.latitude, a.longitude)
        }.filter { (_, p) -> here == null || haversine(here, p) < 300_000 }
        val tried = items.take(3).joinToString(" | ") { it.first }.ifBlank { "không có kết quả" }
        val exact = items.filter { nameMatches(nameKey, it.first) }.minByOrNull { (_, p) -> here?.let { haversine(it, p) } ?: 0.0 }
        if (exact != null) return GeoResult(Triple(exact.first, exact.second, true), tried)
        val area = areaTokens(dest)
        val byArea = if (area.isEmpty()) null else items.firstOrNull { (label, _) ->
            val f = Assistant.fold(label.lowercase()); area.all { f.contains(it) }
        }
        // Không đúng tên, không đúng khu vực (tên phường mới sau sáp nhập bản đồ chưa có): lấy kết quả đầu nếu gần (≤ 60 km),
        // và nói rõ địa chỉ để anh tự kiểm tra
        val near = byArea ?: items.firstOrNull { (_, p) -> here != null && haversine(here, p) < 60_000 }
        GeoResult(near?.let { Triple(it.first, it.second, false) }, tried)
    }.getOrElse { GeoResult(null, "lỗi: ${it.message}") }

    private suspend fun fetch(loc: Location, dest: String): Trip = fetch(loc, dest, dest, false).first()

    /** Mạng chập chờn: thử lại một lần sau 1,5 giây trước khi báo "mạng yếu". */
    private suspend fun fetch(loc: Location, dest: String, search: String, alternatives: Boolean): List<Trip> =
        try { fetchOnce(loc, dest, search, alternatives) } catch (e: NetworkFail) {
            AiLog.add("Vietmap", "mạng chập chờn, thử lại", e.cause?.message.orEmpty())
            delay(1500)
            try { fetchOnce(loc, dest, search, alternatives) } catch (e2: NetworkFail) { throw ApiError(e2.message.orEmpty()) }
        }
    private class NetworkFail(msg: String, cause: Throwable) : ApiError(msg) { init { initCause(cause) } }

    private suspend fun fetchOnce(loc: Location, dest: String, search: String, alternatives: Boolean): List<Trip> = withContext(Dispatchers.IO) {
        if (key.isBlank()) throw ApiError(AppConfig.fill("Dạ, {goi} chưa nhập khoá Vietmap trong Cấu hình, mục Tra cứu mạng ạ."))
        try {
            val to = findPlace(search, loc, nameKey = dest, confirmFuzzy = true)
            if (!countCall()) throw ApiError(AppConfig.fill("Dạ, tháng này đã dùng hết số lần kiểm tra đường {goi} đặt trong Cấu hình ạ."))
            val heading = if (loc.hasBearing() && loc.hasSpeed() && loc.speed > 3) "&heading=${loc.bearing.toInt()}" else ""
            val url = "https://maps.vietmap.vn/api/route/v4?apikey=${enc(key)}&point=${loc.latitude},${loc.longitude}&point=${to[0]},${to[1]}" +
                "&vehicle=car&points_encoded=true&annotations=congestion,congestion_distance$heading" + if (alternatives) "&alternative=true" else ""
            val (code, body) = get(url)
            if (code !in 200..299) throw httpError(code, body, dest)
            apiCode(body)?.let { throw codeError(it, body, dest) }
            val n = JSONObject(body).optJSONArray("paths")?.length() ?: 0
            val ts = (0 until maxOf(1, n)).mapNotNull { parse(body, dest, loc, it) }
            val t = ts.firstOrNull() ?: throw ApiError(AppConfig.fill("Dạ, chưa tìm được đường tới $dest ạ."))
            lastTrip = t
            AiLog.add("Vietmap", "tuyến tới $dest", tripDetail(t) + (if (ts.size > 1) "; thêm ${ts.size - 1} tuyến khác" else "") +
                "; mức kẹt gốc: " + (JSONObject(body).optJSONArray("paths")?.optJSONObject(0)?.optJSONObject("annotations")?.toString()?.take(300) ?: "không có"))
            ts
        } catch (e: ApiError) { throw e } catch (e: Exception) {
            Log.w("Traffic", "fetch", e)
            throw NetworkFail(AppConfig.fill("Dạ, mạng đang yếu nên {xung} chưa kiểm tra được đường ạ."), e)
        }
    }

    private fun reverseName(p: DoubleArray?): String? {
        p ?: return null
        if (key.isBlank() || !countCall()) return null
        return runCatching {
            val (code, body) = get("https://maps.vietmap.vn/api/reverse/v4?apikey=${enc(key)}&lat=${p[0]}&lng=${p[1]}&display_type=5")
            if (code !in 200..299) return null
            parseReverse(body)?.also { AiLog.add("Vietmap", "tên đường đoạn kẹt", "→ $it") }
        }.getOrNull()
    }

    private fun tripDetail(t: Trip): String {
        val secs = t.intervals.filter { it.speed != Speed.NORMAL }
        val roads = t.steps.mapNotNull { it.road }.distinct().take(8).joinToString(" → ").ifBlank { "không ghi tên" }
        return "${"%.1f".format(t.totalM / 1000)} km · ${(t.durationS / 60).toInt()} phút (đường thông ${(t.staticS / 60).toInt()} phút) · đường: $roads" +
            (if (!t.hasTraffic) " · Vietmap không có dữ liệu kẹt xe" else if (secs.isEmpty()) " · không có đoạn chậm/kẹt" else " · " + secs.take(6).joinToString("; ") {
                "${if (it.speed == Speed.JAM) "kẹt" else "chậm"} km ${"%.1f".format(it.startM / 1000)}–${"%.1f".format(it.endM / 1000)}"
            })
    }

    private fun verdictDetail(v: TrafficRules.Verdict) = "chậm ${v.delayMin} phút (${v.delayPct}%) · ${v.jamsAhead.size} đoạn kẹt" +
        (v.attention?.let { " · gần nhất cách ${"%.1f".format(v.attentionDistM / 1000)} km, dài ${it.len.toInt()} m" + if (v.attentionHeavy) " (nặng)" else "" } ?: "") +
        (if (v.suggestDetour) ", gợi ý đổi đường" else "") + if (v.longTrip) ", chuyến dài" else ""

    companion object {
        private val LEVEL_LABEL = mapOf(Level.CLEAR to "thông thoáng", Level.BUSY to "đường hơi đông", Level.LIGHT to "kẹt nhẹ", Level.HEAVY to "kẹt nặng")

        fun roadLabel(r: String): String {
            val n = Assistant.fold(r.lowercase())
            return if (Regex("^(duong|quoc lo|cao toc|ql|tinh lo|dt|hem|kiet|ngo|pho|cau|dai lo)\\b").containsMatchIn(n) || r.any { it.isDigit() }) r else "đường $r"
        }

        /** Tên đường trong câu chỉ dẫn: "Rẽ phải vào Hùng Vương" → "Hùng Vương". */
        internal fun roadFromInstruction(s: String): String? {
            val m = Regex("(?:vào|lên|theo|trên|nhập vào|đi tiếp vào|tiếp tục trên|tiếp tục đi theo|đi về hướng|hướng về)\\s+([^,/]+?)(?:\\s*(?:,|/|\\.|Đi qua|Điểm đến|Đường có thu phí|$))",
                RegexOption.IGNORE_CASE).findAll(s).lastOrNull() ?: return null
            val r = m.groupValues[1].trim().removePrefix("hướng ").trim()
            if (r.length < 2 || Assistant.fold(r.lowercase()).matches(Regex("(trai|phai|bac|nam|dong|tay|dong bac|tay bac|dong nam|tay nam)( .*)?"))) return null
            return r
        }

        fun decodePolyline(enc: String): List<DoubleArray> {
            val out = ArrayList<DoubleArray>()
            var i = 0; var lat = 0; var lng = 0
            while (i < enc.length) {
                for (k in 0..1) {
                    var shift = 0; var result = 0; var b: Int
                    do { b = enc[i++].code - 63; result = result or ((b and 0x1f) shl shift); shift += 5 } while (b >= 0x20 && i < enc.length)
                    val d = if (result and 1 != 0) (result shr 1).inv() else result shr 1
                    if (k == 0) lat += d else lng += d
                }
                out += doubleArrayOf(lat / 1e5, lng / 1e5)
            }
            return out
        }

        /** Chữ chung không dùng để so tên nơi đến. */
        private val GENERIC = setOf("chung", "cu", "can", "ho", "toa", "nha", "khu", "do", "thi", "du", "an", "cong", "ty", "quan", "huyen",
            "phuong", "xa", "thanh", "pho", "tinh", "duong", "so", "cua", "hang", "sieu", "thi", "trung", "tam", "khach", "san", "benh", "vien",
            "truong", "cho", "cho", "the", "va", "o", "tai", "toi", "den", "di", "ve", "ra", "vao", "cai", "noi", "dia", "chi")

        /** "Nguyễn Thành Long, Nguyễn Thành Long, quận Liên Chiểu, Đà Nẵng, Việt Nam" → "đường Nguyễn Thành Long, quận Liên Chiểu". */
        fun shortAddr(label: String): String {
            val raw = label.split(',').map { it.trim() }.filter { it.isNotBlank() && !it.equals("Việt Nam", true) && !it.matches(Regex("\\d{5,6}")) }.distinct()
            // "350, 350 Ông Ích Khiêm": bỏ phần đã nằm ở đầu phần sau
            val parts = raw.filterIndexed { i, p -> raw.drop(i + 1).none { it.startsWith("$p ") } }
            val take = parts.take(2).toMutableList()
            if (take.isNotEmpty() && !take[0].any(Char::isDigit)) take[0] = roadLabel(take[0])
            return take.joinToString(", ").ifBlank { label }
        }

        /** Chữ chỉ khu vực anh nói thêm: "… ở phường Hải Vân" → ["hai van"]. */
        fun areaTokens(q: String): List<String> =
            Regex("(?:phuong|quan|huyen|xa|thi xa|thi tran|tp|thanh pho|tinh)\\s+([a-z0-9 ]{2,25}?)(?=\\s*(?:,|$|phuong|quan|huyen|thanh pho|tinh))")
                .findAll(Assistant.fold(q.lowercase()).replace(Regex("[^a-z0-9, ]"), " ").replace(Regex("\\s+"), " ").trim())
                .map { it.groupValues[1].trim() }.filter { it.length >= 2 }.toList()

        /** Tên kết quả có đủ các chữ chính của nơi anh nói không ("chung cư ori garden" cần "ori" và "garden"). */
        /** Khớp gần đúng: mỗi chữ chính có trong kết quả, hoặc khác đúng một ký tự (nghe nhầm "điệp"/"điện"). Số phải khớp đúng. */
        fun nameNearlyMatches(query: String, candidate: String): Boolean {
            fun toks(x: String) = Assistant.fold(x.lowercase()).split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
            val c = toks(candidate)
            val all = toks(query)
            val key = all.filter { it !in GENERIC }.ifEmpty { all }
            if (key.size < 2) return false
            var fuzzy = 0
            for (k in key) {
                if (k in c) continue
                if (k.any(Char::isDigit) || k.length < 3) return false
                if (c.none { it.length >= 3 && oneEdit(k, it) }) return false
                fuzzy++
            }
            return fuzzy in 1..maxOf(1, key.size / 3)
        }

        private fun oneEdit(a: String, b: String): Boolean {
            if (kotlin.math.abs(a.length - b.length) > 1) return false
            var i = 0; var j = 0; var diff = 0
            while (i < a.length && j < b.length) {
                if (a[i] == b[j]) { i++; j++; continue }
                if (++diff > 1) return false
                when { a.length > b.length -> i++; a.length < b.length -> j++; else -> { i++; j++ } }
            }
            return diff + (a.length - i) + (b.length - j) <= 1
        }

        fun nameMatches(query: String, candidate: String): Boolean {
            fun toks(x: String) = Assistant.fold(x.lowercase()).split(Regex("[^a-z0-9]+")).filter { it.isNotBlank() }
            val c = toks(candidate).toSet()
            val compact = Assistant.fold(candidate.lowercase()).replace(Regex("[^a-z0-9]"), "")
            val all = toks(query)
            val key = all.filter { it !in GENERIC }.ifEmpty { all }
            if (key.isEmpty()) return false
            // "origarden" (nghe dính chữ) vẫn khớp "Ori Garden"
            return key.all { it in c || (it.length >= 5 && compact.contains(it)) }
        }

        fun haversine(a: DoubleArray, b: DoubleArray): Double {
            val r = 6_371_000.0
            val dLat = Math.toRadians(b[0] - a[0]); val dLon = Math.toRadians(b[1] - a[1])
            val h = sin(dLat / 2).let { it * it } + cos(Math.toRadians(a[0])) * cos(Math.toRadians(b[0])) * sin(dLon / 2).let { it * it }
            return 2 * r * atan2(sqrt(h), sqrt(1 - h))
        }

        /** Một kết quả tìm kiếm của Vietmap. */
        data class Place(val refId: String, val name: String, val address: String, val km: Double?, val latLng: DoubleArray?) {
            val label get() = listOf(name, address).filter { it.isNotBlank() }.distinct().joinToString(", ")
        }

        private fun latLngOf(o: JSONObject?): DoubleArray? {
            o ?: return null
            val lat = o.optDouble("lat", Double.NaN).takeIf { !it.isNaN() } ?: o.optDouble("latitude", Double.NaN)
            val lng = o.optDouble("lng", Double.NaN).takeIf { !it.isNaN() } ?: o.optDouble("lon", Double.NaN).takeIf { !it.isNaN() } ?: o.optDouble("longitude", Double.NaN)
            return if (lat.isNaN() || lng.isNaN() || (lat == 0.0 && lng == 0.0)) null else doubleArrayOf(lat, lng)
        }

        private fun arrayIn(body: String): JSONArray? {
            val t = body.trimStart()
            return if (t.startsWith("[")) JSONArray(t) else JSONObject(t).let { it.optJSONArray("data") ?: it.optJSONArray("results") }
        }

        /** Search / Autocomplete v4 → các kết quả (toạ độ lấy từ entry_points nếu có, không thì phải hỏi Place v4). */
        internal fun parseSearch(body: String): List<Place> = runCatching {
            val arr = arrayIn(body) ?: return emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val r = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = r.optString("name")
                val addr = r.optString("address").ifBlank { r.optString("display") }
                val ll = latLngOf(r) ?: r.optJSONArray("entry_points")?.optJSONObject(0)?.let { latLngOf(it) }
                Place(r.optString("ref_id"), name, addr, r.optDouble("distance", Double.NaN).takeIf { !it.isNaN() }, ll)
            }
        }.getOrDefault(emptyList())

        internal fun parsePlace(body: String): DoubleArray? = runCatching {
            val t = body.trimStart()
            val o = if (t.startsWith("[")) JSONArray(t).optJSONObject(0) else JSONObject(t).let { it.optJSONObject("data") ?: it }
            latLngOf(o)
        }.getOrNull()

        internal fun parseReverse(body: String): String? = runCatching {
            val r = arrayIn(body)?.optJSONObject(0) ?: return null
            val name = r.optString("name").ifBlank { r.optString("address").substringBefore(',') }.trim().ifBlank { return null }
            val road = roadLabel(name.replace(Regex("^\\d+[A-Za-z/]*\\s+"), "")) // bỏ số nhà
            val area = r.optString("address").split(',').map { it.trim() }.filter { it.isNotBlank() }.drop(1).firstOrNull().orEmpty()
            road + if (area.isNotBlank() && !road.contains(area)) ", $area" else ""
        }.getOrNull()

        /** Tốc độ trung bình (km/h) của từng mức kẹt theo tài liệu Vietmap, để ước lượng thời gian chậm thêm. */
        // "moderate" là xe đông bình thường trong phố: không cộng thêm phút chậm (trước đây tính 30 km/h nên cộng dư).
        private val BAND_KMH = mapOf("heavy" to 18.0, "severe" to 9.0)

        /**
         * Mức kẹt Vietmap trả về (annotations.congestion) thành từng đoạn trên tuyến [a, b) theo chỉ số điểm.
         * Tài liệu chưa nói rõ dạng nên nhận cả ba kiểu: mảng chữ theo từng đoạn giữa hai điểm, [từ, tới, mức], hoặc đối tượng.
         */
        internal fun congestionSegments(arr: JSONArray?, nPoints: Int): List<Triple<Int, Int, String>> {
            arr ?: return emptyList()
            val out = mutableListOf<Triple<Int, Int, String>>()
            val n = arr.length()
            if (n == 0) return out
            val first = arr.opt(0)
            if (first is String) {
                // mảng chữ: phần tử thứ i là đoạn i → i+1 (khác số đoạn thì chia theo tỉ lệ)
                val segs = (nPoints - 1).coerceAtLeast(1)
                for (i in 0 until n) {
                    val a = (i.toLong() * segs / n).toInt(); val b = ((i + 1).toLong() * segs / n).toInt().coerceAtLeast(a + 1)
                    out += Triple(a, b.coerceAtMost(nPoints - 1), arr.optString(i).lowercase())
                }
            } else for (i in 0 until n) {
                val x = arr.opt(i)
                when (x) {
                    is JSONArray -> if (x.length() >= 3) out += Triple(x.optInt(0), x.optInt(1), x.optString(2).lowercase())
                    is JSONObject -> {
                        val iv = x.optJSONArray("interval")
                        val a = iv?.optInt(0) ?: x.optInt("from", x.optInt("start", x.optInt("first", -1)))
                        val b = iv?.optInt(1) ?: x.optInt("to", x.optInt("end", x.optInt("last", -1)))
                        val lv = listOf("value", "level", "congestion", "name", "type").map { x.optString(it) }.firstOrNull { it.isNotBlank() }.orEmpty()
                        if (a >= 0 && b > a) out += Triple(a, b, lv.lowercase())
                    }
                }
            }
            return out.map { (a, b, l) -> Triple(a.coerceIn(0, nPoints - 1), b.coerceIn(0, nPoints - 1), l) }.filter { it.second > it.first }
        }

        /**
         * Đọc trả lời của Vietmap Route v4 thành chuyến đi (tách ra để kiểm thử).
         * Thời gian Vietmap là lúc đường thông; đoạn "moderate" tính là chậm, "heavy"/"severe" là kẹt,
         * thời gian chậm thêm ước theo tốc độ trung bình của từng mức kẹt.
         */
        internal fun parse(json: String, dest: String, origin: Location, index: Int = 0): Trip? {
            val r = JSONObject(json).optJSONArray("paths")?.optJSONObject(index) ?: return null
            val pts: List<DoubleArray> = when (val p = r.opt("points")) {
                is String -> decodePolyline(p)
                is JSONObject -> p.optJSONArray("coordinates")?.let { c -> (0 until c.length()).map { c.getJSONArray(it).let { xy -> doubleArrayOf(xy.getDouble(1), xy.getDouble(0)) } } }.orEmpty()
                else -> emptyList()
            }
            if (pts.size < 2) return null
            val cum = DoubleArray(pts.size)
            for (i in 1 until pts.size) cum[i] = cum[i - 1] + haversine(pts[i - 1], pts[i])
            val total = r.optDouble("distance", cum.last()).takeIf { it > 0 } ?: cum.last()
            val scale = if (cum.last() > 0) total / cum.last() else 1.0
            for (i in cum.indices) cum[i] *= scale
            val free = (r.optDouble("time", 0.0) / 1000).coerceAtLeast(1.0)
            val avg = total / free // m/s lúc đường thông
            val ann = r.optJSONObject("annotations")
            val segs = congestionSegments(ann?.optJSONArray("congestion"), pts.size)
            val intervals = mutableListOf<Interval>()
            var extra = 0.0
            var known = false
            for ((a, b, lv) in segs) {
                if (lv in setOf("low", "moderate", "heavy", "severe")) known = true
                val speed = when (lv) { "moderate" -> Speed.SLOW; "heavy", "severe" -> Speed.JAM; else -> continue }
                val len = cum[b] - cum[a]
                if (len <= 0) continue
                intervals += Interval(cum[a], cum[b], speed, severe = lv == "severe")
                val v = (BAND_KMH[lv] ?: continue) / 3.6
                if (v < avg) extra += len / v - len / avg
            }
            // Tên đường theo từng chỉ dẫn: interval = [điểm đầu, điểm cuối] của chỉ dẫn
            val steps = mutableListOf<Step>()
            val ins = r.optJSONArray("instructions")
            var lastRoad: String? = null
            if (ins != null) for (k in 0 until ins.length()) {
                val x = ins.getJSONObject(k)
                val iv = x.optJSONArray("interval")
                val a = iv?.optInt(0)?.coerceIn(0, pts.lastIndex) ?: continue
                val b = iv.optInt(1, a).coerceIn(0, pts.lastIndex)
                // Chỉ dẫn không ghi tên: chỉ coi là cùng đường khi đi thẳng tiếp (sign 0), rẽ thì không đoán
                val road = x.optString("street_name").ifBlank { null } ?: roadFromInstruction(x.optString("text"))
                    ?: if (x.optInt("sign", 1) == 0) lastRoad else null
                if (b > a) steps += Step(cum[a], cum[b], road)
                lastRoad = road
            }
            return Trip(dest, pts, cum, total, free + extra, free, intervals, steps, System.currentTimeMillis(), origin, hasTraffic = known)
        }

        /** Vị trí hiện tại trên tuyến (mét từ điểm đầu): điểm gần nhất của đường đi. */
        internal fun posOn(t: Trip, loc: Location): Double {
            val p = doubleArrayOf(loc.latitude, loc.longitude)
            var best = 0; var bestD = Double.MAX_VALUE
            for (i in t.points.indices) { val d = haversine(p, t.points[i]); if (d < bestD) { bestD = d; best = i } }
            return if (bestD > 3_000) 0.0 else t.cum[best]
        }

        internal fun pointAt(t: Trip, m: Double): DoubleArray? {
            val i = t.cum.indexOfFirst { it >= m }.takeIf { it >= 0 } ?: return t.points.lastOrNull()
            return t.points[i]
        }

        internal fun roadAt(t: Trip, j: Jam): String? =
            t.steps.firstOrNull { j.midM >= it.startM && j.midM < it.endM }?.road?.let { roadLabel(it) }
    }
}
