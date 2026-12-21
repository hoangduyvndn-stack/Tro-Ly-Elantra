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
 * Kiểm tra kẹt xe bằng TomTom (Routing API có các đoạn kẹt trên tuyến, Search tìm nơi đến, Reverse Geocoding tra tên đường).
 * Google Maps Platform không cho bật thanh toán ở Việt Nam nên dùng TomTom: miễn phí 20.000 lần mỗi tháng, không cần thẻ.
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
    )

    @Volatile var lastTrip: Trip? = null; private set
    private var monitor: Job? = null
    private val tools by lazy { WebTools(app) }
    private val sp = app.getSharedPreferences("traffic_tomtom", Context.MODE_PRIVATE)

    val hasKey get() = AppConfig.raw("tomtom_key").isNotBlank()
    private val spec get() = TrafficRules.spec(AppConfig.raw("ket_xe_nguong"))

    // ---------------- Câu hỏi của anh ----------------

    enum class Ask { TRAFFIC, DISTANCE, BEST }

    /** Nơi vừa tìm không ra (để câu anh nói tiếp, vd. "Ori Garden ở phường Hải Vân", được ghép vào tìm lại). */
    @Volatile var missing: Triple<String, Ask, Long>? = null; private set
    fun recentMissing(): Pair<String, Ask>? = missing?.takeIf { System.currentTimeMillis() - it.third < 60_000 }?.let { it.first to it.second }
    fun clearMissing() { missing = null }
    /** "Khởi động lại": quên tuyến vừa hỏi, nơi đang hỏi lại, thôi tự kiểm tra định kỳ. */
    fun reset() { missing = null; lastTrip = null; placeNote = null; stopMonitor(); destCache.clear() }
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
        val trips = try { fetch(loc, dest, search, alternatives = ask == Ask.BEST) } catch (e: PlaceNotFound) {
            missing = Triple(dest, ask, System.currentTimeMillis()); return e.message.orEmpty()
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
            else -> describe(trip, v)
        }
    }

    /** "Tuyến đường nào hợp lý nhất": so các tuyến TomTom đưa ra (đã tính kẹt xe), nói tuyến nhanh nhất đi qua đường nào. */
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
        // Tên đường: lấy từ chỉ dẫn từng chặng; thiếu thì hỏi TomTom địa chỉ ở giữa đoạn kẹt (tối đa 2 lần)
        val named = v.jamsAhead.sortedByDescending { it.len }.take(4).mapIndexed { i, j ->
            val name = (if (i < 2) reverseName(pointAt(trip, j.midM)) else null) ?: roadAt(trip, j)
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
        return if (v.attentionDistM < 150) " Chú ý, {goi} đang vào đoạn kẹt$road, dài khoảng $len.".let { AppConfig.fill(it) }
        else if (v.attentionHeavy) AppConfig.fill(" Chú ý, còn khoảng ${TrafficRules.distText(v.attentionDistM)} nữa là tới đoạn kẹt nặng$road, dài khoảng $len.")
        else AppConfig.fill(" Còn khoảng ${TrafficRules.distText(v.attentionDistM)} nữa có đoạn kẹt$road, dài khoảng $len.")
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

    // ---------------- Gọi TomTom ----------------

    private fun countCall(): Boolean {
        val month = java.text.SimpleDateFormat("yyyyMM", java.util.Locale.US).format(java.util.Date())
        val key = "calls_$month"
        val n = sp.getInt(key, 0)
        if (n >= AppConfig.int("ket_xe_gioi_han", 19000)) return false
        sp.edit().putInt(key, n + 1).apply()
        return true
    }

    fun callsThisMonth(): Int = sp.getInt("calls_" + java.text.SimpleDateFormat("yyyyMM", java.util.Locale.US).format(java.util.Date()), 0)

    private val key get() = AppConfig.raw("tomtom_key").trim()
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
        AiLog.add("TomTom", "lỗi HTTP $code", body.take(300))
        return ApiError(when (code) {
            400 -> AppConfig.fill("Dạ, chưa tìm được đường tới $dest, {goi} nói rõ tên nơi đến giúp {xung} nha.")
            401, 403 -> AppConfig.fill("Dạ, TomTom từ chối khoá API. {goi} kiểm tra lại khoá TomTom trong Cấu hình giúp {xung} nha.")
            429 -> AppConfig.fill("Dạ, TomTom đang giới hạn số lần hỏi, {goi} thử lại sau chút nha.")
            else -> AppConfig.fill("Dạ, chưa kiểm tra được đường lúc này (lỗi $code) ạ.")
        })
    }

    /** Tìm toạ độ nơi đến bằng TomTom Search, ưu tiên gần vị trí hiện tại, trong Việt Nam. */
    /**
     * Tìm nơi đến. TomTom tìm mờ và ưu tiên chỗ gần, nên hay trả về chỗ gần mà sai tên ("ori garden" → "English Garden").
     * Vì vậy lấy 10 kết quả và chỉ nhận kết quả có ĐỦ các chữ chính trong tên (bỏ chữ chung như "chung cư", "khu").
     * TomTom không có thì hỏi bản đồ của điện thoại (Geocoder). Vẫn không có thì hỏi lại anh, không đoán bừa.
     */
    class PlaceNotFound(msg: String) : ApiError(msg)

    private fun findPlace(dest: String, loc: Location?, nameKey: String = dest): DoubleArray {
        destCache[dest.lowercase()]?.let { return it }
        if (!countCall()) throw ApiError(AppConfig.fill("Dạ, tháng này đã dùng hết số lần kiểm tra kẹt xe {goi} đặt trong Cấu hình ạ."))
        val (code, body) = get("https://api.tomtom.com/search/2/search/${enc(dest)}.json?key=$key&limit=10&typeahead=false&countrySet=VN" +
            "&language=vi-VN" + (loc?.let { "&lat=${it.latitude}&lon=${it.longitude}" } ?: ""))
        if (code !in 200..299) throw httpError(code, body, dest)
        val arr = JSONObject(body).optJSONArray("results") ?: JSONArray()
        val cands = (0 until arr.length()).mapNotNull { i ->
            val r = arr.optJSONObject(i) ?: return@mapNotNull null
            val pos = r.optJSONObject("position") ?: return@mapNotNull null
            val name = r.optJSONObject("poi")?.optString("name").orEmpty()
            val addr = r.optJSONObject("address")?.optString("freeformAddress").orEmpty()
            Triple(name.ifBlank { addr }, "$name $addr", doubleArrayOf(pos.getDouble("lat"), pos.getDouble("lon")))
        }
        val here = loc?.let { doubleArrayOf(it.latitude, it.longitude) }
        fun km(p: DoubleArray) = here?.let { "%.1f km".format(haversine(it, p) / 1000) } ?: "?"
        val good = cands.firstOrNull { nameMatches(nameKey, it.second) }
        val tried = cands.take(3).joinToString(", ") { "${it.first} (${km(it.third)})" }.ifBlank { "không có kết quả" }
        if (good != null) {
            AiLog.add("TomTom", "tìm “$dest”", "→ ${good.first}, cách ${km(good.third)}" + if (good !== cands.first()) "; bỏ kết quả gần mà sai tên: ${cands.first().first}" else "")
            return good.third.also { destCache[dest.lowercase()] = it }
        }
        // TomTom không có đúng tên: thử bản đồ của điện thoại
        val geo = geocode(dest, here, nameKey)
        if (geo.found != null) {
            val (label, p, exact) = geo.found
            AiLog.add("Bản đồ máy", "tìm “$dest”", "→ $label, cách ${km(p)}" + (if (!exact) " (khớp theo khu vực, không đúng tên)" else "") + "; TomTom chỉ có: $tried")
            if (!exact) placeNote = AppConfig.fill("Dạ, {xung} chưa có đúng vị trí $nameKey, bản đồ chỉ tới ${shortAddr(label)}, {xung} tính tới đó nha.")
            return p.also { destCache[dest.lowercase()] = it }
        }
        AiLog.add("TomTom", "không tìm thấy đúng tên “$dest”", "chỉ có: $tried; bản đồ máy: ${geo.tried}")
        throw PlaceNotFound(AppConfig.fill("Dạ, {xung} chưa tìm thấy chỗ nào đúng tên $nameKey. {goi} nói thêm tên đường hoặc phường giúp {xung} nha."))
    }

    data class GeoResult(val found: Triple<String, DoubleArray, Boolean>?, val tried: String)

    /**
     * Hỏi Geocoder của điện thoại (dữ liệu bản đồ trên máy, không tốn lượt TomTom).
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

    private suspend fun fetch(loc: Location, dest: String, search: String, alternatives: Boolean): List<Trip> = withContext(Dispatchers.IO) {
        if (key.isBlank()) throw ApiError(AppConfig.fill("Dạ, {goi} chưa nhập khoá TomTom trong Cấu hình, mục Tra cứu mạng ạ."))
        try {
            val to = findPlace(search, loc, nameKey = dest)
            if (!countCall()) throw ApiError(AppConfig.fill("Dạ, tháng này đã dùng hết số lần kiểm tra kẹt xe {goi} đặt trong Cấu hình ạ."))
            val heading = if (loc.hasBearing() && loc.hasSpeed() && loc.speed > 3) "&vehicleHeading=${loc.bearing.toInt()}" else ""
            val url = "https://api.tomtom.com/routing/1/calculateRoute/${loc.latitude},${loc.longitude}:${to[0]},${to[1]}/json?key=$key" +
                "&traffic=true&sectionType=traffic&computeTravelTimeFor=all&routeType=fastest&travelMode=car" +
                "&instructionsType=text&language=vi-VN$heading" + if (alternatives) "&maxAlternatives=2" else ""
            val (code, body) = get(url)
            if (code !in 200..299) throw httpError(code, body, dest)
            val n = JSONObject(body).optJSONArray("routes")?.length() ?: 0
            val ts = (0 until maxOf(1, n)).mapNotNull { parse(body, dest, loc, it) }
            val t = ts.firstOrNull() ?: throw ApiError(AppConfig.fill("Dạ, chưa tìm được đường tới $dest ạ."))
            lastTrip = t
            AiLog.add("TomTom", "tuyến tới $dest", tripDetail(t) + if (ts.size > 1) "; thêm ${ts.size - 1} tuyến khác" else "")
            ts
        } catch (e: ApiError) { throw e } catch (e: Exception) {
            Log.w("Traffic", "fetch", e)
            throw ApiError(AppConfig.fill("Dạ, mạng đang yếu nên {xung} chưa kiểm tra được đường ạ."))
        }
    }

    private fun reverseName(p: DoubleArray?): String? {
        p ?: return null
        if (key.isBlank() || !countCall()) return null
        return runCatching {
            val (code, body) = get("https://api.tomtom.com/search/2/reverseGeocode/${p[0]},${p[1]}.json?key=$key&language=vi-VN&returnRoadUse=true")
            if (code !in 200..299) return null
            val a = JSONObject(body).optJSONArray("addresses")?.optJSONObject(0)?.optJSONObject("address") ?: return null
            val road = a.optString("streetName").ifBlank { a.optJSONArray("routeNumbers")?.optString(0).orEmpty() }.ifBlank { return null }
            val city = a.optString("municipality").ifBlank { a.optString("countrySecondarySubdivision") }
            (roadLabel(road) + (if (city.isNotBlank()) ", $city" else "")).also { AiLog.add("TomTom", "tên đường đoạn kẹt", "→ $it") }
        }.getOrNull()
    }

    private fun tripDetail(t: Trip): String {
        val secs = t.intervals.filter { it.speed != Speed.NORMAL }
        return "${"%.1f".format(t.totalM / 1000)} km · ${(t.durationS / 60).toInt()} phút (thường ${(t.staticS / 60).toInt()} phút)" +
            (if (secs.isEmpty()) " · không có đoạn chậm/kẹt" else " · " + secs.take(6).joinToString("; ") {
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
            val parts = label.split(',').map { it.trim() }.filter { it.isNotBlank() && !it.equals("Việt Nam", true) && !it.matches(Regex("\\d{5,6}")) }.distinct()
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

        /**
         * Đọc trả lời của TomTom calculateRoute thành chuyến đi (tách ra để kiểm thử).
         * Đoạn TRAFFIC: kẹt (JAM mức 2–4, đường cấm) tính là kẹt; mức nhẹ và loại khác tính là đông/chậm.
         */
        internal fun parse(json: String, dest: String, origin: Location, index: Int = 0): Trip? {
            val r = JSONObject(json).optJSONArray("routes")?.optJSONObject(index) ?: return null
            val pts = ArrayList<DoubleArray>()
            val legs = r.optJSONArray("legs")
            if (legs != null) for (l in 0 until legs.length()) {
                val p = legs.getJSONObject(l).optJSONArray("points") ?: continue
                for (i in 0 until p.length()) {
                    val o = p.getJSONObject(i)
                    val pt = doubleArrayOf(o.getDouble("latitude"), o.getDouble("longitude"))
                    pts += pt
                }
            }
            if (pts.size < 2) return null
            val cum = DoubleArray(pts.size)
            for (i in 1 until pts.size) cum[i] = cum[i - 1] + haversine(pts[i - 1], pts[i])
            val sum = r.optJSONObject("summary") ?: JSONObject()
            val total = sum.optDouble("lengthInMeters", cum.last()).takeIf { it > 0 } ?: cum.last()
            val scale = if (cum.last() > 0) total / cum.last() else 1.0
            for (i in cum.indices) cum[i] *= scale
            val travel = sum.optDouble("travelTimeInSeconds", 0.0)
            val free = sum.optDouble("noTrafficTravelTimeInSeconds", Double.NaN).takeIf { !it.isNaN() && it > 0 }
                ?: (travel - sum.optDouble("trafficDelayInSeconds", 0.0)).coerceAtLeast(1.0)
            val intervals = mutableListOf<Interval>()
            val secs = r.optJSONArray("sections")
            if (secs != null) for (i in 0 until secs.length()) {
                val x = secs.getJSONObject(i)
                if (!x.optString("sectionType").equals("TRAFFIC", true)) continue
                val a = x.optInt("startPointIndex", 0).coerceIn(0, pts.lastIndex)
                val b = x.optInt("endPointIndex", pts.lastIndex).coerceIn(0, pts.lastIndex)
                val mag = x.optInt("magnitudeOfDelay", 0)
                val sp = when (x.optString("simpleCategory")) {
                    "ROAD_CLOSURE" -> Speed.JAM
                    "JAM" -> if (mag >= 2) Speed.JAM else Speed.SLOW
                    else -> if (mag >= 3) Speed.JAM else Speed.SLOW
                }
                if (b > a) intervals += Interval(cum[a], cum[b], sp)
            }
            // Tên đường theo từng chỉ dẫn: mỗi chỉ dẫn áp cho đoạn từ nó tới chỉ dẫn sau
            val steps = mutableListOf<Step>()
            val ins = r.optJSONObject("guidance")?.optJSONArray("instructions")
            if (ins != null) {
                val list = (0 until ins.length()).map { ins.getJSONObject(it) }.sortedBy { it.optDouble("routeOffsetInMeters", 0.0) }
                var lastRoad: String? = null
                for ((k, x) in list.withIndex()) {
                    val start = x.optDouble("routeOffsetInMeters", 0.0)
                    val end = list.getOrNull(k + 1)?.optDouble("routeOffsetInMeters", total) ?: total
                    val road = x.optString("street").ifBlank { x.optJSONArray("roadNumbers")?.optString(0).orEmpty() }.ifBlank { null }
                        ?: roadFromInstruction(x.optString("message")) ?: lastRoad
                    if (end > start) steps += Step(start, end, road)
                    lastRoad = road
                }
            }
            return Trip(dest, pts, cum, total, travel, free, intervals, steps, System.currentTimeMillis(), origin)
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
