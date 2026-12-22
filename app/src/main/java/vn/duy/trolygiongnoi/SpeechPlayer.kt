package vn.duy.trolygiongnoi

import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * "Trình phát" cho Android Auto: mỗi mục là một bài báo (hoặc bản tin), "phát" = Elantra đọc bằng Google TTS.
 * Nút trên màn hình xe / vô lăng (phát, tạm dừng, bài sau, bài trước) điều khiển giọng đọc.
 */
@OptIn(UnstableApi::class)
class SpeechPlayer(private val app: App, private val textOf: (MediaItem) -> String) :
    SimpleBasePlayer(Looper.getMainLooper()), Speaker.Listener {

    private var items: List<MediaItem> = emptyList()
    private var index = 0
    private var playWhenReady = false
    private var playbackState = Player.STATE_IDLE
    private var mySession = -1
    private val speaker get() = app.speaker

    /** Câu Elantra đang đọc, hiện ở dòng dưới tiêu đề trên màn hình xe. */
    private var liveLine: String? = null
    /** Đang trò chuyện (bấm nút Micro): mục hiện tại là "Trò chuyện với Elantra", trạng thái theo giọng nói. */
    private var chat = false
    private var beforeChat: Pair<List<MediaItem>, Int>? = null
    /** Thanh tiến trình trên xe: thời gian dự kiến đọc hết bài và đã đọc bao lâu (mili giây). */
    private var durMs = 0L
    private var posMs = 0L
    private var since = 0L
    private fun pos() = (posMs + if (since > 0) System.currentTimeMillis() - since else 0L).coerceIn(0L, maxOf(0L, durMs))
    private fun clockStart() { if (since == 0L) since = System.currentTimeMillis() }
    private fun clockStop() { posMs = pos(); since = 0L }

    /** Bấm phát khi đang trò chuyện mà Elantra đã nói xong: nghe tiếp. */
    var onChatPlay: (() -> Unit)? = null

    init { speaker.observers += this }

    /** Elantra đang là nguồn phát trên xe (đang đọc danh sách tin hoặc đang trò chuyện). */
    val active get() = chat || speaker.mediaOwner

    private val commands = Player.Commands.Builder().addAll(
        Player.COMMAND_PLAY_PAUSE, Player.COMMAND_STOP, Player.COMMAND_PREPARE,
        Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
        Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_MEDIA_ITEM,
        Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS,
        Player.COMMAND_GET_CURRENT_MEDIA_ITEM, Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_METADATA,
        Player.COMMAND_RELEASE,
    ).build()

    override fun getState(): State {
        val b = State.Builder()
            .setAvailableCommands(commands)
            .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(if (items.isEmpty()) Player.STATE_IDLE else playbackState)
        if (items.isNotEmpty()) {
            val cur = index.coerceIn(0, items.lastIndex)
            b.setPlaylist(items.mapIndexed { i, m ->
                val meta = if (i == cur && !liveLine.isNullOrBlank()) {
                    val src = m.mediaMetadata.artist?.toString()
                    m.mediaMetadata.buildUpon()
                        .setArtist(if (src.isNullOrBlank() || chat) liveLine else "$src · $liveLine")
                        .setSubtitle(liveLine)
                        .build()
                } else m.mediaMetadata
                MediaItemData.Builder("$i|${m.mediaId}")
                    .setMediaItem(m)
                    .setMediaMetadata(meta)
                    .setIsSeekable(false)
                    .setDurationUs(if (i == cur && !chat && durMs > 0) durMs * 1000 else C.TIME_UNSET)
                    .build()
            })
            b.setCurrentMediaItemIndex(index.coerceIn(0, items.lastIndex))
            if (!chat && durMs > 0) b.setContentPositionMs(SimpleBasePlayer.PositionSupplier.getExtrapolating(pos(), if (since > 0) 1f else 0f))
        }
        return b.build()
    }

    private fun done(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleSetMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        chat = false; beforeChat = null; liveLine = null
        items = mediaItems.toList()
        index = if (startIndex == C.INDEX_UNSET) 0 else startIndex.coerceIn(0, maxOf(0, items.lastIndex))
        playbackState = if (items.isEmpty()) Player.STATE_IDLE else Player.STATE_READY
        if (playWhenReady && items.isNotEmpty()) speakCurrent()
        return done()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        if (items.isNotEmpty()) playbackState = Player.STATE_READY
        return done()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        this.playWhenReady = playWhenReady
        if (chat) {
            when {
                playWhenReady && speaker.state == Speaker.State.PAUSED -> speaker.resume()
                playWhenReady && speaker.state == Speaker.State.IDLE -> onChatPlay?.invoke()
                !playWhenReady && speaker.state == Speaker.State.PLAYING -> speaker.pause()
            }
            return done()
        }
        val mine = speaker.session == mySession
        if (playWhenReady) {
            if (playbackState == Player.STATE_ENDED) { index = 0; playbackState = Player.STATE_READY }
            if (mine && speaker.state == Speaker.State.PAUSED) speaker.resume()
            else if (!(mine && speaker.state == Speaker.State.PLAYING) && items.isNotEmpty()) speakCurrent()
        } else if (mine) speaker.pause()
        return done()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (chat) {
            // Đang trò chuyện mà bấm tiến/lùi: quay lại danh sách tin đang nghe dở
            val back = beforeChat ?: return done()
            chat = false; beforeChat = null; liveLine = null
            items = back.first
            index = (back.second + if (seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS || seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM) -1 else 1)
                .coerceIn(0, maxOf(0, items.lastIndex))
            playWhenReady = true
            if (items.isNotEmpty()) speakCurrent()
            return done()
        }
        if (items.isEmpty()) return done()
        index = mediaItemIndex.coerceIn(0, items.lastIndex)
        playbackState = Player.STATE_READY
        if (playWhenReady) speakCurrent()
        return done()
    }

    override fun handleStop(): ListenableFuture<*> {
        if (speaker.session == mySession || chat) speaker.cancel()
        speaker.releaseMedia()
        playWhenReady = false
        playbackState = Player.STATE_IDLE
        return done()
    }

    override fun handleRelease(): ListenableFuture<*> {
        speaker.observers -= this
        speaker.releaseMedia()
        if (speaker.session == mySession) speaker.cancel()
        return done()
    }

    /** Chuyển sang chế độ trò chuyện (nút Micro), giữ lại danh sách tin để quay về. */
    fun beginChat(item: MediaItem, status: String) {
        speaker.takeMedia()
        if (!chat) beforeChat = if (items.isNotEmpty()) items to index else null
        durMs = 0; posMs = 0; since = 0
        chat = true
        mySession = -1
        items = listOf(item); index = 0
        playbackState = Player.STATE_READY
        playWhenReady = false
        liveLine = status
        invalidateState()
    }

    /** Cập nhật dòng chữ dưới tiêu đề (đang nghe, đang nghĩ, câu trả lời...). */
    fun showLine(text: String) { liveLine = text; invalidateState() }

    private fun speakCurrent() {
        val item = items.getOrNull(index) ?: return
        liveLine = null
        playbackState = Player.STATE_READY
        speaker.takeMedia() // giữ quyền phát suốt danh sách, nhạc khác không chen vào giữa các bài
        mySession = speaker.session + 1 // say() → begin() sẽ tăng session lên đúng giá trị này
        val text = textOf(item)
        durMs = ReadTracker.estimateSec(text) * 1000L
        posMs = 0; since = 0
        speaker.markNews() // đang đọc báo: bộ nghe nền nhận lệnh đúng giọng anh
        speaker.say(text)
    }

    // Giọng đọc đổi trạng thái: đọc xong bài thì tự sang bài sau, như một danh sách phát
    override fun onSentence(index: Int, text: String) {
        if (chat || speaker.session == mySession) { liveLine = text; invalidateState() }
    }

    override fun onStateChanged(state: Speaker.State) {
        if (chat) {
            playWhenReady = state == Speaker.State.PLAYING
            invalidateState()
            return
        }
        if (speaker.session != mySession) {
            // Elantra đang nói việc khác (anh hỏi, bấm Huỷ...): trình phát dừng theo
            if (playWhenReady && mySession >= 0) { playWhenReady = false; mySession = -1; speaker.releaseMedia(); invalidateState() }
            return
        }
        if (state == Speaker.State.PLAYING) clockStart() else clockStop()
        when (state) {
            Speaker.State.PAUSED -> playWhenReady = false
            Speaker.State.PLAYING -> playWhenReady = true
            Speaker.State.IDLE -> if (playWhenReady) {
                if (index < items.lastIndex) { index++; speakCurrent() }
                else { playbackState = Player.STATE_ENDED; playWhenReady = false; speaker.releaseMedia() }
            }
        }
        invalidateState()
    }
}
