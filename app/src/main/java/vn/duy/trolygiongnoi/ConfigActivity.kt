package vn.duy.trolygiongnoi

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel

/** Màn hình Cấu hình: các mục thu gọn theo nhóm việc. Lưu là có hiệu lực ngay. */
class ConfigActivity : Activity() {
    private companion object { const val REQ_CAR_ART = 41; const val REQ_MANUAL = 42 }


    private val inputs = linkedMapOf<String, () -> String>()
    private var asrJob: kotlinx.coroutines.Job? = null

    override fun onDestroy() { asrJob?.cancel(); uiScope.cancel(); updater?.release(); super.onDestroy() }
    private var updater: Updater? = null
    private val uiScope = kotlinx.coroutines.MainScope()
    private fun lifecycleScopeLaunch(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = uiScope.launch(block = block)
    private val dp get() = resources.displayMetrics.density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
        }
        // Thanh trên: tiêu đề + nút Lưu
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(16), px(12), px(16), px(8))
        }
        top.addView(TextView(this).apply {
            text = AppConfig.text("ui_cau_hinh")
            textSize = 22f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        top.addView(button("Lưu") { save() })
        root.addView(top)

        val scroll = ScrollView(this)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), 0, px(16), px(24))
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        body.addView(muted("Chạm vào từng mục để mở. Lưu xong là dùng ngay."))

        // Phiên bản + kiểm tra cập nhật
        val ver = runCatching { packageManager.getPackageInfo(packageName, 0) }.getOrNull()
        val verInfo = muted("Phiên bản hiện tại: ${ver?.versionName ?: "?"} (mã ${ver?.longVersionCode ?: "?"})")
        body.addView(verInfo)
        body.addView(button("Kiểm tra cập nhật") {
            verInfo.text = "Đang kiểm tra bản mới…"
            lifecycleScopeLaunch {
                val ok = RemoteConfig.fetch(this@ConfigActivity, (application as App).prefs.configUrl)
                val u = RemoteConfig.update
                verInfo.text = "Phiên bản hiện tại: ${ver?.versionName} (mã ${ver?.longVersionCode})" + when {
                    !ok -> "\nChưa kiểm tra được (kiểm tra mạng)."
                    u != null && u.versionCode > (ver?.longVersionCode ?: 0L) -> "\nCó bản mới ${u.versionName}."
                    else -> "\nĐang dùng bản mới nhất."
                }
                if (ok) (updater ?: Updater(this@ConfigActivity).also { updater = it }).checkAndPrompt(manual = true)
            }
        }.withTopMargin())

        val sections = linkedMapOf<String, LinearLayout>()
        for (f in AppConfig.FIELDS) {
            val box = sections.getOrPut(f.group) { section(body, f.group, expanded = f.group == AppConfig.G_AI) }
            addField(box, f)
        }

        // Tin tức: các trang báo
        sections[AppConfig.G_NEWS]?.let { box ->
            box.addView(muted("Đang đọc: " + (application as App).prefs.sources.joinToString(", ") { hostOf(it) }), 0)
            box.addView(button(AppConfig.text("ui_trang_truy_cap") + " (sửa danh sách báo)") {
                startActivity(Intent(this, SourcesActivity::class.java))
            }.withTopMargin())
        }

        // Giọng nói: huấn luyện
        sections[AppConfig.G_VOICE]?.let { box ->
            val app = application as App
            val asrInfo = muted("")
            box.addView(asrInfo)
            fun showAsr(st: VietAsr.State) {
                asrInfo.text = "Bộ nghe tiếng Việt (bắt tiếng “" + AppConfig.raw("ten") + " ơi”): " + when (st) {
                    is VietAsr.State.Ready -> "đã sẵn sàng."
                    is VietAsr.State.Downloading -> "đang tải ${(st.progress * 100).toInt()}%…"
                    is VietAsr.State.Extracting -> "đang giải nén…"
                    is VietAsr.State.Error -> st.message + ". Bấm nút dưới để tải lại."
                    is VietAsr.State.Missing -> "chưa tải (khoảng ${VietAsr.SIZE_MB} MB, một lần)."
                }
            }
            app.scope.launch { app.asr.state.collect { st -> runOnUiThread { showAsr(st) } } }.also { asrJob = it }
            box.addView(button("Tải bộ nghe tiếng Việt") { app.asr.ensure(app.scope) { app.wake.reload() } }.withTopMargin())
            box.addView(muted(if (app.voice.enrolled) "Đã huấn luyện giọng anh." else "Chưa huấn luyện giọng."))
            box.addView(button("Huấn luyện giọng nói") { startActivity(Intent(this, VoiceTrainingActivity::class.java)) }.withTopMargin())
        }

        // Trên xe: Bluetooth
        sections[AppConfig.G_CAR]?.let { box ->
            carInfo = muted("")
            box.addView(carInfo)
            updateCarInfo()
            box.addView(button("Chọn Bluetooth của xe") { chooseCar() }.withTopMargin())
            carArtInfo = muted("")
            box.addView(carArtInfo)
            updateCarArtInfo()
            box.addView(button("Chọn ảnh xe hiện trên Android Auto") {
                runCatching {
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), REQ_CAR_ART)
                }
            }.withTopMargin())
            box.addView(button("Dùng lại ảnh mặc định") { CarArt.clearCustom(this); updateCarArtInfo() }.withTopMargin())
            box.addView(button("Cho phép app tự bật lên khi lên xe") {
                startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:$packageName")))
            }.withTopMargin())
        }

        // Trên xe: sổ tay hướng dẫn sử dụng (file JSON rút gọn, chỉ nằm trong máy)
        sections[AppConfig.G_CAR]?.let { box ->
            manualInfo = muted("")
            box.addView(manualInfo)
            updateManualInfo()
            box.addView(button("Nạp sổ tay xe (file .json)") {
                runCatching {
                    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_MANUAL)
                }
            }.withTopMargin())
            box.addView(button("Xoá sổ tay xe khỏi máy") { (application as App).manual.clear(); updateManualInfo() }.withTopMargin())
        }

        // Bộ nhớ
        sections[AppConfig.G_MEM]?.let { box ->
            memoryInfo = muted("")
            box.addView(memoryInfo)
            updateMemoryInfo()
            box.addView(button("Xem / xoá từng ghi nhớ") { showFacts() }.withTopMargin())
            box.addView(button("Thêm ghi nhớ") { addFactDialog() }.withTopMargin())
            box.addView(button("Xoá toàn bộ bộ nhớ") { confirmClearMemory() }.withTopMargin())
        }

        // Trợ lý: thử Gemini
        sections[AppConfig.G_AI]?.let { box ->
            val gInfo = muted("")
            box.addView(gInfo)
            box.addView(button("Thử Gemini (lưu khoá trước)") {
                val app = application as App
                if (!app.gemini.enabled) gInfo.text = "Chưa nhập khoá Gemini hoặc đang tắt Gemini."
                else lifecycleScopeLaunch {
                    gInfo.text = "Đang hỏi Gemini…"
                    val t0 = System.currentTimeMillis()
                    val r = runCatching { app.gemini.ask("Trả lời đúng một câu ngắn bằng tiếng Việt.", "Chào bạn, bạn là ai?", fresh = true) { } }
                    val ms = System.currentTimeMillis() - t0
                    app.gemini.reset()
                    gInfo.text = r.fold({ "Gemini trả lời sau $ms ms: ${it.trim().take(120)}" }, { "Gemini lỗi: ${it.message?.take(160)}" })
                }
            }.withTopMargin())
        }

        // Nâng cao
        sections[AppConfig.G_ADV]?.let { box ->
            box.addView(muted("Có thể dùng {ten}, {goi}, {xung}, {buoi} trong chữ."), 0)
            box.addView(button("Sao chép cấu hình (gửi cho Claude)") { copyExport() }.withTopMargin())
            box.addView(button("Khôi phục tất cả về mặc định") { confirmReset() }.withTopMargin())
        }
        setContentView(root)
    }

    private fun addField(parent: LinearLayout, f: AppConfig.Field) {
        val value = AppConfig.raw(f.key)
        if (f.type == AppConfig.Type.CHOICE) {
            parent.addView(TextView(this).apply { text = f.label; textSize = 14f; setPadding(0, px(12), 0, px(4)) })
            val group = android.widget.RadioGroup(this)
            f.options.forEachIndexed { i, (v, label) ->
                group.addView(android.widget.RadioButton(this).apply {
                    id = View.generateViewId(); tag = v; text = label; textSize = 15f
                    setTextColor(getColor(R.color.text))
                    isChecked = v == value.trim().lowercase() || (i == 0 && f.options.none { it.first == value.trim().lowercase() })
                })
            }
            parent.addView(group)
            if (f.help.isNotBlank()) parent.addView(muted(AppConfig.fill(f.help)))
            inputs[f.key] = { group.findViewById<View>(group.checkedRadioButtonId)?.tag?.toString() ?: f.default }
            return
        }
        if (f.type == AppConfig.Type.BOOL) {
            val sw = Switch(this).apply {
                text = f.label
                textSize = 15f
                isChecked = AppConfig.bool(f.key)
                setTextColor(getColor(R.color.text))
                setPadding(0, px(10), 0, px(4))
            }
            parent.addView(sw)
            inputs[f.key] = { sw.isChecked.toString() }
        } else {
            parent.addView(TextView(this).apply {
                text = f.label
                textSize = 14f
                setPadding(0, px(12), 0, px(4))
            })
            val edit = EditText(this).apply {
                setText(value)
                textSize = 15f
                setTextColor(getColor(R.color.text))
                setHintTextColor(getColor(R.color.muted))
                setBackgroundResource(R.drawable.card_bg)
                setPadding(px(12), px(10), px(12), px(10))
                gravity = Gravity.TOP or Gravity.START
                inputType = if (f.secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else when (f.type) {
                    AppConfig.Type.NUMBER -> InputType.TYPE_CLASS_NUMBER
                    AppConfig.Type.LONG -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                    else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                }
                if (f.type == AppConfig.Type.LONG) { minLines = 5; maxLines = 18 } else if (f.secret) isSingleLine = true else maxLines = 4
                if (f.help.isNotBlank()) hint = AppConfig.fill(f.help)
            }
            parent.addView(edit, LinearLayout.LayoutParams(-1, -2))
            inputs[f.key] = { edit.text.toString().trim() }
        }
        if (f.help.isNotBlank() && f.type == AppConfig.Type.BOOL) parent.addView(muted(AppConfig.fill(f.help)))
    }

    private fun save(silent: Boolean = false) {
        AppConfig.save(inputs.mapValues { it.value() })
        // Hội thoại AI tự làm mới với prompt mới ở câu hỏi kế tiếp (theo AppConfig.version)
        if (!silent) {
            Toast.makeText(this, "Đã lưu cấu hình", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    private fun copyExport() {
        save(silent = true)
        val json = AppConfig.exportJson()
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("cấu hình", json))
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, json), "Gửi cấu hình"))
    }

    private fun confirmReset() {
        AlertDialog.Builder(this)
            .setTitle("Khôi phục mặc định?")
            .setMessage("Mọi chỉnh sửa trong màn hình này sẽ mất.")
            .setPositiveButton("Khôi phục") { _, _ -> AppConfig.resetAll(); recreate() }
            .setNegativeButton("Thôi", null)
            .show()
    }

    private lateinit var carInfo: TextView

    private fun updateCarInfo() {
        val name = Car.savedName(this)
        val overlay = android.provider.Settings.canDrawOverlays(this)
        carInfo.text = (if (name != null) "Xe đã chọn: $name." else "Chưa chọn xe.") +
            (if (overlay) " Đã cho phép tự bật app." else " Chưa cho phép tự bật app: khi lên xe sẽ chỉ hiện thông báo để chạm mở.") +
            " Âm thanh tự phát qua loa xe khi đã kết nối Bluetooth."
    }

    override fun onResume() {
        super.onResume()
        if (::carInfo.isInitialized) updateCarInfo()
    }

    private fun chooseCar() {
        if (!Car.hasBtPermission(this)) {
            requestPermissions(arrayOf(android.Manifest.permission.BLUETOOTH_CONNECT), 9)
            Toast.makeText(this, "Cho phép quyền Thiết bị lân cận rồi bấm lại", Toast.LENGTH_LONG).show()
            return
        }
        val devices = Car.bondedDevices(this)
        if (devices.isEmpty()) {
            Toast.makeText(this, "Chưa có thiết bị Bluetooth nào được ghép đôi. Hãy ghép điện thoại với xe trước.", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Chọn Bluetooth của xe")
            .setItems((devices.map { it.first } + "Bỏ chọn").toTypedArray()) { _, which ->
                if (which == devices.size) Car.save(this, null, null)
                else Car.save(this, devices[which].first, devices[which].second)
                updateCarInfo()
            }
            .show()
    }

    private lateinit var memoryInfo: TextView
    private val memory get() = (application as App).memory

    private fun updateMemoryInfo() {
        val kb = memory.logSizeBytes() / 1024
        memoryInfo.text = "Đang nhớ ${memory.facts.size} điều về chủ nhà, đã lưu ${memory.turnCount()} lượt trò chuyện ($kb KB). " +
            "Tất cả chỉ nằm trong điện thoại này."
    }

    private fun showFacts() {
        val fs = memory.facts
        if (fs.isEmpty()) { Toast.makeText(this, "Chưa có ghi nhớ nào", Toast.LENGTH_SHORT).show(); return }
        val df = java.text.SimpleDateFormat("dd/MM", java.util.Locale.getDefault())
        val items = fs.map { "${df.format(java.util.Date(it.time))} · ${it.text}" }.reversed().toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Bấm vào ghi nhớ để xoá")
            .setItems(items) { _, which ->
                val idx = fs.size - 1 - which
                AlertDialog.Builder(this)
                    .setMessage("Xoá ghi nhớ này?\n\n${fs[idx].text}")
                    .setPositiveButton("Xoá") { _, _ -> memory.removeFact(idx); updateMemoryInfo(); showFacts() }
                    .setNegativeButton("Thôi", null)
                    .show()
            }
            .setNegativeButton("Đóng", null)
            .show()
    }

    private fun addFactDialog() {
        val edit = EditText(this).apply {
            hint = AppConfig.fill("Ví dụ: {goi} thích cà phê sữa đá, không thích nhạc quá ồn")
            setPadding(px(16), px(12), px(16), px(12))
        }
        AlertDialog.Builder(this)
            .setTitle("Thêm ghi nhớ")
            .setView(edit)
            .setPositiveButton("Lưu") { _, _ ->
                if (memory.addFact(edit.text.toString(), "dan")) updateMemoryInfo()
                else Toast.makeText(this, "Ghi nhớ quá ngắn", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Thôi", null)
            .show()
    }

    private fun confirmClearMemory() {
        AlertDialog.Builder(this)
            .setTitle("Xoá toàn bộ bộ nhớ?")
            .setMessage("Mọi ghi nhớ và lịch sử trò chuyện sẽ bị xoá vĩnh viễn.")
            .setPositiveButton("Xoá hết") { _, _ -> memory.clearAll(); updateMemoryInfo() }
            .setNegativeButton("Thôi", null)
            .show()
    }

    // ---- tiện ích giao diện ----
    /** Một mục thu gọn được: chạm tiêu đề để mở / đóng. */
    private fun section(parent: LinearLayout, title: String, expanded: Boolean): LinearLayout {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(4), 0, 0, px(8))
            visibility = if (expanded) View.VISIBLE else View.GONE
        }
        val header = TextView(this).apply {
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(getColor(R.color.text))
            setBackgroundResource(R.drawable.card_bg)
            setPadding(px(14), px(14), px(14), px(14))
            fun refresh() { text = (if (content.visibility == View.VISIBLE) "▾  " else "▸  ") + title }
            refresh()
            setOnClickListener {
                content.visibility = if (content.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                refresh()
            }
        }
        parent.addView(header, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(12) })
        parent.addView(content, LinearLayout.LayoutParams(-1, -2))
        return content
    }

    private fun hostOf(url: String) = runCatching { java.net.URI(url).host.removePrefix("www.") }.getOrNull() ?: url

    private fun px(v: Int) = (v * dp).toInt()

    private fun muted(s: String) = TextView(this).apply {
        text = s
        textSize = 13f
        setTextColor(getColor(R.color.muted))
        setPadding(0, px(4), 0, px(4))
    }

    private var carArtInfo: TextView? = null
    private fun updateCarArtInfo() {
        carArtInfo?.text = if (CarArt.hasCustom(this)) "Ảnh trên Android Auto: ảnh xe anh đã chọn." else "Ảnh trên Android Auto: ảnh mặc định (nền tối, tên xe và phiên bản)."
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_MANUAL && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            manualInfo?.text = "Đang nạp sổ tay…"
            val app = application as App
            lifecycleScopeLaunch {
                val err = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { app.manual.import(uri) }
                updateManualInfo()
                if (err != null) manualInfo?.text = "Không nạp được sổ tay: $err"
            }
        }
        if (requestCode == REQ_CAR_ART && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val ok = CarArt.saveCustom(this, uri)
            updateCarArtInfo()
            if (!ok) carArtInfo?.text = "Không đọc được ảnh này, anh chọn ảnh khác nhé."
        }
    }

    private var manualInfo: TextView? = null
    private fun updateManualInfo() {
        val m = (application as App).manual
        manualInfo?.text = if (!m.loaded) "Sổ tay xe: chưa nạp. Nạp file sổ tay rút gọn để hỏi về xe, ví dụ \"áp suất lốp bao nhiêu\", \"đèn báo này là gì\"."
        else lifecycleScopeLaunch {
            val n = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { m.chunkCount }
            manualInfo?.text = "Sổ tay xe: đã nạp ($n đoạn). ${m.name}"
        }.let { "Sổ tay xe: đang mở…" }
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(getColor(R.color.text))
        setBackgroundResource(R.drawable.btn_bg)
        setPadding(px(16), 0, px(16), 0)
        setOnClickListener { onClick() }
    }

    private fun View.withTopMargin() = apply {
        layoutParams = LinearLayout.LayoutParams(-1, px(48)).apply { topMargin = px(10) }
    }
}
