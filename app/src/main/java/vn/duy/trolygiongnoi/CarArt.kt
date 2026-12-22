package vn.duy.trolygiongnoi

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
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
        val tag = Integer.toHexString("$name|$trim|${photo?.lastModified() ?: 0}|v2".hashCode())
        val f = File(dir(ctx), "car_$tag.png")
        if (!f.isFile) runCatching {
            dir(ctx).listFiles { x -> x.name.startsWith("car_") && x.name != PHOTO }?.forEach { it.delete() }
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

    private fun draw(photo: Bitmap?, name: String, trim: String): Bitmap {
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
            p.shader = RadialGradient(s * 0.5f, s * 0.42f, s * 0.5f, 0x442E7DF6, 0x002E7DF6, Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, s, s, p)
            p.shader = null
        }
        // tên xe và phiên bản ở dưới, như thẻ trong mẫu của anh
        p.color = Color.WHITE
        p.textAlign = Paint.Align.CENTER
        p.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        p.letterSpacing = 0.04f
        p.textSize = if (photo != null) s * 0.085f else s * 0.12f
        val nameY = if (photo != null) s * 0.82f else s * 0.5f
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
