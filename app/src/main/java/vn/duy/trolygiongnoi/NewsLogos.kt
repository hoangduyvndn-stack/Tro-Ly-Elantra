package vn.duy.trolygiongnoi

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Logo của từng trang báo, để Android Auto hiện đúng logo báo đang đọc.
 * Tải một lần rồi lưu vào máy (filesDir/logos); chưa tải được thì vẽ tạm ô chữ cái tên báo.
 */
object NewsLogos {
    private const val SIZE = 320
    private val cache = ConcurrentHashMap<String, ByteArray>()
    private val tried = ConcurrentHashMap.newKeySet<String>()

    fun hostOf(link: String): String = runCatching { Uri.parse(link).host.orEmpty() }.getOrDefault("")
        .removePrefix("www.").removePrefix("m.")

    private fun dir(ctx: Context) = File(ctx.filesDir, "logos").apply { mkdirs() }

    const val AUTHORITY = "vn.duy.trolygiongnoi.logos"

    /** Địa chỉ content:// của logo (Android Auto tự đọc ảnh qua LogoProvider). */
    fun uriFor(ctx: Context, link: String, source: String): Uri {
        val host = hostOf(link).ifBlank { source.lowercase().replace(Regex("[^a-z0-9]"), "") }.ifBlank { "news" }
        val real = File(dir(ctx), "$host.png")
        val name = if (real.isFile && real.length() > 0) "$host.png" else {
            val tile = File(dir(ctx), "tile_$host.png")
            if (!tile.isFile) runCatching { tile.writeBytes(letterTile(source.ifBlank { host })) }
            "tile_$host.png"
        }
        return Uri.parse("content://$AUTHORITY/$name?v=${File(dir(ctx), name).lastModified()}")
    }

    fun fileFor(ctx: Context, name: String): File? {
        if (!Regex("[a-z0-9._-]+\\.png").matches(name)) return null
        return File(dir(ctx), name).takeIf { it.isFile }
    }

    /** Ảnh logo (PNG) cho bài báo; luôn có ảnh (logo thật nếu đã tải, không thì ô chữ). */
    fun bytesFor(ctx: Context, link: String, source: String): ByteArray {
        val host = hostOf(link).ifBlank { source.lowercase() }
        cache[host]?.let { return it }
        val f = File(dir(ctx), "$host.png")
        if (f.isFile && f.length() > 0) return f.readBytes().also { cache[host] = it }
        return cache.getOrPut("tile:$host") { letterTile(source.ifBlank { host }) }
    }

    /** Tải logo cho các báo chưa có (chạy nền). */
    fun ensure(ctx: Context, links: List<Pair<String, String>>) {
        for ((link, _) in links) {
            val host = hostOf(link)
            if (host.isBlank() || !tried.add(host)) continue
            val f = File(dir(ctx), "$host.png")
            if (f.isFile && f.length() > 0) continue
            val bmp = download(host) ?: continue
            runCatching {
                val png = card(bmp)
                f.writeBytes(png)
                cache[host] = png
                cache.remove("tile:$host")
            }.onFailure { Log.w("NewsLogos", "save $host", it) }
        }
    }

    private fun download(host: String): Bitmap? {
        val candidates = mutableListOf<String>()
        // Logo to (apple-touch-icon / icon) khai báo trong trang chủ
        runCatching {
            val doc = org.jsoup.Jsoup.connect("https://$host/").userAgent(UA).timeout(8000).get()
            doc.select("link[rel~=(?i)apple-touch-icon], link[rel~=(?i)^icon$], link[rel~=(?i)shortcut icon], meta[property=og:logo]")
                .sortedByDescending { it.attr("sizes").substringBefore('x').toIntOrNull() ?: if (it.attr("rel").contains("apple")) 180 else 0 }
                .mapNotNull { it.absUrl("href").ifBlank { it.absUrl("content") }.ifBlank { null } }
                .filterNot { it.endsWith(".svg") }
                .forEach { candidates += it }
        }
        candidates += "https://www.google.com/s2/favicons?domain=$host&sz=256"
        candidates += "https://icons.duckduckgo.com/ip3/$host.ico"
        candidates += "https://$host/favicon.ico"
        for (u in candidates.distinct()) {
            val b = runCatching { fetch(u) }.getOrNull() ?: continue
            if (b.width >= 32 && b.height >= 32) return b
        }
        return null
    }

    private fun fetch(url: String): Bitmap? {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8000; c.readTimeout = 8000
        c.setRequestProperty("User-Agent", UA)
        return try {
            if (c.responseCode !in 200..299) null else c.inputStream.use { BitmapFactory.decodeStream(it) }
        } finally { c.disconnect() }
    }

    /** Đặt logo vào giữa ô vuông nền trắng bo góc cho dễ nhìn trên màn hình xe tối. */
    private fun card(src: Bitmap): ByteArray {
        val out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        p.color = Color.WHITE
        cv.drawRoundRect(RectF(0f, 0f, SIZE.toFloat(), SIZE.toFloat()), 48f, 48f, p)
        val box = SIZE * 0.72f
        val scale = minOf(box / src.width, box / src.height)
        val w = src.width * scale; val h = src.height * scale
        cv.drawBitmap(src, null, RectF((SIZE - w) / 2, (SIZE - h) / 2, (SIZE + w) / 2, (SIZE + h) / 2), p)
        return png(out)
    }

    private fun letterTile(name: String): ByteArray {
        val out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        val colors = intArrayOf(0xFF1565C0.toInt(), 0xFFC62828.toInt(), 0xFF2E7D32.toInt(), 0xFF6A1B9A.toInt(), 0xFFEF6C00.toInt())
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = colors[(name.hashCode() and 0x7fffffff) % colors.size] }
        cv.drawRoundRect(RectF(0f, 0f, SIZE.toFloat(), SIZE.toFloat()), 48f, 48f, p)
        val label = name.trim().take(if (name.length <= 6) 6 else 2).ifBlank { "?" }
        p.color = Color.WHITE
        p.textAlign = Paint.Align.CENTER
        p.isFakeBoldText = true
        p.textSize = if (label.length <= 2) SIZE * 0.42f else SIZE * 0.6f / label.length * 1.6f
        cv.drawText(label, SIZE / 2f, SIZE / 2f - (p.descent() + p.ascent()) / 2, p)
        return png(out)
    }

    private fun png(b: Bitmap) = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    private const val UA = "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36"
}
