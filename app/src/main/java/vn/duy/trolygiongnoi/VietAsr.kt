package vn.duy.trolygiongnoi

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File

/**
 * Bộ nghe tiếng Việt chạy hoàn toàn trong máy (Zipformer, ~70 nghìn giờ dữ liệu tiếng Việt, bản int8 ~77 MB).
 * Dùng để bắt tiếng gọi "Elantra ơi" thật sự hiểu giọng Việt, thay cho bộ nghe từ khoá tiếng Anh cũ.
 */
class VietAsr(private val context: Context) {

    sealed class State {
        data object Missing : State()
        data class Downloading(val progress: Float) : State()
        data object Extracting : State()
        data object Ready : State()
        data class Error(val message: String) : State()
    }

    val dir = File(context.filesDir, "asr-vi")
    private val _state = MutableStateFlow<State>(if (isInstalled()) State.Ready else State.Missing)
    val state: StateFlow<State> = _state
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    @Volatile private var recognizer: OfflineRecognizer? = null

    fun isInstalled() = FILES.values.all { File(dir, it).exists() } && File(dir, "encoder.onnx").length() > 40_000_000

    /** Tải (nếu chưa có) rồi giải nén. Gọi lại nhiều lần cũng không sao. */
    fun ensure(scope: CoroutineScope, onReady: () -> Unit = {}) {
        if (isInstalled()) { _state.value = State.Ready; return }
        if (_state.value is State.Downloading || _state.value is State.Extracting) return
        scope.launch {
            val dm = context.getSystemService(DownloadManager::class.java)
            val tmp = File(context.getExternalFilesDir(null) ?: context.filesDir, ARCHIVE)
            var id = sp.getLong(KEY_DL, -1L)
            if (id == -1L || statusOf(dm, id) == null) {
                tmp.delete()
                id = dm.enqueue(
                    DownloadManager.Request(Uri.parse(URL))
                        .setTitle("Bộ nghe tiếng Việt cho Elantra")
                        .setDestinationInExternalFilesDir(context, null, ARCHIVE)
                )
                sp.edit().putLong(KEY_DL, id).apply()
            }
            _state.value = State.Downloading(0f)
            while (true) {
                val st = statusOf(dm, id)
                if (st == null) { _state.value = State.Error("Mất lượt tải"); sp.edit().remove(KEY_DL).apply(); return@launch }
                val (status, p) = st
                if (status == DownloadManager.STATUS_SUCCESSFUL) break
                if (status == DownloadManager.STATUS_FAILED) {
                    sp.edit().remove(KEY_DL).apply()
                    _state.value = State.Error("Tải bộ nghe tiếng Việt thất bại"); return@launch
                }
                _state.value = State.Downloading(p)
                delay(1000)
            }
            _state.value = State.Extracting
            val ok = withContext(Dispatchers.IO) { runCatching { extract(tmp) }.onFailure { Log.e(TAG, "extract", it) }.getOrDefault(false) }
            tmp.delete()
            sp.edit().remove(KEY_DL).apply()
            _state.value = if (ok) State.Ready else State.Error("Giải nén bộ nghe tiếng Việt lỗi")
            if (ok) onReady()
        }
    }

    private fun statusOf(dm: DownloadManager, id: Long): Pair<Int, Float>? =
        dm.query(DownloadManager.Query().setFilterById(id)).use { c ->
            if (!c.moveToFirst()) return null
            val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val got = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            status to (if (total > 0) got.toFloat() / total else 0f)
        }

    private fun extract(archive: File): Boolean {
        dir.mkdirs()
        TarArchiveInputStream(BZip2CompressorInputStream(BufferedInputStream(archive.inputStream(), 1 shl 16))).use { tar ->
            while (true) {
                val e = tar.nextEntry ?: break
                if (e.isDirectory) continue
                val target = FILES.entries.firstOrNull { e.name.endsWith(it.key) }?.value ?: continue
                val part = File(dir, "$target.part")
                part.outputStream().use { tar.copyTo(it, 1 shl 16) }
                part.renameTo(File(dir, target))
            }
        }
        return isInstalled()
    }

    /** Nhận dạng một đoạn tiếng nói ngắn (16 kHz). */
    @Synchronized
    fun transcribe(samples: FloatArray): String {
        val r = recognizer ?: OfflineRecognizer(
            null,
            OfflineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SR, featureDim = 80),
                modelConfig = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = File(dir, "encoder.onnx").path,
                        decoder = File(dir, "decoder.onnx").path,
                        joiner = File(dir, "joiner.onnx").path,
                    ),
                    tokens = File(dir, "tokens.txt").path,
                    numThreads = 2,
                    provider = "cpu",
                ),
                decodingMethod = "greedy_search",
            ),
        ).also { recognizer = it }
        val s = r.createStream()
        try {
            s.acceptWaveform(samples, SR)
            r.decode(s)
            return r.getResult(s).text.trim()
        } finally { s.release() }
    }

    fun release() { synchronized(this) { recognizer?.release(); recognizer = null } }

    companion object {
        private const val TAG = "VietAsr"
        const val SR = 16000
        private const val ARCHIVE = "asr-vi.tar.bz2"
        private const val KEY_DL = "dl_id_asr_vi"
        const val SIZE_MB = 60
        const val URL = "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-zipformer-vi-int8-2025-04-20.tar.bz2"
        private val FILES = mapOf(
            "encoder-epoch-12-avg-8.int8.onnx" to "encoder.onnx",
            "decoder-epoch-12-avg-8.onnx" to "decoder.onnx",
            "joiner-epoch-12-avg-8.int8.onnx" to "joiner.onnx",
            "tokens.txt" to "tokens.txt",
        )
    }
}
