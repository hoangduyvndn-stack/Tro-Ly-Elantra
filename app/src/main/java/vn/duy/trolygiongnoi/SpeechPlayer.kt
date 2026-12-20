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

    init { speaker.observers += this }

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
            b.setPlaylist(items.mapIndexed { i, m ->
                MediaItemData.Builder("$i|${m.mediaId}")
                    .setMediaItem(m)
                    .setMediaMetadata(m.mediaMetadata)
                    .setIsSeekable(false)
                    .setDurationUs(C.TIME_UNSET)
                    .build()
            })
            b.setCurrentMediaItemIndex(index.coerceIn(0, items.lastIndex))
        }
        return b.build()
    }

    private fun done(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleSetMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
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
        val mine = speaker.session == mySession
        if (playWhenReady) {
            if (playbackState == Player.STATE_ENDED) { index = 0; playbackState = Player.STATE_READY }
            if (mine && speaker.state == Speaker.State.PAUSED) speaker.resume()
            else if (!(mine && speaker.state == Speaker.State.PLAYING) && items.isNotEmpty()) speakCurrent()
        } else if (mine) speaker.pause()
        return done()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (items.isEmpty()) return done()
        index = mediaItemIndex.coerceIn(0, items.lastIndex)
        playbackState = Player.STATE_READY
        if (playWhenReady) speakCurrent()
        return done()
    }

    override fun handleStop(): ListenableFuture<*> {
        if (speaker.session == mySession) speaker.cancel()
        playWhenReady = false
        playbackState = Player.STATE_IDLE
        return done()
    }

    override fun handleRelease(): ListenableFuture<*> {
        speaker.observers -= this
        if (speaker.session == mySession) speaker.cancel()
        return done()
    }

    private fun speakCurrent() {
        val item = items.getOrNull(index) ?: return
        playbackState = Player.STATE_READY
        mySession = speaker.session + 1 // say() → begin() sẽ tăng session lên đúng giá trị này
        speaker.say(textOf(item))
    }

    // Giọng đọc đổi trạng thái: đọc xong bài thì tự sang bài sau, như một danh sách phát
    override fun onStateChanged(state: Speaker.State) {
        if (speaker.session != mySession) {
            // Elantra đang nói việc khác (anh hỏi, bấm Huỷ...): trình phát dừng theo
            if (playWhenReady && mySession >= 0) { playWhenReady = false; mySession = -1; invalidateState() }
            return
        }
        when (state) {
            Speaker.State.PAUSED -> playWhenReady = false
            Speaker.State.PLAYING -> playWhenReady = true
            Speaker.State.IDLE -> if (playWhenReady) {
                if (index < items.lastIndex) { index++; speakCurrent() }
                else { playbackState = Player.STATE_ENDED; playWhenReady = false }
            }
        }
        invalidateState()
    }
}
