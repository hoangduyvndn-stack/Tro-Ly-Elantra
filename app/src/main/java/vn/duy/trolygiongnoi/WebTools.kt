package vn.duy.trolygiongnoi

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Công cụ tra cứu mạng cho Gemma E4B (miễn phí, không cần khoá API):
 *  - Thời tiết: Open-Meteo
 *  - Tin giao thông / tin mới: Google News RSS (lọc trong 1 ngày)
 *  - Tra cứu chung: DuckDuckGo (bản HTML) + đọc nhanh trang đầu
 */
class WebTools(private val context: Context) {

    data class Place(val name: String, val lat: Double, val lon: Double)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun get(url: String) = Jsoup.connect(url)
        .userAgent(UA).timeout(12_000).ignoreContentType(true).followRedirects(true)
        .maxBodySize(3 * 1024 * 1024).execute().body()

    // ---------------- Vị trí ----------------

    fun hasLocationPermission() =
        context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    suspend fun currentLocation(): Location? {
        if (!hasLocationPermission()) return null
        val lm = context.getSystemService(LocationManager::class.java) ?: return null
        val fresh = withTimeoutOrNull(6_000) {
            suspendCancellableCoroutine<Location?> { cont ->
                val provider = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
                    .firstOrNull { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
                if (provider == null) { cont.resume(null); return@suspendCancellableCoroutine }
                lm.getCurrentLocation(provider, null, context.mainExecutor) { loc -> if (cont.isActive) cont.resume(loc) }
            }
        }
        return fresh ?: listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .maxByOrNull { it.time }
    }

    fun hasFineLocation() =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /**
     * Vị trí chính xác nhất lấy được lúc này: hỏi GPS và mạng cùng lúc, GPS đủ chính xác (≤ 50 m) thì dùng ngay,
     * hết giờ thì lấy kết quả chính xác nhất. Không dùng vị trí cũ quá 3 phút (trước đây từng báo nhầm chỗ cũ trên cao tốc).
     */
    @SuppressLint("MissingPermission")
    suspend fun gpsFix(timeoutMs: Long = 10_000): Location? {
        if (!hasLocationPermission()) return null
        val lm = context.getSystemService(LocationManager::class.java) ?: return null
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
        val got = java.util.concurrent.CopyOnWriteArrayList<Location>()
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Unit> { cont ->
                var pending = providers.size
                if (pending == 0) { cont.resume(Unit); return@suspendCancellableCoroutine }
                val signal = android.os.CancellationSignal()
                cont.invokeOnCancellation { signal.cancel() }
                for (p in providers) runCatching {
                    lm.getCurrentLocation(p, signal, context.mainExecutor) { loc ->
                        if (loc != null) got += loc
                        pending--
                        val goodGps = loc != null && loc.provider == LocationManager.GPS_PROVIDER && loc.hasAccuracy() && loc.accuracy <= 50
                        if (cont.isActive && (goodGps || pending == 0)) { signal.cancel(); cont.resume(Unit) }
                    }
                }.onFailure { pending--; if (pending == 0 && cont.isActive) cont.resume(Unit) }
            }
        }
        got.minByOrNull { if (it.hasAccuracy()) it.accuracy else 9999f }?.let { return it }
        val now = System.currentTimeMillis()
        return listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .filter { now - it.time < 3 * 60_000 }
            .minByOrNull { if (it.hasAccuracy()) it.accuracy else 9999f }
    }

    /** Địa chỉ đầy đủ ("130 Hàm Nghi, Thanh Khê, Đà Nẵng") cho câu "anh đang ở đâu". */
    @Suppress("DEPRECATION")
    suspend fun addressOf(loc: Location): String? = withContext(Dispatchers.IO) {
        runCatching {
            val a = Geocoder(context, Locale.forLanguageTag("vi-VN")).getFromLocation(loc.latitude, loc.longitude, 1)?.firstOrNull()
                ?: return@runCatching null
            val line = a.getAddressLine(0)?.takeIf { it.isNotBlank() }
                ?: listOfNotNull(listOfNotNull(a.subThoroughfare, a.thoroughfare).joinToString(" ").ifBlank { null },
                    a.subLocality, a.subAdminArea ?: a.locality, a.adminArea).distinct().joinToString(", ")
            line.replace(Regex(",?\\s*(Việt Nam|Vietnam)\\s*$"), "").replace(Regex(",?\\s*\\d{5,6}\\s*(?=,|$)"), "").trim().trim(',')
        }.getOrNull()?.ifBlank { null }
    }

    @Suppress("DEPRECATION")
    suspend fun placeName(loc: Location): String = withContext(Dispatchers.IO) {
        runCatching {
            Geocoder(context, Locale.forLanguageTag("vi-VN")).getFromLocation(loc.latitude, loc.longitude, 1)
                ?.firstOrNull()?.let { a ->
                    listOfNotNull(a.subLocality, a.subAdminArea ?: a.locality, a.adminArea).distinct().joinToString(", ")
                }
        }.getOrNull().orEmpty().ifBlank { "vị trí hiện tại" }
    }

    /** Nơi anh nói (nếu có), không thì vị trí điện thoại, không nữa thì vị trí mặc định trong Cấu hình. */
    suspend fun resolvePlace(name: String?): Place? = withContext(Dispatchers.IO) {
        if (!name.isNullOrBlank()) geocode(name)?.let { return@withContext it }
        currentLocation()?.let { return@withContext Place(placeName(it), it.latitude, it.longitude) }
        AppConfig.raw("vi_tri_mac_dinh").takeIf { it.isNotBlank() }?.let { geocode(it) }
    }

    private fun geocode(name: String): Place? = runCatching {
        val o = JSONObject(get("https://geocoding-api.open-meteo.com/v1/search?count=1&language=vi&format=json&name=${enc(name)}"))
        val r = o.optJSONArray("results")?.optJSONObject(0) ?: return null
        val label = listOf(r.optString("name"), r.optString("admin1")).filter { it.isNotBlank() }.distinct().joinToString(", ")
        Place(label, r.getDouble("latitude"), r.getDouble("longitude"))
    }.getOrNull()

    // ---------------- Thời tiết ----------------

    suspend fun weather(placeName: String?): String = withContext(Dispatchers.IO) {
        val p = resolvePlace(placeName)
            ?: return@withContext "Không xác định được vị trí (chưa cho phép vị trí và chưa đặt vị trí mặc định)."
        val url = "https://api.open-meteo.com/v1/forecast?latitude=${p.lat}&longitude=${p.lon}" +
            "&current=temperature_2m,apparent_temperature,relative_humidity_2m,precipitation,weather_code,wind_speed_10m" +
            "&hourly=precipitation_probability,weather_code,temperature_2m&forecast_hours=12" +
            "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max,weather_code&forecast_days=2" +
            "&timezone=auto&wind_speed_unit=kmh"
        val o = JSONObject(get(url))
        val c = o.getJSONObject("current")
        val sb = StringBuilder("Thời tiết tại ${p.name} (Open-Meteo, lúc ${c.optString("time").substringAfter('T')}): ")
        sb.append("${describe(c.optInt("weather_code"))}, ${c.optDouble("temperature_2m").fmt()} độ C, cảm giác như ${c.optDouble("apparent_temperature").fmt()} độ, ")
        sb.append("độ ẩm ${c.optInt("relative_humidity_2m")} phần trăm, gió ${c.optDouble("wind_speed_10m").fmt()} km/h, mưa hiện tại ${c.optDouble("precipitation")} mm.\n")
        o.optJSONObject("hourly")?.let { h ->
            val times = h.getJSONArray("time"); val prob = h.getJSONArray("precipitation_probability")
            val code = h.getJSONArray("weather_code"); val temp = h.getJSONArray("temperature_2m")
            sb.append("Vài giờ tới: ")
            for (i in 0 until minOf(times.length(), 12) step 3) {
                sb.append("${times.getString(i).substringAfter('T').substringBefore(':')} giờ ${describe(code.optInt(i))}, ${temp.optDouble(i).fmt()} độ, khả năng mưa ${prob.optInt(i)}%; ")
            }
            sb.append('\n')
        }
        o.optJSONObject("daily")?.let { d ->
            val labels = listOf("Hôm nay", "Ngày mai")
            for (i in 0 until minOf(2, d.getJSONArray("time").length())) {
                sb.append("${labels[i]}: ${describe(d.getJSONArray("weather_code").optInt(i))}, ")
                    .append("${d.getJSONArray("temperature_2m_min").optDouble(i).fmt()} đến ${d.getJSONArray("temperature_2m_max").optDouble(i).fmt()} độ, ")
                    .append("khả năng mưa cao nhất ${d.getJSONArray("precipitation_probability_max").optInt(i)}%.\n")
            }
        }
        sb.toString()
    }

    private fun Double.fmt() = if (isNaN()) "?" else Math.round(this).toString()

    private fun describe(code: Int) = when (code) {
        0 -> "trời quang"
        1 -> "ít mây"
        2 -> "có mây"
        3 -> "nhiều mây, âm u"
        45, 48 -> "có sương mù"
        51, 53, 55 -> "mưa phùn"
        56, 57 -> "mưa phùn lạnh"
        61 -> "mưa nhỏ"
        63 -> "mưa vừa"
        65 -> "mưa to"
        66, 67 -> "mưa lạnh"
        71, 73, 75, 77 -> "có tuyết"
        80 -> "mưa rào nhẹ"
        81 -> "mưa rào"
        82 -> "mưa rào rất to"
        95 -> "có dông"
        96, 99 -> "dông kèm mưa đá"
        else -> "thời tiết không rõ"
    }

    // ---------------- Tin mới (Google News) ----------------

    suspend fun news(query: String, limit: Int = 8, window: String = "1d"): String = withContext(Dispatchers.IO) {
        runCatching {
            val url = "https://news.google.com/rss/search?q=${enc("$query when:$window")}&hl=vi&gl=VN&ceid=VN:vi"
            val doc = Jsoup.parse(get(url), url, Parser.xmlParser())
            val now = System.currentTimeMillis()
            doc.select("item").take(limit).joinToString("\n") { it ->
                val title = it.selectFirst("title")?.text().orEmpty()
                val src = it.selectFirst("source")?.text().orEmpty()
                val date = runCatching {
                    SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).parse(it.selectFirst("pubDate")!!.text())!!.time
                }.getOrNull()
                val ago = date?.let { d -> agoText(now - d) } ?: ""
                "- $title${if (src.isNotBlank() && !title.endsWith(src)) " ($src)" else ""}${if (ago.isNotBlank()) ", $ago" else ""}"
            }
        }.onFailure { Log.w(TAG, "news", it) }.getOrDefault("")
    }

    private fun agoText(ms: Long): String {
        val min = ms / 60_000
        return when {
            min < 60 -> "$min phút trước"
            min < 24 * 60 -> "${min / 60} giờ trước"
            else -> "${min / 1440} ngày trước"
        }
    }

    // ---------------- Tra cứu chung (DuckDuckGo) ----------------

    suspend fun search(query: String, readPages: Int = 2): String = withContext(Dispatchers.IO) {
        runCatching {
            // Thử lần lượt: DuckDuckGo, DuckDuckGo Lite, Bing (máy chủ tìm kiếm hay chặn tạm thời một bên)
            val results = runCatching { ddg(query) }.getOrDefault(emptyList()).ifEmpty {
                runCatching { ddgLite(query) }.getOrDefault(emptyList())
            }.ifEmpty { runCatching { bing(query) }.getOrDefault(emptyList()) }
            Log.i(TAG, "search '$query': ${results.size} kết quả")
            val sb = StringBuilder()
            results.forEach { (t, s, _) -> sb.append("- $t: $s\n") }
            results.take(readPages).forEach { (t, _, url) ->
                runCatching {
                    val d = Jsoup.parse(get(url), url)
                    d.select("script, style, nav, header, footer, aside, form, noscript, iframe").remove()
                    val text = d.select("p, li, td, h1, h2, h3").joinToString(" ") { it.text() }
                        .replace(Regex("\\s+"), " ").take(1800)
                    if (text.length > 200) sb.append("\nTrích trang \"$t\": $text\n")
                }
            }
            sb.toString()
        }.onFailure { Log.w(TAG, "search", it) }.getOrDefault("")
    }

    private fun ddg(query: String): List<Triple<String, String, String>> {
        val html = Jsoup.connect("https://html.duckduckgo.com/html/")
            .userAgent(UA).timeout(12_000).data("q", query).data("kl", "vn-vi").post()
        return html.select("div.result").filterNot { it.hasClass("result--ad") }.take(6).mapNotNull { r ->
            val a = r.selectFirst("a.result__a") ?: return@mapNotNull null
            Triple(a.text(), r.selectFirst(".result__snippet")?.text().orEmpty(), unwrap(a.attr("href")))
        }
    }

    private fun ddgLite(query: String): List<Triple<String, String, String>> {
        val d = Jsoup.parse(get("https://lite.duckduckgo.com/lite/?kl=vn-vi&q=${enc(query)}"))
        val links = d.select("a.result-link")
        val snippets = d.select("td.result-snippet")
        return links.take(6).mapIndexed { i, a -> Triple(a.text(), snippets.getOrNull(i)?.text().orEmpty(), unwrap(a.attr("href"))) }
    }

    private fun bing(query: String): List<Triple<String, String, String>> {
        val d = Jsoup.parse(get("https://www.bing.com/search?setlang=vi&cc=VN&q=${enc(query)}"))
        return d.select("li.b_algo").take(6).mapNotNull { r ->
            val a = r.selectFirst("h2 a") ?: return@mapNotNull null
            Triple(a.text(), r.selectFirst(".b_caption p, p")?.text().orEmpty(), a.attr("href"))
        }
    }

    private fun unwrap(h: String): String {
        var href = h
        Regex("uddg=([^&]+)").find(href)?.let { href = URLDecoder.decode(it.groupValues[1], "UTF-8") }
        if (href.startsWith("//")) href = "https:$href"
        return href
    }

    fun stamp(): String = SimpleDateFormat("HH:mm 'ngày' dd/MM/yyyy", Locale.getDefault()).format(Date())

    companion object {
        private const val TAG = "WebTools"
        private const val UA = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
    }
}
