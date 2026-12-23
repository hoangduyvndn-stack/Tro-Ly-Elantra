package vn.duy.trolygiongnoi

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/** Thông tin một mô hình Gemma. */
data class ModelSpec(val id: String, val label: String, val fileName: String, val url: String, val sizeGb: String)

/** Chạy một mô hình Gemma ngay trên máy qua LiteRT-LM. */
class LlmManager(private val context: Context, val spec: ModelSpec) {

    sealed class State {
        data object NoModel : State()
        data class Downloading(val progress: Float) : State()
        data object Loading : State()
        data class Ready(val backend: String) : State()
        data class Error(val message: String) : State()
        /** Anh đã tắt mô hình này trong Cấu hình (giải phóng RAM). */
        data object Off : State()
    }

    private val _state = MutableStateFlow<State>(State.NoModel)
    val state: StateFlow<State> = _state

    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private var turns = 0
    private var usedChars = 0
    private var configVersion = -1
    private val lock = Mutex()

    val modelDir: File get() = context.getExternalFilesDir(null) ?: context.filesDir
    val modelFile: File get() = File(modelDir, spec.fileName)

    fun hasModel() = modelFile.exists() && modelFile.length() > 1_000_000_000L

    /** Giải phóng mô hình khỏi bộ nhớ khi anh chọn không dùng. */
    suspend fun release() = lock.withLock {
        withContext(Dispatchers.IO) {
            runCatching { sideConversation?.cancelProcess() }
            runCatching { conversation?.close() }
            runCatching { engine?.close() }
        }
        conversation = null
        engine = null
        _state.value = State.Off
    }

    /** Chưa nạp vào RAM (nạp khi cần): Off nếu đã có file, chưa có file thì NoModel để còn hiện nút tải. */
    fun markIdle() {
        if (engine != null || _state.value is State.Downloading || _state.value is State.Loading) return
        _state.value = if (hasModel()) State.Off else State.NoModel
    }

    fun refreshState() {
        if (_state.value is State.Ready || _state.value is State.Loading) return
        _state.value = if (hasModel()) State.Loading else State.NoModel
    }

    suspend fun initialize() = lock.withLock {
        if (engine != null) return@withLock
        if (!hasModel()) { _state.value = State.NoModel; return@withLock }
        _state.value = State.Loading
        withContext(Dispatchers.IO) {
            // Ưu tiên GPU (nhanh, ít RAM), nếu lỗi thì chuyển sang CPU.
            val tries = listOf("GPU" to { Backend.GPU() as Backend }, "CPU" to { Backend.CPU() as Backend })
            for ((name, backend) in tries) {
                try {
                    val e = Engine(
                        EngineConfig(
                            modelPath = modelFile.absolutePath,
                            backend = backend(),
                            maxNumTokens = 8192, // đủ chỗ cho dữ liệu tra mạng + lịch sử trò chuyện
                            cacheDir = context.cacheDir.absolutePath,
                        )
                    )
                    e.initialize()
                    engine = e
                    conversation = newConversation(e)
                    _state.value = State.Ready(name)
                    Log.i(TAG, "${spec.label} ready on $name")
                    return@withContext
                } catch (t: Throwable) {
                    Log.w(TAG, "init $name failed", t)
                }
            }
            _state.value = State.Error("Không nạp được mô hình. File có thể bị hỏng, hãy tải lại.")
        }
    }

    private fun newConversation(e: Engine): Conversation {
        turns = 0
        usedChars = 0
        return e.createConversation(
            ConversationConfig(
                systemInstruction = Contents.of(AppConfig.systemPrompt()),
                samplerConfig = SamplerConfig(
                    topK = 40, topP = 0.95,
                    temperature = (AppConfig.int("sang_tao", 6).coerceIn(1, 10) / 10.0).coerceAtLeast(0.1),
                ),
            )
        )
    }

    /** Gửi câu hỏi, trả về từng đoạn chữ khi mô hình sinh ra. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun ask(prompt: String, fresh: Boolean = false): Flow<String> {
        val e = engine ?: throw IllegalStateException("Mô hình chưa sẵn sàng")
        val conv = lock.withLock {
            // Hội thoại quá dài sẽ vượt giới hạn của mô hình và trả lời rỗng: làm mới trước khi chạm ngưỡng
            if (fresh || turns >= AppConfig.int("nho_hoi_thoai", 12).coerceIn(1, 40) || conversation == null ||
                configVersion != AppConfig.version || usedChars + prompt.length * 2 > CHAR_BUDGET) {
                configVersion = AppConfig.version
                conversation?.close()
                conversation = newConversation(e)
            }
            turns++
            usedChars += prompt.length * 2 // ước lượng cả phần trả lời
            conversation!!
        }
        return conv.sendMessageStream(prompt).map { textOf(it) }.flowOn(Dispatchers.IO)
    }

    /** Lần hỏi sau bắt đầu hội thoại mới (lệnh "khởi động lại"). */
    fun resetConversation() { configVersion = -1 }

    fun cancel() {
        runCatching { conversation?.cancelProcess() }
        runCatching { sideConversation?.cancelProcess() }
    }

    @Volatile private var sideConversation: Conversation? = null
    @Volatile private var bgConversation: Conversation? = null
    @Volatile private var bgInterrupted = false
    private val shotLock = kotlinx.coroutines.sync.Mutex()

    /**
     * Chạy một yêu cầu riêng (không lẫn vào hội thoại chính), ví dụ rút ghi nhớ.
     * [background] = việc nền (gắn chủ đề, tóm tắt sẵn): nhường ngay khi có việc anh đang chờ, và không bị huỷ khi anh nói lệnh mới.
     */
    suspend fun oneShot(system: String, prompt: String, maxTokens: Int? = null, temperature: Double = 0.2, background: Boolean = false): String = withContext(Dispatchers.IO) {
        if (!background) { bgInterrupted = true; runCatching { bgConversation?.cancelProcess() } }
        shotLock.withLock {
            val e = engine ?: throw IllegalStateException("Mô hình chưa sẵn sàng")
            val conv = lock.withLock {
                e.createConversation(
                    ConversationConfig(
                        systemInstruction = Contents.of(system),
                        samplerConfig = SamplerConfig(topK = 20, topP = 0.9, temperature = temperature),
                        maxOutputToken = maxTokens,
                    )
                )
            }
            if (background) { bgInterrupted = false; bgConversation = conv } else sideConversation = conv
            try {
                val text = textOf(conv.sendMessage(prompt))
                if (background && bgInterrupted) throw IllegalStateException("nhường cho việc khác")
                text
            } finally {
                if (background) bgConversation = null else sideConversation = null
                runCatching { conv.close() }
            }
        }
    }

    private fun textOf(m: Message): String =
        m.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }

    // ---------------- Tải mô hình ----------------

    fun startDownload(prefs: Prefs): Long {
        val dm = context.getSystemService(DownloadManager::class.java)
        File(modelDir, "$spec.fileName.part").delete()
        val req = DownloadManager.Request(Uri.parse(spec.url))
            .setTitle(spec.label)
            .setDescription("Mô hình AI cho Trợ lý Elantra")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            .setAllowedOverMetered(true)
            .setDestinationInExternalFilesDir(context, null, "$spec.fileName.part")
        val id = dm.enqueue(req)
        prefs.setDownloadId(spec.id, id)
        _state.value = State.Downloading(0f)
        return id
    }

    /** Kiểm tra tiến độ tải. Trả về true khi đã xong (thành công hoặc lỗi). */
    fun pollDownload(prefs: Prefs): Boolean {
        val id = prefs.downloadId(spec.id)
        if (id < 0) return true
        val dm = context.getSystemService(DownloadManager::class.java)
        dm.query(DownloadManager.Query().setFilterById(id)).use { c ->
            if (!c.moveToFirst()) { prefs.setDownloadId(spec.id, -1); refreshState(); return true }
            val status = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            when (status) {
                DownloadManager.STATUS_SUCCESSFUL -> {
                    File(modelDir, "$spec.fileName.part").renameTo(modelFile)
                    prefs.setDownloadId(spec.id, -1)
                    _state.value = State.Loading
                    return true
                }
                DownloadManager.STATUS_FAILED -> {
                    prefs.setDownloadId(spec.id, -1)
                    _state.value = State.Error("Tải mô hình thất bại, hãy thử lại.")
                    return true
                }
                else -> {
                    _state.value = State.Downloading(if (total > 0) done.toFloat() / total else 0f)
                    return false
                }
            }
        }
    }

    /** Chép file .litertlm người dùng chọn (đã tải sẵn bằng trình duyệt). */
    suspend fun importModel(uri: Uri, onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        val total = context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        val tmp = File(modelDir, "$spec.fileName.part")
        context.contentResolver.openInputStream(uri)!!.use { input ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(1 shl 20)
                var copied = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    copied += n
                    if (total > 0) onProgress(copied.toFloat() / total)
                }
            }
        }
        tmp.renameTo(modelFile)
        _state.value = State.Loading
    }

    companion object {
        private const val TAG = "Llm"
        private const val CHAR_BUDGET = 16_000
        val E2B = ModelSpec(
            "e2b", "Gemma 4 E2B", "gemma-4-E2B-it.litertlm",
            "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/main/gemma-4-E2B-it.litertlm", "2,6",
        )
        val E4B = ModelSpec(
            "e4b", "Gemma 4 E4B", "gemma-4-E4B-it.litertlm",
            "https://huggingface.co/litert-community/gemma-4-E4B-it-litert-lm/resolve/main/gemma-4-E4B-it.litertlm", "3,7",
        )

    }
}
