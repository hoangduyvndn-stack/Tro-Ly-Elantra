package vn.duy.trolygiongnoi

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import androidx.annotation.OptIn
import android.os.Handler
import android.os.Looper
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.CommandButton
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.launch

/**
 * Trợ lý Elantra trên Android Auto (loại app "media" — loại duy nhất Android Auto cho phép cài ngoài Play Store).
 * Màn hình xe hiện các thư mục: Tin mới, Chủ đề, Nghe nhanh. Chọn một tin là Elantra đọc, tự sang tin sau.
 * Nói với trợ lý của xe: "Play tin công nghệ on Trợ lý Elantra" → tìm và đọc tin theo chủ đề.
 */
@OptIn(UnstableApi::class)
class AutoMediaService : MediaLibraryService() {

    private val app get() = application as App
    private var session: MediaLibrarySession? = null
    private lateinit var player: SpeechPlayer
    /** Danh sách đã hiện cho xe gần nhất, để chọn một tin thì phát cả danh sách từ tin đó. */
    private val lastLists = mutableMapOf<String, List<MediaItem>>()
    private var lastSearch: List<MediaItem> = emptyList()
    private var voice: CarVoice? = null
    private var assistant: Assistant? = null

    private val micCommand = SessionCommand(CMD_MIC, Bundle.EMPTY)
    private val micButton get() = CommandButton.Builder(CommandButton.ICON_UNDEFINED)
        .setCustomIconResId(R.drawable.ic_car_mic)
        .setDisplayName("Micro – nói với Elantra")
        .setSessionCommand(micCommand)
        .setSlots(CommandButton.SLOT_FORWARD_SECONDARY, CommandButton.SLOT_OVERFLOW)
        .build()

    override fun onCreate() {
        super.onCreate()
        player = SpeechPlayer(app) { textFor(it) }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        session = MediaLibrarySession.Builder(this, WheelPlayer(player), Callback())
            .setSessionActivity(open)
            .setMediaButtonPreferences(listOf(micButton))
            .build()
        player.onChatPlay = { startTalk() }
        ReadTracker.readListeners += onArticleRead
        onNewsUpdated = { main.post { latestIds.clear(); notifyLists() } }
        wakeHandler = { kind, cmd -> onWake(kind, cmd) }
        app.speaker.observers += replyListener
        app.scope.launch {
            if (app.news.articles.isEmpty()) app.news.loadCache()
            app.news.refreshIfStale(30)
            fetchLogos()
        }
    }

    private suspend fun fetchLogos() {
        val links = app.news.articles.distinctBy { NewsLogos.hostOf(it.link) }.map { it.link to it.source }
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { runCatching { NewsLogos.ensure(this@AutoMediaService, links) } }
    }

    // ---------------- Nút Micro: trò chuyện với Elantra ngay trên xe ----------------

    private val chatItem get() = MediaItem.Builder().setMediaId(CHAT).setMediaMetadata(
        MediaMetadata.Builder().setTitle("Trò chuyện với ${AppConfig.raw("ten").ifBlank { "Elantra" }}")
            .setIsBrowsable(false).setIsPlayable(true).setMediaType(MediaMetadata.MEDIA_TYPE_NEWS)
            .setAlbumTitle("AI Assistant • ${AppConfig.raw("ten_xe").ifBlank { "Elantra CN7" }}")
            .setArtworkUri(CarArt.uri(this)).build()
    ).build()

    private fun ensureAssistant(): Assistant =
        assistant ?: Assistant(app, app.scope) { _ -> }.also { assistant = it } // chữ trên xe đi theo từng câu đang đọc (SpeechPlayer.onSentence)

    private fun ensureVoice(): CarVoice = voice ?: CarVoice(this, app,
        onStatus = { player.showLine(it) },
        onHeard = { text, all ->
            replyRounds = 0
            if (askingMidArticle) {
                askingMidArticle = false
                // Hỏi về bài đang đọc: trả lời rồi đọc tiếp; lệnh khác thì làm như thường
                if ((ArticleAsk.isReplay(text) || Assistant.routeName(text, newsMode = true) == "llm") && ArticleAsk.handle(app, text)) return@CarVoice
                app.speaker.cancel()
                player.beginChat(chatItem, "Anh: $text")
            }
            player.showLine("Anh: $text")
            ensureAssistant().handle(text, all)
        },
        onFail = { if (askingMidArticle) { askingMidArticle = false; app.speaker.resumeHeld() } }).also { voice = it }

    /** Bấm micro khi đang đọc báo: giữ chỗ bài đang đọc, nghe anh hỏi. */
    private var askingMidArticle = false

    /** Nút Micro: bấm lần nữa khi đang nghe thì thôi nghe. [keep] = đang nghe thì cứ nghe tiếp (nút trên vô lăng). */
    private fun startTalk(status: String = "Em đang nghe anh nói…", keep: Boolean = false) {
        val a = ensureAssistant()
        val v = ensureVoice()
        if (keep && v.listening) return
        if (app.speaker.readingNews && app.speaker.hold()) {
            askingMidArticle = true
            player.showLine("Em đang nghe anh hỏi…")
            v.listen(keepSpeech = true)
            return
        }
        a.cancel()
        player.beginChat(chatItem, status)
        v.listen()
    }

    // ---- Elantra hỏi lại (đi tới đâu, chưa nghe rõ…): nói xong tự mở micro nghe anh trả lời, tối đa 3 lần ----
    private var replyRounds = 0
    private val replyListen = Runnable {
        if (player.active && app.speaker.state == Speaker.State.IDLE && voice?.listening != true && replyRounds < 3) {
            replyRounds++
            startTalk("Em đang nghe anh trả lời…", keep = true)
        }
    }
    private val replyListener = object : Speaker.Listener {
        override fun onStateChanged(state: Speaker.State) {
            val a = assistant ?: return
            if (state == Speaker.State.IDLE && a.awaitingReply && AppConfig.bool("bao_can_tra_loi")) {
                a.awaitingReply = false
                main.removeCallbacks(replyListen); main.postDelayed(replyListen, 500)
            }
        }
    }

    /** Mục Elantra: làm mới cuộc trò chuyện, vào thẳng chế độ anh chọn rồi nghe. */
    private fun startMode(m: Assistant.Mode) {
        voice?.stop()
        val a = ensureAssistant()
        a.cancel()
        a.resetContext()
        a.startMode(m)
        startTalk(when (m) {
            Assistant.Mode.TRAFFIC -> "Anh muốn đi đâu? Em kiểm tra đường liền…"
            Assistant.Mode.NEWS -> "Anh muốn nghe tin gì? Tin mới, game, phim, xe…"
            Assistant.Mode.CHAT -> "Em đang nghe anh nói…"
        })
    }

    /** Nút tiến trên vô lăng: mở micro nghe anh nói. */
    private fun wheelNext() = startTalk(keep = true)

    /** Nút lùi trên vô lăng: ngắt hết, quên cuộc nói chuyện (như "khởi động lại") rồi mở micro. */
    private fun wheelBack() {
        voice?.stop()
        val a = ensureAssistant()
        a.cancel()
        a.resetContext()
        startTalk("Đã làm mới, em đang nghe anh nói…")
    }

    /** Bộ nghe nền nghe được lệnh khi app không mở trên điện thoại: nếu Elantra đang phát trên xe thì làm ngay trên xe. */
    private fun onWake(kind: WakeEngine.Kind, cmd: String): Boolean {
        if (!player.active) return false
        when (kind) {
            WakeEngine.Kind.STOP -> { voice?.stop(); assistant?.cancel(); app.speaker.cancel() }
            WakeEngine.Kind.HUSH -> startTalk(keep = true)
            WakeEngine.Kind.WAKE -> if (cmd.split(' ').count { it.isNotBlank() } >= 2 && !Assistant.isStop(cmd)) {
                val a = ensureAssistant()
                a.cancel()
                player.beginChat(chatItem, "Anh: $cmd")
                a.handle(app.voice.correct(cmd), listOf(cmd))
            } else startTalk(keep = true)
        }
        return true
    }

    /**
     * Trình phát đưa cho Android Auto: nút tiến/lùi (trên vô lăng hay trên màn hình) không chuyển bài nữa
     * mà gọi Elantra nghe. Bấm vào một bài trong danh sách vẫn đọc bài đó như cũ.
     * Chỉ có tác dụng khi Elantra đang là nguồn phát; lúc nghe YouTube Music thì nút vẫn điều khiển nhạc.
     */
    private inner class WheelPlayer(p: SpeechPlayer) : ForwardingPlayer(p) {
        override fun seekToNext() = wheelNext()
        override fun seekToNextMediaItem() = wheelNext()
        override fun seekToPrevious() = wheelBack()
        override fun seekToPreviousMediaItem() = wheelBack()
    }

    // ---------------- Danh sách "Tin mới": ngẫu nhiên, bài nghe quá nửa tự được thay ----------------

    private val main = Handler(Looper.getMainLooper())
    private val latestIds = mutableListOf<String>()

    /** 30 tin chưa nghe, chọn ngẫu nhiên trong các tin mới nhất; giữ nguyên thứ tự cho tới khi có bài bị gỡ hay tin mới về. */
    private fun latestArticles(): List<Article> {
        val unread = app.news.articles.filter { !ReadTracker.isRead(it.link) }
        val byLink = unread.associateBy { it.link }
        latestIds.retainAll { it in byLink }
        if (latestIds.size < LATEST_SIZE) {
            // Lấy đều các báo (mỗi báo tối đa phần bằng nhau trong các tin mới nhất), để báo ít tin vẫn có mặt
            val bySrc = unread.groupBy { it.source }
            val per = maxOf(8, LATEST_POOL / maxOf(1, bySrc.size))
            val pool = bySrc.values.flatMap { it.take(per) }.filter { it.link !in latestIds }.shuffled()
            latestIds += pool.take(LATEST_SIZE - latestIds.size).map { it.link }
        }
        return latestIds.mapNotNull { byLink[it] }
    }

    private val onArticleRead: (String) -> Unit = { link -> main.post { latestIds.remove(link); notifyLists() } }

    /** Báo màn hình xe tải lại danh sách (bài đã nghe quá nửa biến mất, tin khác thế vào). */
    private fun notifyLists() {
        val s = session ?: return
        runCatching {
            s.notifyChildrenChanged(ROOT, 3, null)
            s.notifyChildrenChanged(LATEST, LATEST_SIZE, null)
            TOPIC_LIST.forEach { (key, _) -> s.notifyChildrenChanged(TOPIC + key, LATEST_SIZE, null) }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onDestroy() {
        ReadTracker.readListeners -= onArticleRead
        app.speaker.observers -= replyListener; main.removeCallbacks(replyListen)
        onNewsUpdated = null; wakeHandler = null
        voice?.release(); assistant?.cancel()
        session?.run { player.release(); release() }
        session = null
        super.onDestroy()
    }

    // ---------------- Danh mục cho màn hình xe ----------------

    private fun folder(id: String, title: String, subtitle: String? = null, gridChildren: Boolean = false) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle(title).setSubtitle(subtitle)
                .setIsBrowsable(true).setIsPlayable(false)
                .setMediaType(MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)
                .setExtras(Bundle().apply {
                    putInt(HINT_BROWSABLE, if (gridChildren) 2 else 1)
                    putInt(HINT_PLAYABLE, 1)
                })
                .build()
        ).build()

    private fun action(id: String, title: String, subtitle: String, art: android.net.Uri? = null) = MediaItem.Builder()
        .setMediaId(id)
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle(title).setSubtitle(subtitle).setArtworkUri(art)
                .setIsBrowsable(false).setIsPlayable(true).setMediaType(MediaMetadata.MEDIA_TYPE_NEWS).build()
        ).build()

    private fun articleItem(a: Article) = MediaItem.Builder()
        .setMediaId(ART + a.link)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(a.title)
                .setArtist(a.source)
                .setSubtitle(a.source)
                .setArtworkUri(NewsLogos.uriFor(this, a.link, a.source))
                .setIsBrowsable(false).setIsPlayable(true)
                .setMediaType(MediaMetadata.MEDIA_TYPE_NEWS)
                .build()
        ).build()

    private fun children(parentId: String): List<MediaItem> = when {
        parentId == ROOT -> listOf(
            folder(ELANTRA, "Elantra", "Giao thông, tin tức, trò chuyện", gridChildren = true),
            folder(LATEST, "Tin mới", "${app.news.articles.count { !ReadTracker.isRead(it.link) }} tin chưa nghe · chọn ngẫu nhiên"),
            folder(TOPICS, "Chủ đề", "Công nghệ, xe, game, phim"),
            folder(QUICK, "Cập nhật", "Tải lại tin, trộn lại tin"),
        )
        parentId == LATEST -> latestArticles().map { articleItem(it) }
        parentId == TOPICS -> TOPIC_LIST.map { (key, name) -> folder(TOPIC + key, name) }
        parentId.startsWith(TOPIC) -> {
            val name = TOPIC_LIST.firstOrNull { TOPIC + it.first == parentId }?.second ?: ""
            // bài đã đọc vẫn còn nhưng xếp cuối danh sách
            NewsTags.match(NewsTags.parseQuery("tin về $name"), app.news.articles).list.take(30).map { articleItem(it) }
        }
        parentId == ELANTRA -> listOf(
            action(E_TRAFFIC, "Kiểm tra giao thông", "Nói nơi muốn đến, Elantra xem đường và kẹt xe", CarArt.tileUri(this, CarArt.Tile.TRAFFIC)),
            action(E_NEWS, "Đọc tin tức", "Nói tin muốn nghe: tin mới, game, phim, xe…", CarArt.tileUri(this, CarArt.Tile.NEWS)),
            action(E_LISTEN, "Lắng nghe", "Hỏi han, trò chuyện chuyện khác", CarArt.tileUri(this, CarArt.Tile.LISTEN)),
        )
        parentId == QUICK -> listOf(
            action(REFRESH, "Cập nhật lại tin mới nhất", "Tải lại toàn bộ tin từ các trang báo"),
            action(SHUFFLE, "Trộn lại tin tức", "Xáo lại danh sách Tin mới"),
        )
        else -> emptyList()
    }.also { lastLists[parentId] = it }

    /** Chữ Elantra sẽ đọc cho một mục. */
    private fun textFor(item: MediaItem): String {
        val id = item.mediaId
        return when {
            id == BRIEF -> {
                val list = app.news.articles.filter { !ReadTracker.isRead(it.link) }.take(30).shuffled().take(5)
                if (list.isEmpty()) AppConfig.text("chua_co_tin")
                else AppConfig.text("tin_mo_dau", "n" to list.size) + " " +
                    list.mapIndexed { i, a -> "Tin số ${i + 1}, ${a.source}: ${a.title.trimEnd('.')}." }.joinToString(" ")
            }
            id == REFRESH -> {
                app.scope.launch { app.news.refresh() }
                AppConfig.text("dang_tai_tin")
            }
            id == SHUFFLE -> {
                main.post { latestIds.clear(); notifyLists() }
                AppConfig.fill("Dạ, {xung} trộn lại tin rồi, {goi} mở mục Tin mới để xem nha.")
            }
            id == E_TRAFFIC || id == E_NEWS || id == E_LISTEN -> {
                // Không đọc gì: làm mới cuộc trò chuyện, chọn chế độ rồi mở micro
                val m = when (id) { E_TRAFFIC -> Assistant.Mode.TRAFFIC; E_NEWS -> Assistant.Mode.NEWS; else -> Assistant.Mode.CHAT }
                main.post { startMode(m) }
                ""
            }
            id.startsWith(ART) -> {
                val a = app.news.articles.firstOrNull { it.link == id.removePrefix(ART) }
                if (a == null) item.mediaMetadata.title?.toString().orEmpty()
                else {
                    // Bấm vào bài trên xe là đọc cả bài; nghe quá nửa thì bài tự rời danh sách
                    val content = Reading.textFor(a, full = true)
                    ReadTracker.arm(a, content)
                    "${a.title.trimEnd('.')}. $content"
                }
            }
            else -> item.mediaMetadata.title?.toString().orEmpty()
        }
    }

    /** Tìm lại một mục theo id (thư mục, nút, hay bài báo). */
    private fun itemFor(id: String): MediaItem? = when {
        id == ROOT -> folder(ROOT, "Trợ lý Elantra")
        id.startsWith(ART) -> app.news.articles.firstOrNull { it.link == id.removePrefix(ART) }?.let { articleItem(it) }
        else -> (children(ROOT) + children(ELANTRA) + children(TOPICS) + children(QUICK)).firstOrNull { it.mediaId == id }
    }

    private fun resolve(item: MediaItem): List<MediaItem> {
        // Tìm bằng giọng nói ("play tin công nghệ on Trợ lý Elantra")
        val query = item.requestMetadata.searchQuery
        if (!query.isNullOrBlank()) return search(query)
        val id = item.mediaId
        if (id.startsWith(ART)) {
            val a = app.news.articles.firstOrNull { it.link == id.removePrefix(ART) } ?: return listOf(item)
            return listOf(articleItem(a))
        }
        return (children(QUICK) + children(ELANTRA)).filter { it.mediaId == id }.ifEmpty { listOfNotNull(itemFor(id)?.takeIf { it.mediaMetadata.isPlayable == true }) }
    }

    private fun search(query: String): List<MediaItem> {
        val arts = app.news.articles
        val hits = NewsTags.match(NewsTags.parseQuery("tin về $query"), arts).list.ifEmpty {
            val q = Assistant.fold(query.lowercase())
            arts.filter { Assistant.fold(it.title.lowercase()).contains(q) }
        }
        return (if (hits.isEmpty()) arts.take(5) else hits.take(20)).map { articleItem(it) }
    }

    private inner class Callback : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult =
            MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(
                    MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon().add(micCommand).build()
                )
                .setMediaButtonPreferences(listOf(micButton))
                .build()

        override fun onCustomCommand(
            session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand.customAction == CMD_MIC) startTalk()
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?) =
            Futures.immediateFuture(LibraryResult.ofItem(folder(ROOT, "Trợ lý Elantra"), params))

        override fun onGetChildren(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String,
            page: Int, pageSize: Int, params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> =
            Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(children(parentId)), params))

        override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String): ListenableFuture<LibraryResult<MediaItem>> {
            // Android Auto hỏi lại từng mục theo id: phải trả mục có đủ thông tin (có duyệt được hay không), nếu không media3 sẽ làm sập app
            val item = runCatching { itemFor(mediaId) }.getOrNull()
            return Futures.immediateFuture(
                if (item != null) LibraryResult.ofItem(item, null) else LibraryResult.ofError(LibraryResult.RESULT_ERROR_BAD_VALUE)
            )
        }

        override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> {
            lastSearch = search(query)
            session.notifySearchResultChanged(browser, query, lastSearch.size, params)
            return Futures.immediateFuture(LibraryResult.ofVoid())
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String,
            page: Int, pageSize: Int, params: LibraryParams?,
        ) = Futures.immediateFuture(LibraryResult.ofItemList(ImmutableList.copyOf(lastSearch.ifEmpty { search(query) }), params))

        override fun onSetMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
            // Chọn một tin trong danh sách: phát cả danh sách bắt đầu từ tin đó, đọc xong tự sang tin sau
            if (mediaItems.size == 1 && mediaItems[0].mediaId.startsWith(ART) && mediaItems[0].requestMetadata.searchQuery.isNullOrBlank()) {
                val id = mediaItems[0].mediaId
                val list = lastLists.values.firstOrNull { l -> l.any { it.mediaId == id } }
                if (list != null) {
                    val start = list.indexOfFirst { it.mediaId == id }
                    return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(list, start, 0))
                }
            }
            val resolved = mediaItems.flatMap { resolve(it) }
            return Futures.immediateFuture(MediaSession.MediaItemsWithStartPosition(resolved, 0, 0))
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(mediaItems.flatMap { resolve(it) }.toMutableList())
    }

    companion object {
        private const val ROOT = "root"
        private const val LATEST = "latest"
        private const val LATEST_SIZE = 30
        private const val LATEST_POOL = 120
        /** Kho tin vừa cập nhật (App gọi). */
        @Volatile var onNewsUpdated: (() -> Unit)? = null
        /** Bộ nghe nền chuyển lệnh sang xe khi Elantra đang phát trên Android Auto; trả về false nếu không xử lý. */
        @Volatile var wakeHandler: ((WakeEngine.Kind, String) -> Boolean)? = null
        private const val TOPICS = "topics"
        private const val TOPIC = "topic:"
        private const val QUICK = "quick"
        private const val ELANTRA = "elantra"
        private const val E_TRAFFIC = "e_traffic"
        private const val E_NEWS = "e_news"
        private const val E_LISTEN = "e_listen"
        private const val SHUFFLE = "shuffle"
        private const val BRIEF = "brief"
        private const val REFRESH = "refresh"
        private const val ART = "a:"
        private const val CHAT = "chat"
        private const val CMD_MIC = "vn.duy.trolygiongnoi.MIC"
        private const val HINT_BROWSABLE = "android.media.browse.CONTENT_STYLE_BROWSABLE_HINT"
        private const val HINT_PLAYABLE = "android.media.browse.CONTENT_STYLE_PLAYABLE_HINT"
        private val TOPIC_LIST = listOf("cong_nghe" to "công nghệ", "xe" to "xe hơi", "game" to "game", "phim" to "phim")
    }
}
