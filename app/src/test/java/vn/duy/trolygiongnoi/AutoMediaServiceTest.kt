package vn.duy.trolygiongnoi

import android.content.ComponentName
import androidx.media3.session.MediaBrowser
import androidx.media3.session.SessionToken
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import android.os.Looper
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AutoMediaServiceTest {
    private fun <T> com.google.common.util.concurrent.ListenableFuture<T>.await(): T {
        repeat(200) { if (isDone) return get(); shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        return get(1, TimeUnit.SECONDS)
    }

    @Test fun browseTree() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val cn = ComponentName(ctx, AutoMediaService::class.java)
        val svc = org.robolectric.Robolectric.buildService(AutoMediaService::class.java,
            android.content.Intent(androidx.media3.session.MediaLibraryService.SERVICE_INTERFACE).setComponent(cn)).create()
        val binder = svc.get().onBind(android.content.Intent(androidx.media3.session.MediaLibraryService.SERVICE_INTERFACE).setComponent(cn))
        shadowOf(ctx as android.app.Application).setComponentNameAndServiceForBindServiceForIntent(
            android.content.Intent(androidx.media3.session.MediaLibraryService.SERVICE_INTERFACE).setClassName(ctx.packageName, cn.className), cn, binder)
        shadowOf(ctx).setComponentNameAndServiceForBindService(cn, binder)
        val token = SessionToken(ctx, cn)
        val browser = MediaBrowser.Builder(ctx, token).buildAsync().await()
        val root = browser.getLibraryRoot(null).await()
        assertTrue("root ok: ${root.resultCode}", root.resultCode == 0)
        val kids = browser.getChildren(root.value!!.mediaId, 0, 100, null).await()
        assertEquals(4, kids.value!!.size)
        assertEquals("elantra", kids.value!![0].mediaId)
        for (id in listOf("root", "elantra", "e_traffic", "e_listen", "shuffle", "latest", "topics", "quick", "brief", "topic:xe", "khong-co", "a:http://x")) {
            val r = browser.getItem(id).await()
            if (r.resultCode == 0) assertTrue(id, r.value!!.mediaMetadata.isBrowsable != null && r.value!!.mediaMetadata.isPlayable != null)
        }
        val quick = browser.getChildren("quick", 0, 100, null).await()
        assertEquals(2, quick.value!!.size)
        assertTrue("có nút Micro", browser.mediaButtonPreferences.any { it.sessionCommand?.customAction == "vn.duy.trolygiongnoi.MIC" })
        browser.setMediaItem(quick.value!![1]); browser.prepare(); browser.play()
        shadowOf(Looper.getMainLooper()).idle()
        val el = browser.getChildren("elantra", 0, 100, null).await()
        assertEquals(3, el.value!!.size)
        browser.setMediaItem(el.value!![1]); browser.prepare(); browser.play() // Đọc tin tức: làm mới rồi mở micro
        shadowOf(Looper.getMainLooper()).idle()
        browser.release()
    }
}

/** Android Auto dùng giao thức cũ MediaBrowserService: thử đúng đường đó. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AutoLegacyBrowserTest {
    @Test fun legacyBrowse() {
        val ctx = ApplicationProvider.getApplicationContext<android.app.Application>()
        val cn = ComponentName(ctx, AutoMediaService::class.java)
        val intent = android.content.Intent(android.service.media.MediaBrowserService.SERVICE_INTERFACE).setComponent(cn)
        val svc = org.robolectric.Robolectric.buildService(AutoMediaService::class.java, intent).create()
        val binder = svc.get().onBind(intent)
        org.junit.Assert.assertNotNull("binder", binder)
        shadowOf(ctx).setComponentNameAndServiceForBindService(cn, binder)
        var connected = false; var failed = false; var kids: List<android.media.browse.MediaBrowser.MediaItem>? = null
        val hints = android.os.Bundle().apply { putBoolean("android.service.media.extra.RECENT", false) }
        lateinit var b: android.media.browse.MediaBrowser
        b = android.media.browse.MediaBrowser(ctx, cn, object : android.media.browse.MediaBrowser.ConnectionCallback() {
            override fun onConnected() { connected = true
                b.subscribe(b.root, object : android.media.browse.MediaBrowser.SubscriptionCallback() {
                    override fun onChildrenLoaded(p: String, c: MutableList<android.media.browse.MediaBrowser.MediaItem>) { kids = c }
                }) }
            override fun onConnectionFailed() { failed = true }
        }, hints)
        b.connect()
        repeat(300) { if (kids != null || failed) return@repeat; shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
        assertTrue("failed=$failed connected=$connected", connected)
        assertEquals(4, kids?.size)
        // Android Auto hỏi lại từng mục (lần trước app sập ở đây)
        for (id in listOf("root", "elantra", "e_news", "quick", "brief", "khong-co")) {
            var done = false
            b.getItem(id, object : android.media.browse.MediaBrowser.ItemCallback() {
                override fun onItemLoaded(item: android.media.browse.MediaBrowser.MediaItem?) { done = true }
                override fun onError(itemId: String) { done = true }
            })
            repeat(200) { if (done) return@repeat; shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        }
        b.disconnect()
    }
}
