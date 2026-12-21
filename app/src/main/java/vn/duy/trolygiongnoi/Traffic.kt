package vn.duy.trolygiongnoi

import android.content.Context
import android.content.pm.PackageManager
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
import java.security.MessageDigest
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Kiểm tra kẹt xe bằng Google Routes API (computeRoutes, có lưu lượng trên tuyến).
 * Một lần hỏi = 1 lần gọi Google (~5–20 KB dữ liệu). Google miễn phí 1.000 lần mỗi tháng cho loại này.
 */
class Traffic(private val app: App) {

    class ApiError(msg: String) : Exception(msg)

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
    private val sp = app.getSharedPreferences("traffic", Context.MODE_PRIVATE)

    val hasKey get() = AppConfig.raw("google_maps_key").isNotBlank()
    private val spec get() = TrafficRules.spec(AppConfig.raw("ket_xe_nguong"))

    // ---------------- Câu hỏi của anh ----------------

    /** "Kiểm tra giao thông đoạn đi đến thành cổ Huế" → câu trả lời. */
    suspend fun checkRoute(dest: String): String {
        val loc = tools.gpsFix() ?: return AppConfig.fill("Dạ, {xung} chưa lấy được vị trí GPS nên chưa kiểm tra đường được ạ.")
        val trip = try { fetch(loc, dest) } catch (e: ApiError) { return e.message.orEmpty() }
        val v = judge(trip, loc)
        startMonitor(trip, v)
        return describe(trip, v)
    }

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
        // Tên đường: lấy từ chỉ dẫn từng chặng; thiếu thì hỏi Google địa chỉ ở giữa đoạn kẹt (tối đa 2 lần)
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
        val t = lastTrip ?: return null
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

    // ---------------- Gọi Google ----------------

    private fun countCall(): Boolean {
        val month = java.text.SimpleDateFormat("yyyyMM", java.util.Locale.US).format(java.util.Date())
        val key = "calls_$month"
        val n = sp.getInt(key, 0)
        if (n >= AppConfig.int("ket_xe_gioi_han", 900)) return false
        sp.edit().putInt(key, n + 1).apply()
        return true
    }

    fun callsThisMonth(): Int = sp.getInt("calls_" + java.text.SimpleDateFormat("yyyyMM", java.util.Locale.US).format(java.util.Date()), 0)

    private suspend fun fetch(loc: Location, dest: String): Trip = withContext(Dispatchers.IO) {
        val key = AppConfig.raw("google_maps_key").trim()
        if (key.isBlank()) throw ApiError(AppConfig.fill("Dạ, {goi} chưa nhập khoá Google Maps trong Cấu hình, mục Tra cứu mạng ạ."))
        if (!countCall()) throw ApiError(AppConfig.fill("Dạ, tháng này đã dùng hết số lần kiểm tra kẹt xe {goi} đặt trong Cấu hình ạ."))
        val origin = JSONObject().put("location", JSONObject().put("latLng",
            JSONObject().put("latitude", loc.latitude).put("longitude", loc.longitude)).apply {
            if (loc.hasBearing() && loc.hasSpeed() && loc.speed > 3) put("heading", loc.bearing.toInt())
        })
        val body = JSONObject()
            .put("origin", origin)
            .put("destination", JSONObject().put("address", dest))
            .put("travelMode", "DRIVE")
            .put("routingPreference", "TRAFFIC_AWARE_OPTIMAL")
            .put("extraComputations", JSONArray().put("TRAFFIC_ON_POLYLINE"))
            .put("languageCode", "vi")
            .put("regionCode", "VN")
            .put("units", "METRIC")
        val c = URL("https://routes.googleapis.com/directions/v2:computeRoutes").openConnection() as HttpURLConnection
        c.requestMethod = "POST"; c.doOutput = true
        c.connectTimeout = 10_000; c.readTimeout = 15_000
        c.setRequestProperty("Content-Type", "application/json")
        c.setRequestProperty("X-Goog-Api-Key", key)
        c.setRequestProperty("X-Goog-FieldMask", FIELD_MASK)
        androidHeaders(c)
        val text = try {
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val s = (if (code in 200..299) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
            if (code !in 200..299) {
                Log.w("Traffic", "HTTP $code $s")
                throw ApiError(when (code) {
                    400 -> AppConfig.fill("Dạ, Google không tìm được đường tới $dest, {goi} nói rõ tên nơi đến giúp {xung} nha.")
                    403 -> AppConfig.fill("Dạ, Google từ chối khoá API. {goi} kiểm tra đã bật Routes API và bật thanh toán cho khoá chưa ạ.")
                    429 -> AppConfig.fill("Dạ, Google đang giới hạn số lần hỏi, {goi} thử lại sau chút nha.")
                    else -> AppConfig.fill("Dạ, chưa kiểm tra được đường lúc này (lỗi $code) ạ.")
                })
            }
            s
        } catch (e: ApiError) { throw e } catch (e: Exception) {
            throw ApiError(AppConfig.fill("Dạ, mạng đang yếu nên {xung} chưa kiểm tra được đường ạ."))
        } finally { c.disconnect() }
        parse(text, dest, loc) ?: throw ApiError(AppConfig.fill("Dạ, Google không tìm được đường tới $dest ạ."))
    }

    /** Khoá giới hạn cho app Android cần biết tên gói và dấu vân ký của app. */
    private fun androidHeaders(c: HttpURLConnection) = runCatching {
        c.setRequestProperty("X-Android-Package", app.packageName)
        val info = app.packageManager.getPackageInfo(app.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val sig = info.signingInfo?.apkContentsSigners?.firstOrNull() ?: return@runCatching
        val sha1 = MessageDigest.getInstance("SHA-1").digest(sig.toByteArray()).joinToString("") { "%02X".format(it) }
        c.setRequestProperty("X-Android-Cert", sha1)
    }

    private fun reverseName(p: DoubleArray?): String? {
        p ?: return null
        val key = AppConfig.raw("google_maps_key").trim()
        if (key.isBlank() || !countCall()) return null
        return runCatching {
            val u = URL("https://maps.googleapis.com/maps/api/geocode/json?latlng=${p[0]},${p[1]}&language=vi&result_type=route&key=$key")
            val c = u.openConnection() as HttpURLConnection
            c.connectTimeout = 8000; c.readTimeout = 8000
            androidHeaders(c)
            val o = JSONObject(c.inputStream.bufferedReader().readText()); c.disconnect()
            val comps = o.optJSONArray("results")?.optJSONObject(0)?.optJSONArray("address_components") ?: return null
            var road: String? = null; var city: String? = null
            for (i in 0 until comps.length()) {
                val x = comps.getJSONObject(i); val types = x.optJSONArray("types")?.toString().orEmpty()
                if ("\"route\"" in types) road = x.optString("long_name")
                if (city == null && ("\"locality\"" in types || "administrative_area_level_2" in types || "administrative_area_level_1" in types)) city = x.optString("long_name")
            }
            road?.let { r -> roadLabel(r) + (city?.let { ", $it" } ?: "") }
        }.getOrNull()
    }

    companion object {
        private const val FIELD_MASK = "routes.duration,routes.staticDuration,routes.distanceMeters,routes.polyline.encodedPolyline," +
            "routes.travelAdvisory.speedReadingIntervals,routes.legs.steps.distanceMeters,routes.legs.steps.navigationInstruction"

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

        fun haversine(a: DoubleArray, b: DoubleArray): Double {
            val r = 6_371_000.0
            val dLat = Math.toRadians(b[0] - a[0]); val dLon = Math.toRadians(b[1] - a[1])
            val h = sin(dLat / 2).let { it * it } + cos(Math.toRadians(a[0])) * cos(Math.toRadians(b[0])) * sin(dLon / 2).let { it * it }
            return 2 * r * atan2(sqrt(h), sqrt(1 - h))
        }

        private fun secs(s: String?) = s?.removeSuffix("s")?.toDoubleOrNull() ?: 0.0

        /** Đọc trả lời của Routes API thành chuyến đi (tách ra để kiểm thử). */
        internal fun parse(json: String, dest: String, origin: Location): Trip? {
            val r = JSONObject(json).optJSONArray("routes")?.optJSONObject(0) ?: return null
            val pts = decodePolyline(r.optJSONObject("polyline")?.optString("encodedPolyline").orEmpty())
            if (pts.size < 2) return null
            val cum = DoubleArray(pts.size)
            for (i in 1 until pts.size) cum[i] = cum[i - 1] + haversine(pts[i - 1], pts[i])
            val total = r.optDouble("distanceMeters", cum.last()).takeIf { it > 0 } ?: cum.last()
            val scale = if (cum.last() > 0) total / cum.last() else 1.0
            for (i in cum.indices) cum[i] *= scale
            val intervals = mutableListOf<Interval>()
            val sri = r.optJSONObject("travelAdvisory")?.optJSONArray("speedReadingIntervals")
            if (sri != null) for (i in 0 until sri.length()) {
                val x = sri.getJSONObject(i)
                val a = x.optInt("startPolylinePointIndex", 0).coerceIn(0, pts.lastIndex)
                val b = x.optInt("endPolylinePointIndex", pts.lastIndex).coerceIn(0, pts.lastIndex)
                val sp = when (x.optString("speed")) { "TRAFFIC_JAM" -> Speed.JAM; "SLOW" -> Speed.SLOW; else -> Speed.NORMAL }
                if (b > a) intervals += Interval(cum[a], cum[b], sp)
            }
            val steps = mutableListOf<Step>()
            var acc = 0.0
            var lastRoad: String? = null
            val legs = r.optJSONArray("legs")
            if (legs != null) for (l in 0 until legs.length()) {
                val st = legs.getJSONObject(l).optJSONArray("steps") ?: continue
                for (k in 0 until st.length()) {
                    val x = st.getJSONObject(k)
                    val d = x.optDouble("distanceMeters", 0.0)
                    val instr = x.optJSONObject("navigationInstruction")?.optString("instructions").orEmpty()
                    val road = roadFromInstruction(instr) ?: lastRoad
                    steps += Step(acc, acc + d, road)
                    lastRoad = road
                    acc += d
                }
            }
            return Trip(dest, pts, cum, total, secs(r.optString("duration")), secs(r.optString("staticDuration")).takeIf { it > 0 } ?: secs(r.optString("duration")),
                intervals, steps, System.currentTimeMillis(), origin)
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
