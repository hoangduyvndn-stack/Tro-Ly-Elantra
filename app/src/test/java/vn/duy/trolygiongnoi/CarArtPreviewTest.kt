package vn.duy.trolygiongnoi

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/** Vẽ thử ảnh thẻ xe và ô mục Elantra (bật PREVIEW_DIR để lưu ảnh ra xem). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@org.robolectric.annotation.Config(sdk = [33])
class CarArtPreviewTest {
    private fun save(b: Bitmap, name: String) {
        val dir = System.getenv("PREVIEW_DIR") ?: return
        java.io.File(dir, name).outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun drawsCardAndTiles() {
        val card = CarArt.draw(null, "Elantra CN7", "N Line")
        assertEquals(1024, card.width)
        save(card, "card.png")
        for (t in CarArt.Tile.values()) save(CarArt.drawTile(t), "tile_${t.name.lowercase()}.png")
    }
}
