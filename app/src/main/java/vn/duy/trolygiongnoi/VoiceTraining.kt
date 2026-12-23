package vn.duy.trolygiongnoi

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.sqrt

/**
 * Mục "Huấn luyện giọng nói":
 *  1. Tải mô hình nhận dạng người nói (CAM++, 28 MB, một lần).
 *  2. Thu 12 câu giọng anh (câu gọi, câu dừng, câu nói tự nhiên) → tạo dấu vân giọng + hiệu chỉnh ngưỡng.
 *  3. Đọc các câu lệnh để app học chỗ bộ nhận giọng hay nghe nhầm giọng Đà Nẵng.
 *  4. Kiểm tra thử.
 */
class VoiceTrainingActivity : Activity() {

    private val app get() = application as App
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val dp get() = resources.displayMetrics.density

    private lateinit var txtModel: TextView
    private lateinit var btnModel: Button
    private lateinit var txtAsr: TextView
    private lateinit var btnAsr: Button
    private lateinit var progressModel: ProgressBar
    private lateinit var txtPrompt: TextView
    private lateinit var txtStep: TextView
    private lateinit var level: ProgressBar
    private lateinit var btnRecord: Button
    private lateinit var txtResult: TextView
    private lateinit var txtCommands: TextView
    private lateinit var btnCommand: Button

    private val clips = mutableListOf<FloatArray>()
    private var heardCalls: List<String> = emptyList()
    private val texts = mutableListOf<String>()
    private var report = ""
    private var lastMiss = ""
    private var recording = false
    private var cmdIndex = 0
    private val heard = linkedMapOf<String, String>()
    private lateinit var txtCmdNow: TextView
    private var recognizer: SpeechRecognizer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(12), px(16), px(32))
        }
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(body) })

        body.addView(title("Huấn luyện giọng nói", 22f))
        body.addView(muted("App học giọng của anh để: lúc đang đọc báo chỉ nghe lệnh đúng giọng anh (không nhầm giọng người khác, tiếng loa hay VietMap), và tự sửa những chữ hay bị nghe nhầm do giọng miền Trung, nói nhanh. Bộ nhận giọng của Google không tự học giọng được, nên app học cách nó nghe nhầm giọng anh rồi sửa lại trước khi hiểu lệnh. Từ địa phương (mô, răng, rứa, chừ, ni, tê, chi…) app tự hiểu. Mọi bản thu chỉ nằm trong điện thoại. Nói tự nhiên như lúc ngồi trên xe, đừng cố nói chuẩn."))

        // 1. Mô hình
        body.addView(title("Bước 1: Mô hình nhận dạng giọng", 18f))
        txtModel = muted(""); body.addView(txtModel)
        progressModel = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000; visibility = android.view.View.GONE }
        body.addView(progressModel)
        btnModel = button("Tải mô hình (28 MB)") { downloadModel() }; body.addView(btnModel, lp())
        txtAsr = muted(""); body.addView(txtAsr)
        btnAsr = button("Tải bộ nghe tiếng Việt (~${VietAsr.SIZE_MB} MB)") { app.asr.ensure(app.scope) { app.wake.reload() } }; body.addView(btnAsr, lp())
        body.post { scope.launch {
            app.asr.state.collect { st ->
                txtAsr.text = "Bộ nghe tiếng Việt: " + when (st) {
                    is VietAsr.State.Ready -> "đã có."
                    is VietAsr.State.Downloading -> "đang tải ${(st.progress * 100).toInt()}%…"
                    is VietAsr.State.Extracting -> "đang giải nén…"
                    is VietAsr.State.Error -> st.message
                    is VietAsr.State.Missing -> "chưa có. Nên tải trước khi thu âm để app học cách anh đọc tên."
                }
                btnAsr.visibility = if (st is VietAsr.State.Ready || st is VietAsr.State.Downloading || st is VietAsr.State.Extracting) android.view.View.GONE else android.view.View.VISIBLE
                showProfile()
            }
        } }

        // 2. Thu âm
        body.addView(title("Bước 2: Thu ${PROMPTS.size} câu lệnh để nhận giọng anh", 18f))
        body.addView(muted("Dùng cho lúc đang đọc báo: micro mở sẵn, chỉ nhận lệnh của đúng giọng anh. Mỗi câu nói theo kiểu ghi bên cạnh (bình thường, nhanh, nhỏ, xa máy)."))
        txtStep = muted(""); body.addView(txtStep)
        txtPrompt = TextView(this).apply {
            textSize = 26f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setPadding(0, px(14), 0, px(14)); setBackgroundResource(R.drawable.card_bg)
        }
        body.addView(txtPrompt, lp())
        level = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        body.addView(level, lp())
        btnRecord = button("Bấm rồi đọc câu trên") { recordNext() }; body.addView(btnRecord, lp())
        body.addView(button("Thu lại câu trước") { if (clips.isNotEmpty() && !recording) { clips.removeAt(clips.lastIndex); if (texts.size > clips.size) texts.removeAt(texts.lastIndex); showPrompt() } }, lp())
        txtResult = muted(""); body.addView(txtResult)

        // 3. Câu lệnh
        body.addView(title("Bước 3: Bài đọc lệnh giọng miền Trung (${VoiceTraining.LINES.size} câu)", 18f))
        body.addView(muted("Dùng cho nút micro. Mỗi câu có chỗ hay bị nghe nhầm với giọng Trung và tật nói nhanh. Anh đọc đúng kiểu ghi bên dưới câu. App ghi lại Google nghe thành chữ gì: chữ nào sai lặp lại ở nhiều câu thì từ nay tự sửa; cả câu sai thì sửa cả câu. Đọc xong câu nào sai, anh có thể đọc lại câu đó."))
        txtCmdNow = TextView(this).apply {
            textSize = 22f; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            setPadding(0, px(12), 0, px(12)); setBackgroundResource(R.drawable.card_bg)
        }
        body.addView(txtCmdNow, lp())
        btnCommand = button("") { speakCommand() }; body.addView(btnCommand, lp())
        body.addView(button("Đọc lại câu trước") { if (cmdIndex > 0) { cmdIndex--; heard.remove(VoiceTraining.COMMANDS[cmdIndex]); showCommands() } }, lp())
        txtCommands = muted(""); body.addView(txtCommands)

        // 4. Kiểm tra
        body.addView(title("Bước 4: Kiểm tra", 18f))
        body.addView(button("Nói thử một lệnh") { testOnce() }, lp())
        body.addView(button("Xoá dữ liệu giọng đã học") { confirmClear() }, lp())

        refreshModel(); showPrompt(); showCommands(); showProfile()
    }

    override fun onResume() { super.onResume(); app.wake.pause() }
    override fun onPause() { app.wake.resume(); super.onPause() }

    // ---------------- Bước 1 ----------------

    private fun refreshModel() {
        val ok = app.voice.hasModel()
        txtModel.text = if (ok) "Đã có mô hình CAM++ nhận dạng người nói." else "Chưa có mô hình. Cần tải một lần để tạo dấu vân giọng."
        btnModel.visibility = if (ok) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun downloadModel() {
        val dm = getSystemService(DownloadManager::class.java)
        val tmpName = VoiceProfile.MODEL_NAME + ".part"
        File(app.voice.modelFile.parentFile, tmpName).delete()
        val id = dm.enqueue(
            DownloadManager.Request(Uri.parse(VoiceProfile.MODEL_URL))
                .setTitle("Mô hình nhận dạng giọng")
                .setDestinationInExternalFilesDir(this, null, tmpName)
        )
        btnModel.isEnabled = false
        progressModel.visibility = android.view.View.VISIBLE
        scope.launch {
            while (isActive) {
                val done = dm.query(DownloadManager.Query().setFilterById(id)).use { c ->
                    if (!c.moveToFirst()) return@use true
                    val st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    val got = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                    val total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    if (total > 0) progressModel.progress = (got * 1000 / total).toInt()
                    when (st) {
                        DownloadManager.STATUS_SUCCESSFUL -> { File(app.voice.modelFile.parentFile, tmpName).renameTo(app.voice.modelFile); true }
                        DownloadManager.STATUS_FAILED -> { toast("Tải thất bại, thử lại nhé"); true }
                        else -> false
                    }
                }
                if (done) break
                delay(700)
            }
            progressModel.visibility = android.view.View.GONE
            btnModel.isEnabled = true
            refreshModel()
        }
    }

    // ---------------- Bước 2 ----------------

    private fun showPrompt() {
        if (clips.size >= PROMPTS.size) {
            txtStep.text = "Đã thu đủ ${PROMPTS.size} câu."
            txtPrompt.text = "Xong!"
            btnRecord.text = "Thu lại từ đầu"
            return
        }
        val p = PROMPTS[clips.size]
        txtStep.text = "Câu ${clips.size + 1}/${PROMPTS.size} (${p.hint}). Bấm nút, chờ 1 giây rồi đọc:"
        txtPrompt.text = "“${AppConfig.fill(p.text)}”"
        btnRecord.text = "Bấm rồi đọc câu trên"
    }

    private fun recordNext() {
        if (recording) return
        if (!app.voice.hasModel()) { toast("Hãy tải mô hình ở Bước 1 trước"); return }
        if (clips.size >= PROMPTS.size) { clips.clear(); texts.clear(); showPrompt(); return }
        recording = true
        btnRecord.text = "Đang nghe… đọc câu đi anh"
        scope.launch {
            val clip = withContext(Dispatchers.IO) { recordUtterance { lv -> runOnUiThread { level.progress = lv } } }
            recording = false
            level.progress = 0
            when {
                clip == null -> toast("Không thu được âm, kiểm tra quyền micro")
                clip.size < WakeEngine.SR * 0.5 -> toast("Câu quá ngắn hoặc nhỏ quá, đọc lại to hơn chút nhé")
                else -> {
                    val p = PROMPTS[clips.size]
                    clips += clip
                    // Nghe thử ngay câu vừa thu để anh biết app hiểu thế nào (đọc lại nếu nghe sai nhiều)
                    val t = if (app.asr.isInstalled()) withContext(Dispatchers.Default) { runCatching { app.asr.transcribe(clip) }.getOrDefault("") } else ""
                    texts += t
                    if (t.isNotBlank()) {
                        txtResult.text = "Câu vừa rồi nghe thành: “$t” " +
                            if (understood(p.text, app.voice.correct(t), news = true)) "✓ hiểu đúng lệnh" else "✗ sai, app sẽ học chỗ nhầm này"
                    }
                }
            }
            showPrompt()
            if (clips.size == PROMPTS.size) analyze()
        }
    }

    /** Thu một câu: tự bắt đầu khi có tiếng nói, tự dừng sau 0,8 giây im lặng (tối đa 6 giây). */
    @SuppressLint("MissingPermission")
    private fun recordUtterance(onLevel: (Int) -> Unit): FloatArray? {
        val sr = WakeEngine.SR
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sr, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, sr * 2)
        if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return null }
        val out = ArrayList<Float>(sr * 6)
        val buf = ShortArray(sr / 20) // 50 ms
        var noise = 0.0; var frames = 0; var started = -1; var silent = 0
        rec.startRecording()
        try {
            while (frames < 6 * 20) {
                val n = rec.read(buf, 0, buf.size); if (n <= 0) continue
                frames++
                var e = 0.0; for (i in 0 until n) { val x = buf[i] / 32768.0; e += x * x; out += x.toFloat() }
                val rms = sqrt(e / n)
                onLevel((rms * 400).toInt().coerceIn(0, 100))
                if (frames <= 6) { noise += rms / 6; continue }      // 300 ms đầu: đo tiếng ồn nền
                val speech = rms > maxOf(noise * 3, 0.01)
                if (speech) { if (started < 0) started = out.size - n; silent = 0 }
                else if (started >= 0 && ++silent >= 16) break      // 0,8 s im lặng
            }
        } finally { rec.stop(); rec.release() }
        if (started < 0) return FloatArray(0)
        val from = (started - sr / 5).coerceAtLeast(0)
        val to = (out.size - silent * buf.size + sr / 5).coerceIn(from, out.size)
        return FloatArray(to - from) { out[from + it] }
    }

    private fun analyze() {
        txtResult.text = "Đang phân tích giọng anh…"
        scope.launch {
            val result = withContext(Dispatchers.Default) {
                val embs = clips.mapNotNull { app.voice.embed(it) }
                if (embs.size < 6) return@withContext null
                // Hiệu chỉnh bộ nghe từ khoá theo chính giọng anh
                val wakeClips = PROMPTS.indices.filter { PROMPTS[it].kind != Kind.NEG }.map { clips[it] }
                var best = app.voice.kwsThreshold to app.voice.kwsBoost
                var bestRate = -1.0
                if (WakeEngine.WAKE_WORDS) outer@ for (boost in listOf(1.5f, 2.0f, 2.5f)) {
                    for (t in listOf(0.35f, 0.30f, 0.25f, 0.20f, 0.15f, 0.12f, 0.10f, 0.08f, 0.06f, 0.05f)) {
                        val hit = wakeClips.count { app.wake.detectOffline(it, t, boost).isNotBlank() }
                        val rate = hit.toDouble() / wakeClips.size
                        if (rate > bestRate) { bestRate = rate; best = t to boost }
                        if (rate >= 0.8) { best = t to boost; bestRate = rate; break@outer }
                    }
                }
                app.voice.saveTraining(embs, best.first, best.second)
                // Học cách bộ nghe tiếng Việt viết tên "Elantra" theo giọng anh (có kiểm tra chéo và câu đối chứng)
                if (app.asr.isInstalled()) {
                    // Bộ nghe tiếng Việt trong máy (dùng lúc đọc báo) nghe từng lệnh thành gì: học chỗ nhầm
                    val tx = PROMPTS.indices.map { i -> texts.getOrNull(i)?.takeIf { it.isNotBlank() } ?: runCatching { app.asr.transcribe(clips[i]) }.getOrDefault("") }
                    val pairs = PROMPTS.indices.map { VoiceProfile.dialect(PROMPTS[it].text) to tx[it] }
                    val before = PROMPTS.indices.count { understood(PROMPTS[it].text, app.voice.correct(tx[it]), true) }
                    learn(pairs)
                    val after = PROMPTS.indices.count { understood(PROMPTS[it].text, app.voice.correct(tx[it]), true) }
                    heardCalls = tx
                    report = "Lệnh lúc đọc báo hiểu đúng: trước khi học $before/${PROMPTS.size} câu, sau khi học $after/${PROMPTS.size}."
                }
                if (WakeEngine.WAKE_WORDS && app.asr.isInstalled()) {
                    val tx = PROMPTS.indices.map { i -> texts.getOrNull(i)?.takeIf { it.isNotBlank() } ?: runCatching { app.asr.transcribe(clips[i]) }.getOrDefault("") }
                    val calls = PROMPTS.indices.filter { PROMPTS[it].kind == Kind.CALL }
                    val named = PROMPTS.indices.filter { PROMPTS[it].kind != Kind.NEG }
                    val negs = PROMPTS.indices.filter { PROMPTS[it].kind == Kind.NEG }.map { tx[it] }
                    fun safe(alias: String) = negs.none { WakeMatcher.find(it, setOf(alias)) != null }
                    fun learnFrom(idx: List<Int>) = idx.filter { WakeMatcher.find(tx[it]) == null }
                        .mapNotNull { WakeMatcher.learnAlias(tx[it]) }.filter { safe(it) }.toSet()
                    val before = named.count { WakeMatcher.find(tx[it]) != null }
                    // Kiểm tra chéo bỏ-một: học từ các câu còn lại, thử trên câu bỏ ra (đo đúng khả năng nhận câu mới)
                    val loo = calls.count { i -> WakeMatcher.find(tx[i], learnFrom(calls - i)) != null }
                    val aliases = learnFrom(calls)
                    val after = named.count { WakeMatcher.find(tx[it], aliases) != null }
                    val falseAlarm = negs.count { WakeMatcher.find(it, aliases) != null }
                    heardCalls = calls.map { tx[it] }
                    report = "Nhận ra tên: trước khi học $before/${named.size} câu, sau khi học $after/${named.size}. " +
                        "Kiểm tra chéo (câu mới chưa học): $loo/${calls.size}. Câu thường bị nhầm là gọi: $falseAlarm/${negs.size}."
                    app.voice.saveWakeLearning(aliases, loo.toFloat() / maxOf(1, calls.size))
                }
                Triple(embs.size, bestRate, best)
            }
            if (result == null) { txtResult.text = "Không phân tích được, thu lại giúp em nhé."; return@launch }
            app.wake.reload()
            showProfile()
            toast("Đã học xong giọng anh")
        }
    }

    private fun showProfile() {
        val v = app.voice
        txtResult.text = if (!v.enrolled) "Chưa huấn luyện." else
            "Đã học ${v.sampleCount} câu. Độ giống giọng trung bình giữa các câu: ${"%.2f".format(v.genuineMean)}. " +
                "Ngưỡng chấp nhận: ${"%.2f".format(v.threshold)} (càng cao càng khó người khác gọi). " +
                (if (app.asr.isInstalled()) {
                    "Bộ nghe tiếng Việt đã sẵn sàng. Đang tự sửa ${v.wordFixes.size} chữ và ${v.corrections.size} câu hay nghe nhầm." +
                        (if (report.isNotBlank()) " $report" else "") +
                        (if (heardCalls.isNotEmpty()) " Nghe được: " + heardCalls.joinToString(" | ") else "")
                } else "Chưa có bộ nghe tiếng Việt: tải ở Bước 1 để nghe lệnh lúc đang đọc báo.")
    }

    // ---------------- Bước 3 ----------------

    private fun showCommands() {
        val lines = VoiceTraining.LINES
        val sb = StringBuilder()
        var ok = 0
        lines.forEachIndexed { i, l ->
            val h = heard[l.text] ?: return@forEachIndexed
            val good = understood(l.text, app.voice.correct(h))
            if (good) ok++
            sb.append(if (good) "✓ " else "✗ ").append("“${l.text}”")
            if (!good) sb.append("\n     nghe thành “$h”")
            sb.append('\n')
        }
        if (heard.isNotEmpty()) sb.insert(0, "Hiểu đúng $ok/${heard.size} câu:\n")
        val v = app.voice
        if (v.wordFixes.isNotEmpty() || v.corrections.isNotEmpty())
            sb.append("\nĐang tự sửa ${v.wordFixes.size} chữ" + (if (v.wordFixes.isNotEmpty()) " (" + v.wordFixes.entries.take(6).joinToString(", ") { "${it.key}→${it.value}" } + ")" else "") + " và ${v.corrections.size} câu.")
        txtCommands.text = sb.toString().trimEnd()
        if (cmdIndex < lines.size) {
            txtCmdNow.text = "“${lines[cmdIndex].text}”\n" + lines[cmdIndex].hint
            btnCommand.text = "Câu ${cmdIndex + 1}/${lines.size}: bấm rồi đọc"
        } else {
            txtCmdNow.text = "Xong bài đọc!"
            btnCommand.text = "Đọc lại cả bài từ đầu"
        }
    }

    private fun speakCommand() {
        if (cmdIndex >= VoiceTraining.LINES.size) { cmdIndex = 0; heard.clear(); showCommands(); return }
        val target = VoiceTraining.COMMANDS[cmdIndex]
        if (recognizer == null) recognizer = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer!!.setRecognitionListener(object : RecognitionListener {
            override fun onResults(r: Bundle?) {
                val h = r?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                if (h.isBlank()) { toast("Chưa nghe rõ, đọc lại nhé"); showCommands(); return }
                heard[target] = h
                cmdIndex++
                saveCorrections()
                showCommands()
            }
            override fun onError(error: Int) { toast("Chưa nghe rõ, đọc lại nhé"); showCommands() }
            override fun onReadyForSpeech(p: Bundle?) { btnCommand.text = "Đang nghe… đọc đi anh" }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(v: Float) {}
            override fun onBufferReceived(b: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onPartialResults(p: Bundle?) {}
            override fun onEvent(t: Int, p: Bundle?) {}
        })
        // Nghe y như lúc anh bấm micro thật (cùng cách gợi ý từ cho Google)
        recognizer!!.startListening(
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "vi-VN")
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "vi-VN")
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                .apply {
                    if (android.os.Build.VERSION.SDK_INT >= 33)
                        putStringArrayListExtra(RecognizerIntent.EXTRA_BIASING_STRINGS, ArrayList(VoiceTraining.COMMANDS + listOf(AppConfig.raw("ten"))))
                }
        )
    }

    /** Lưu những gì học được từ bài đọc lệnh (Google). */
    private fun saveCorrections() = learn(heard.map { (t, h) -> VoiceProfile.dialect(t) to h })

    /**
     * Học chỗ nghe nhầm: chữ sai lặp lại ở ≥2 câu → sửa chữ; câu vẫn hiểu sai sau khi sửa chữ → sửa cả câu.
     * [pairs] = (câu mẫu đã đổi tiếng địa phương, câu nghe được).
     */
    private fun learn(pairs: List<Pair<String, String>>) {
        val v = app.voice
        val words = v.wordFixes + VoiceProfile.learnWordFixes(pairs)
        val map = v.corrections.toMutableMap()
        for ((target, h) in pairs) {
            val fixed = VoiceProfile.dialect(VoiceProfile.fixWords(h, words))
            if (understood(target, fixed)) continue
            val fh = Assistant.fold(h.lowercase()).trim()
            val ft = Assistant.fold(target.lowercase()).trim()
            if (fh.isNotBlank() && fh != ft && similarity(fh, ft) >= 0.45) map[fh] = target.lowercase()
        }
        v.saveCorrections(map, words)
    }

    /** Câu nghe được có ra đúng lệnh không: trùng chữ (bỏ dấu câu) hoặc ra cùng một việc. */
    private fun understood(target: String, heard: String, news: Boolean = false): Boolean {
        fun norm(s: String) = Assistant.fold(VoiceProfile.dialect(s).lowercase()).replace(Regex("[^a-z0-9 ]"), " ").replace(Regex("\\s+"), " ").trim()
        if (norm(target) == norm(heard)) return true
        val rt = Assistant.routeName(VoiceProfile.dialect(target), newsMode = news)
        return rt != "llm" && rt == Assistant.routeName(heard, newsMode = news) && similarity(norm(target), norm(heard)) >= 0.6
    }

    private fun similarity(a: String, b: String): Double {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length)
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        return 1.0 - d[a.length][b.length].toDouble() / maxOf(a.length, b.length, 1)
    }

    // ---------------- Bước 4 ----------------

    private fun testOnce() {
        if (recording) return
        recording = true
        toast("Nói một lệnh đi anh, vd “tin tiếp theo”")
        scope.launch {
            val clip = withContext(Dispatchers.IO) { recordUtterance { lv -> runOnUiThread { level.progress = lv } } }
            recording = false; level.progress = 0
            if (clip == null || clip.size < WakeEngine.SR / 3) { toast("Chưa nghe thấy gì"); return@launch }
            val (t, verdict) = withContext(Dispatchers.Default) {
                (if (app.asr.isInstalled()) runCatching { app.asr.transcribe(clip) }.getOrDefault("") else "") to app.voice.verify(clip)
            }
            val fixed = app.voice.correct(t)
            val score = verdict.second
            AlertDialog.Builder(this@VoiceTrainingActivity)
                .setTitle("Kết quả")
                .setMessage(
                    (if (t.isBlank()) "Chưa có bộ nghe tiếng Việt hoặc chưa nghe ra chữ." else "Nghe thành: “$t”" +
                        (if (fixed != t) "\nSau khi sửa: “$fixed”" else "") +
                        "\nApp hiểu là: " + Assistant.routeName(fixed, newsMode = true)) + "\n" +
                        (if (score == null) "Chưa có dấu vân giọng (hãy làm Bước 2)."
                        else "Độ giống giọng anh: ${"%.2f".format(score)} / ngưỡng ${"%.2f".format(app.voice.threshold)} → " +
                            if (verdict.first) "đúng giọng chủ nhà ✓" else "không nhận là giọng anh ✗")
                )
                .setPositiveButton("OK", null).show()
        }
    }

    private fun confirmClear() {
        AlertDialog.Builder(this).setTitle("Xoá dữ liệu giọng?")
            .setMessage("Dấu vân giọng và bảng sửa câu lệnh sẽ bị xoá. Ai nói cũng gọi được cho tới khi anh huấn luyện lại.")
            .setPositiveButton("Xoá") { _, _ -> app.voice.clear(); app.wake.reload(); clips.clear(); texts.clear(); report = ""; showPrompt(); showProfile(); showCommands() }
            .setNegativeButton("Thôi", null).show()
    }

    // ---------------- tiện ích ----------------

    private fun px(v: Int) = (v * dp).toInt()
    private fun lp() = LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8) }
    private fun title(s: String, size: Float) = TextView(this).apply {
        text = s; textSize = size; setTypeface(typeface, Typeface.BOLD); setPadding(0, px(18), 0, px(4))
    }
    private fun muted(s: String) = TextView(this).apply {
        text = s; textSize = 13f; setTextColor(getColor(R.color.muted)); setPadding(0, px(4), 0, px(4))
    }
    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; setTextColor(getColor(R.color.text)); setBackgroundResource(R.drawable.btn_bg)
        minHeight = px(48); setOnClickListener { onClick() }
    }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        recognizer?.destroy()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        enum class Kind { CALL, CMD, STOP, NEG }
        data class Prompt(val text: String, val hint: String, val kind: Kind)
        /**
         * Lệnh hay dùng lúc đang đọc báo, nói nhiều kiểu (thường, nhanh, nhỏ, xa máy) để có dấu vân giọng
         * đủ biến thể, đồng thời biết bộ nghe tiếng Việt trong máy nghe nhầm giọng anh ra sao.
         */
        val PROMPTS = listOf(
            Prompt("Dừng lại", "Nói bình thường", Kind.CMD),
            Prompt("Tin tiếp theo", "Nói nhanh, liền hơi", Kind.CMD),
            Prompt("Đọc tin số hai", "Nói bình thường", Kind.CMD),
            Prompt("Tóm tắt bài này", "Nói nhỏ, như đang lái xe", Kind.CMD),
            Prompt("Tìm tin khác đi", "Nói nhanh", Kind.CMD),
            Prompt("Đọc hết bài", "Nói bình thường", Kind.CMD),
            Prompt("Có tin game mới không", "Nói nhanh", Kind.CMD),
            Prompt("Đường ra sân bay có kẹt không", "Nói nhanh", Kind.CMD),
            Prompt("Bỏ qua bài này", "Để máy xa khoảng 1 mét", Kind.CMD),
            Prompt("Đọc tin thứ nhất", "Nói nhỏ", Kind.CMD),
            Prompt("Cập nhật tin mới", "Nói nhanh", Kind.CMD),
            Prompt("Đọc tin về xe hơi đi", "Nói giọng quê tự nhiên", Kind.CMD),
        )
    }
}

object VoiceTraining {
    data class Line(val text: String, val hint: String)

    /**
     * Bài đọc lệnh cho giọng miền Trung, nói nhanh: mỗi câu chứa chỗ bộ nhận giọng hay nghe nhầm
     * (dấu hỏi/ngã, tr/ch, gi/d/r, s/x, vần cuối n/ng và t/c, nuốt chữ khi nói nhanh, tiếng địa phương).
     */
    val LINES = listOf(
        Line("Đọc tin tức", "Nói bình thường"),
        Line("Tin tiếp theo", "Nói nhanh, liền một hơi"),
        Line("Đọc tin số ba", "Nói nhanh: “tin” hay bị nghe thành “tinh”"),
        Line("Tóm tắt tin số hai", "Dấu sắc/hỏi dễ lẫn"),
        Line("Đọc hết bài này", "Vần “ết” giọng Trung hay thành “ếch”"),
        Line("Tìm tin khác", "Nói nhanh"),
        Line("Cập nhật tin mới", "Nói nhanh"),
        Line("Đọc tin thứ nhất", "Nói kiểu quê: “thứ nhứt” cũng được"),
        Line("Tin game giảm giá", "“gi” dễ thành “d”"),
        Line("Có phim gì mới không", "“gì” dễ thành “dì”"),
        Line("Tin xe ô tô mới nhất", "“x” dễ lẫn “s”"),
        Line("Đường Nguyễn Tất Thành có kẹt không", "Dấu ngã và vần cuối “t”"),
        Line("Từ đây đến sân bay mất bao lâu", "Nói nhanh: “từ đây” hay thành “từ đại”"),
        Line("Chỉ đường tới Ori Garden", "Tên riêng tiếng Anh"),
        Line("Tuyến nào đi nhanh nhất", "“tuyến” dễ thành “tiến”"),
        Line("Ngã ba Huế có đông xe không", "Dấu ngã, “Huế” dễ thành “Huệ”"),
        Line("Trời hôm nay có mưa không", "“tr” dễ lẫn “ch”"),
        Line("Hãy nhớ rằng anh thích tin game", "“r” dễ thành “d”"),
        Line("Khởi động lại", "Dấu hỏi giọng Trung dễ thành nặng"),
        Line("Dừng lại", "Nói dứt khoát"),
        Line("Đường mô đang kẹt rứa em", "Nói giọng quê tự nhiên"),
        Line("Răng chừ chưa có tin mới", "Nói giọng quê tự nhiên"),
        Line("Bựa ni có tin chi hay không", "Nói giọng quê, nói nhanh"),
    )
    val COMMANDS = LINES.map { it.text }
}
