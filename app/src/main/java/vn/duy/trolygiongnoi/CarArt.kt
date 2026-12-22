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
    private const val CUSTOM = "car_custom.png"
    private const val DEFAULT = "car_default_v1.png"

    private fun dir(ctx: Context) = File(ctx.filesDir, "logos").apply { mkdirs() }

    fun hasCustom(ctx: Context) = File(dir(ctx), CUSTOM).let { it.isFile && it.length() > 0 }

    fun uri(ctx: Context): Uri {
        val f = if (hasCustom(ctx)) File(dir(ctx), CUSTOM) else File(dir(ctx), DEFAULT).also {
            if (!it.isFile) runCatching { it.writeBytes(png(drawDefault(AppConfig.raw("ten").ifBlank { "Elantra" }))) }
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
        File(dir(ctx), CUSTOM).writeBytes(png(out))
        true
    }.getOrDefault(false)

    fun clearCustom(ctx: Context) { File(dir(ctx), CUSTOM).delete() }

    private fun drawDefault(name: String): Bitmap {
        val s = SIZE.toFloat()
        val b = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        // nền xanh đen
        p.shader = LinearGradient(0f, 0f, s, s, 0xFF0A1220.toInt(), 0xFF140A10.toInt(), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, s, s, p)
        // quầng xanh và đỏ
        p.shader = RadialGradient(s * 0.25f, s * 0.3f, s * 0.6f, 0x552E7DF6, 0x002E7DF6, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, s, s, p)
        p.shader = RadialGradient(s * 0.85f, s * 0.85f, s * 0.55f, 0x66E4002B, 0x00E4002B, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, s, s, p)
        p.shader = null
        // đường mảnh chéo
        p.color = 0x22FFFFFF; p.strokeWidth = 2f
        for (i in 0..5) c.drawLine(s * (0.1f + i * 0.18f), 0f, s * (i * 0.18f - 0.3f), s, p)
        // vệt đèn đỏ
        p.shader = LinearGradient(s * 0.1f, 0f, s * 0.9f, 0f, intArrayOf(0x00E4002B, 0xFFE4002B.toInt(), 0x00E4002B), null, Shader.TileMode.CLAMP)
        c.drawRect(s * 0.1f, s * 0.7f, s * 0.9f, s * 0.7f + 6f, p)
        p.shader = null
        // chữ
        p.color = Color.WHITE
        p.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        p.textAlign = Paint.Align.CENTER
        p.letterSpacing = 0.12f
        p.textSize = s * 0.15f
        c.drawText(name.uppercase(), s / 2, s * 0.5f, p)
        // khung N Line
        p.letterSpacing = 0f
        p.textSize = s * 0.075f
        p.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD_ITALIC)
        val label = "N Line"
        val w = p.measureText(label) + s * 0.08f
        val box = RectF(s / 2 - w / 2, s * 0.56f, s / 2 + w / 2, s * 0.56f + s * 0.11f)
        p.style = Paint.Style.STROKE; p.strokeWidth = 6f; p.color = 0xFFE4002B.toInt()
        c.drawRoundRect(box, 18f, 18f, p)
        p.style = Paint.Style.FILL; p.color = Color.WHITE
        c.drawText(label, s / 2, box.centerY() - (p.descent() + p.ascent()) / 2, p)
        return b
    }

    private fun png(b: Bitmap) = java.io.ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
}
