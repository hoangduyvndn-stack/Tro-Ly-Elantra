package vn.duy.trolygiongnoi

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import java.io.File

/**
 * Ảnh lớn của mục "Trò chuyện với Elantra" trên Android Auto (Android Auto hiện ảnh này bên phải và lấy màu nền theo ảnh).
 * Anh chọn ảnh xe của mình trong Cấu hình; chưa chọn thì dùng ảnh vẽ sẵn tông tối, viền đỏ N Line.
 */
object CarArt {
    private const val SIZE = 1024
    /** Ảnh gốc anh chọn (đã cắt vuông); ảnh hiện trên xe được vẽ lại từ ảnh này kèm tên xe. */
    private const val PHOTO = "car_photo.png"

    private fun dir(ctx: Context) = File(ctx.filesDir, "logos").apply { mkdirs() }

    fun hasCustom(ctx: Context) = File(dir(ctx), PHOTO).let { it.isFile && it.length() > 0 }

    /** Ảnh vuông kiểu thẻ: ảnh xe phía trên (hoặc nền tối có chữ), tên xe và phiên bản ở dưới. Vẽ lại khi đổi ảnh hay đổi tên xe. */
    fun uri(ctx: Context): Uri {
        val name = AppConfig.raw("ten_xe").ifBlank { "Elantra CN7" }
        val trim = AppConfig.raw("phien_ban_xe")
        val photo = File(dir(ctx), PHOTO).takeIf { it.isFile && it.length() > 0 }
        val tag = Integer.toHexString("$name|$trim|${photo?.lastModified() ?: 0}|v3".hashCode())
        val f = File(dir(ctx), "car_$tag.png")
        if (!f.isFile) runCatching {
            dir(ctx).listFiles { x -> x.name.startsWith("car_") && x.name != PHOTO && x.name != f.name }?.forEach { it.delete() }
            val bmp = photo?.let { BitmapFactory.decodeFile(it.path) }
            f.writeBytes(png(draw(bmp, name, trim)))
        }
        return Uri.parse("content://${NewsLogos.AUTHORITY}/${f.name}?v=${f.lastModified()}")
    }

    /** Lưu ảnh anh chọn: cắt giữa thành hình vuông 1024 điểm ảnh. */
    fun saveCustom(ctx: Context, src: Uri): Boolean = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        ctx.contentResolver.openInputStream(src)!!.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= SIZE) sample *= 2
        val bmp = ctx.contentResolver.openInputStream(src)!!.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return false
        val side = minOf(bmp.width, bmp.height)
        val out = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(bmp, Rect((bmp.width - side) / 2, (bmp.height - side) / 2, (bmp.width + side) / 2, (bmp.height + side) / 2),
            Rect(0, 0, SIZE, SIZE), Paint(Paint.FILTER_BITMAP_FLAG))
        File(dir(ctx), PHOTO).writeBytes(png(out))
        true
    }.getOrDefault(false)

    fun clearCustom(ctx: Context) { File(dir(ctx), PHOTO).delete() }

    /**
     * Xe sedan trắng nhìn ngang (vẽ bằng nét, không dùng ảnh có bản quyền): thân trắng, kính tối, mâm bạc, viền đỏ N Line ở sườn.
     * Vẽ trong khung [l, t, r, b] (tỉ lệ khoảng 2,6 : 1), đầu xe quay sang trái.
     */
    internal fun drawSedan(c: Canvas, l: Float, t: Float, r: Float, b: Float) {
        val w = r - l; val h = b - t
        fun X(f: Float) = l + w * f
        fun Y(f: Float) = t + h * f
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        // bóng dưới gầm
        p.shader = RadialGradient(X(0.5f), Y(0.97f), w * 0.5f, 0xAA000000.toInt(), 0x00000000, Shader.TileMode.CLAMP)
        c.save(); c.scale(1f, 0.12f, X(0.5f), Y(0.97f)); c.drawCircle(X(0.5f), Y(0.97f), w * 0.5f, p); c.restore()
        p.shader = null
        // thân xe
        val body = Path().apply {
            moveTo(X(0.03f), Y(0.80f))
            cubicTo(X(0.005f), Y(0.70f), X(0.01f), Y(0.58f), X(0.05f), Y(0.53f))   // cản trước
            cubicTo(X(0.12f), Y(0.47f), X(0.25f), Y(0.44f), X(0.36f), Y(0.40f))   // nắp capo
            cubicTo(X(0.42f), Y(0.30f), X(0.48f), Y(0.16f), X(0.56f), Y(0.12f))   // kính lái
            cubicTo(X(0.64f), Y(0.08f), X(0.74f), Y(0.09f), X(0.80f), Y(0.14f))   // mui
            cubicTo(X(0.86f), Y(0.20f), X(0.92f), Y(0.30f), X(0.97f), Y(0.36f))   // đuôi fastback
            cubicTo(X(0.995f), Y(0.40f), X(1.0f), Y(0.55f), X(0.99f), Y(0.70f))   // đuôi xe
            cubicTo(X(0.985f), Y(0.78f), X(0.97f), Y(0.82f), X(0.94f), Y(0.83f))
            lineTo(X(0.06f), Y(0.83f))
            close()
        }
        p.shader = LinearGradient(0f, Y(0.1f), 0f, Y(0.85f), intArrayOf(0xFFFFFFFF.toInt(), 0xFFF1F3F6.toInt(), 0xFFB9C0CA.toInt()),
            floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        c.drawPath(body, p)
        p.shader = null
        // kính
        val glass = Path().apply {
            moveTo(X(0.385f), Y(0.405f))
            cubicTo(X(0.44f), Y(0.30f), X(0.49f), Y(0.19f), X(0.565f), Y(0.165f))
            cubicTo(X(0.64f), Y(0.135f), X(0.73f), Y(0.14f), X(0.785f), Y(0.18f))
            cubicTo(X(0.83f), Y(0.22f), X(0.87f), Y(0.29f), X(0.905f), Y(0.36f))
            cubicTo(X(0.80f), Y(0.39f), X(0.55f), Y(0.41f), X(0.385f), Y(0.405f))
            close()
        }
        p.shader = LinearGradient(0f, Y(0.14f), 0f, Y(0.41f), 0xFF2A3442.toInt(), 0xFF0B0F15.toInt(), Shader.TileMode.CLAMP)
        c.drawPath(glass, p)
        p.shader = null
        // phản chiếu trên kính và trụ B
        p.color = 0x33FFFFFF
        c.drawPath(Path().apply { moveTo(X(0.47f), Y(0.33f)); lineTo(X(0.56f), Y(0.19f)); lineTo(X(0.60f), Y(0.19f)); lineTo(X(0.51f), Y(0.34f)); close() }, p)
        p.color = 0xFFE9ECF0.toInt(); p.style = Paint.Style.STROKE; p.strokeWidth = w * 0.012f
        c.drawLine(X(0.655f), Y(0.15f), X(0.645f), Y(0.40f), p)
        // đường gân vai và khe cửa
        p.color = 0x55707A88; p.strokeWidth = w * 0.004f
        c.drawPath(Path().apply { moveTo(X(0.08f), Y(0.53f)); cubicTo(X(0.4f), Y(0.47f), X(0.7f), Y(0.45f), X(0.97f), Y(0.43f)) }, p)
        c.drawLine(X(0.45f), Y(0.43f), X(0.47f), Y(0.80f), p)
        c.drawLine(X(0.655f), Y(0.42f), X(0.66f), Y(0.80f), p)
        p.style = Paint.Style.FILL
        // viền đỏ N Line ở sườn
        p.color = 0xFFE4002B.toInt()
        c.drawRect(X(0.30f), Y(0.785f), X(0.74f), Y(0.80f), p)
        // đèn pha và đèn hậu
        p.color = 0xFF1A2230.toInt()
        c.drawPath(Path().apply { moveTo(X(0.02f), Y(0.56f)); lineTo(X(0.12f), Y(0.50f)); lineTo(X(0.13f), Y(0.53f)); lineTo(X(0.03f), Y(0.60f)); close() }, p)
        p.color = 0xFFDDF3FF.toInt(); p.strokeWidth = w * 0.004f; p.style = Paint.Style.STROKE
        c.drawLine(X(0.025f), Y(0.565f), X(0.12f), Y(0.505f), p)
        p.style = Paint.Style.FILL
        p.color = 0xFFD0102A.toInt()
        c.drawPath(Path().apply { moveTo(X(0.94f), Y(0.40f)); lineTo(X(0.995f), Y(0.43f)); lineTo(X(0.995f), Y(0.47f)); lineTo(X(0.935f), Y(0.45f)); close() }, p)
        // hốc bánh và bánh xe
        for (cx in floatArrayOf(0.20f, 0.80f)) {
            val x = X(cx); val y = Y(0.80f); val R = h * 0.20f
            p.color = 0xFF0C1118.toInt(); c.drawCircle(x, y, R * 1.12f, p)
            p.color = 0xFF16191F.toInt(); c.drawCircle(x, y, R, p)
            p.shader = RadialGradient(x - R * 0.2f, y - R * 0.2f, R * 0.7f, 0xFFE6E9EE.toInt(), 0xFF7C8591.toInt(), Shader.TileMode.CLAMP)
            c.drawCircle(x, y, R * 0.66f, p)
            p.shader = null
            p.color = 0xFF2B3038.toInt()
            for (k in 0 until 5) {
                val a = Math.toRadians(k * 72.0 - 90)
                val dx = Math.cos(a).toFloat(); val dy = Math.sin(a).toFloat()
                p.strokeWidth = R * 0.12f; p.style = Paint.Style.STROKE
                c.drawLine(x + dx * R * 0.18f, y + dy * R * 0.18f, x + dx * R * 0.62f, y + dy * R * 0.62f, p)
                p.style = Paint.Style.FILL
            }
            p.color = 0xFFC9CED6.toInt(); c.drawCircle(x, y, R * 0.14f, p)
        }
    }

    // ---------------- Ô mục "Elantra" trên Android Auto ----------------

    enum class Tile { TRAFFIC, NEWS, LISTEN }

    fun tileUri(ctx: Context, kind: Tile): Uri {
        val f = File(dir(ctx), "tile_elantra_${kind.name.lowercase()}_v1.png")
        if (!f.isFile) runCatching { f.writeBytes(png(drawTile(kind))) }
        return Uri.parse("content://${NewsLogos.AUTHORITY}/${f.name}?v=${f.lastModified()}")
    }

    /** Ô vuông nền tối có quầng màu và biểu tượng trắng: đường đi (xanh), tờ báo (cam), micro (đỏ). */
    internal fun drawTile(kind: Tile): Bitmap {
        val n = 512; val s = n.toFloat()
        val b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val accent = when (kind) { Tile.TRAFFIC -> 0xFF1E88E5.toInt(); Tile.NEWS -> 0xFFF59E0B.toInt(); Tile.LISTEN -> 0xFFE4002B.toInt() }
        p.shader = LinearGradient(0f, 0f, s, s, 0xFF151C28.toInt(), 0xFF0A0E15.toInt(), Shader.TileMode.CLAMP)
        c.drawRoundRect(RectF(0f, 0f, s, s), s * 0.12f, s * 0.12f, p)
        p.shader = RadialGradient(s * 0.5f, s * 0.46f, s * 0.42f, (accent and 0x00FFFFFF) or 0x77000000, accent and 0x00FFFFFF, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, s, s, p)
        p.shader = null
        // vòng tròn nhấn màu
        p.color = accent; p.style = Paint.Style.STROKE; p.strokeWidth = s * 0.018f
        c.drawCircle(s / 2, s * 0.46f, s * 0.27f, p)
        p.style = Paint.Style.FILL; p.color = Color.WHITE
        val cx = s / 2; val cy = s * 0.46f; val u = s * 0.01f
        when (kind) {
            Tile.TRAFFIC -> {
                // con đường thu nhỏ về chân trời, vạch giữa đứt khúc, ghim vị trí
                c.drawPath(Path().apply { moveTo(cx - 14 * u, cy + 16 * u); lineTo(cx - 3 * u, cy - 14 * u); lineTo(cx + 3 * u, cy - 14 * u); lineTo(cx + 14 * u, cy + 16 * u); close() }, p)
                p.color = accent
                for (k in 0 until 3) { val y0 = cy + 12 * u - k * 10 * u; c.drawRect(cx - 1.2f * u + k * 0.3f * u, y0 - 5 * u, cx + 1.2f * u - k * 0.3f * u, y0, p) }
                p.color = Color.WHITE
                c.drawCircle(cx + 12 * u, cy - 12 * u, 6 * u, p)
                c.drawPath(Path().apply { moveTo(cx + 6.6f * u, cy - 9 * u); lineTo(cx + 12 * u, cy); lineTo(cx + 17.4f * u, cy - 9 * u); close() }, p)
                p.color = accent; c.drawCircle(cx + 12 * u, cy - 12 * u, 2.4f * u, p)
            }
            Tile.NEWS -> {
                // tờ báo: trang giấy, ô ảnh và các dòng chữ
                c.drawRoundRect(RectF(cx - 15 * u, cy - 13 * u, cx + 15 * u, cy + 15 * u), 3 * u, 3 * u, p)
                p.color = accent
                c.drawRoundRect(RectF(cx - 11 * u, cy - 9 * u, cx - 1 * u, cy + 1 * u), 1.5f * u, 1.5f * u, p)
                p.color = 0xFF3A4352.toInt()
                c.drawRect(cx + 2 * u, cy - 9 * u, cx + 11 * u, cy - 6.5f * u, p)
                c.drawRect(cx + 2 * u, cy - 3.5f * u, cx + 11 * u, cy - 1 * u, p)
                for (k in 0 until 3) c.drawRect(cx - 11 * u, cy + 4 * u + k * 3.6f * u, cx + 11 * u, cy + 5.8f * u + k * 3.6f * u, p)
            }
            Tile.LISTEN -> {
                // micro và sóng âm hai bên
                c.drawRoundRect(RectF(cx - 5 * u, cy - 15 * u, cx + 5 * u, cy + 4 * u), 5 * u, 5 * u, p)
                p.style = Paint.Style.STROKE; p.strokeWidth = 2.2f * u; p.strokeCap = Paint.Cap.ROUND
                c.drawArc(RectF(cx - 9 * u, cy - 8 * u, cx + 9 * u, cy + 9 * u), 0f, 180f, false, p)
                c.drawLine(cx, cy + 9 * u, cx, cy + 14 * u, p)
                c.drawLine(cx - 5 * u, cy + 14 * u, cx + 5 * u, cy + 14 * u, p)
                p.color = accent
                for ((dx, hh) in listOf(14f to 6f, 18.5f to 10f, 23f to 4f)) {
                    c.drawLine(cx - dx * u, cy - 4 * u - hh * u / 2, cx - dx * u, cy - 4 * u + hh * u / 2, p)
                    c.drawLine(cx + dx * u, cy - 4 * u - hh * u / 2, cx + dx * u, cy - 4 * u + hh * u / 2, p)
                }
                p.style = Paint.Style.FILL
            }
        }
        // vạch màu dưới đáy
        p.color = accent
        c.drawRoundRect(RectF(s * 0.36f, s * 0.88f, s * 0.64f, s * 0.9f), 4f, 4f, p)
        return b
    }

    internal fun draw(photo: Bitmap?, name: String, trim: String): Bitmap {
        val s = SIZE.toFloat()
        val b = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, s, s, 0xFF101826.toInt(), 0xFF0A0E16.toInt(), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, s, s, p)
        p.shader = null
        p.color = 0x18FFFFFF; p.strokeWidth = 2f
        for (i in 0..5) c.drawLine(s * (0.1f + i * 0.18f), 0f, s * (i * 0.18f - 0.3f), s * 0.75f, p)
        if (photo != null) {
            // ảnh xe chiếm phần trên, mờ dần xuống phần chữ
            c.drawBitmap(photo, Rect(0, 0, photo.width, photo.height), RectF(s * 0.04f, s * 0.02f, s * 0.96f, s * 0.94f), Paint(Paint.FILTER_BITMAP_FLAG))
            p.shader = LinearGradient(0f, s * 0.5f, 0f, s, 0x000A0E16, 0xF20A0E16.toInt(), Shader.TileMode.CLAMP)
            c.drawRect(0f, s * 0.5f, s, s, p)
            p.shader = null
        } else {
            // chưa chọn ảnh: xe trắng vẽ sẵn, quầng xanh phía sau, ánh đỏ dưới gầm
            p.shader = RadialGradient(s * 0.5f, s * 0.42f, s * 0.55f, 0x552E7DF6, 0x002E7DF6, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, s, s, p)
            p.shader = RadialGradient(s * 0.5f, s * 0.66f, s * 0.45f, 0x44E4002B, 0x00E4002B, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, s, s, p)
            p.shader = null
            drawSedan(c, s * 0.06f, s * 0.30f, s * 0.94f, s * 0.64f)
        }
        // tên xe và phiên bản ở dưới, như thẻ trong mẫu của anh
        p.color = Color.WHITE
        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        p.letterSpacing = 0.04f
        p.textSize = s * 0.085f
        val nameY = s * 0.82f
        c.drawText(name.uppercase(), s / 2, nameY, p, maxW = s * 0.9f)
        if (trim.isNotBlank()) {
            p.typeface = Typeface.DEFAULT
            p.letterSpacing = 0f
            p.color = 0xFFB8C0CC.toInt()
            p.textSize = s * 0.055f
            c.drawText(trim, s / 2, nameY + s * 0.08f, p, maxW = s * 0.9f)
        }
        return b
    }

    /** Vẽ chữ, tự thu nhỏ nếu dài quá. */
    private fun Canvas.drawText(t: String, x: Float, y: Float, p: Paint, maxW: Float) {
        val w = p.measureText(t)
        if (w > maxW) p.textSize *= maxW / w
        drawText(t, x, y, p)
    }

    private fun png(b: Bitmap) = java.io.ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
}
