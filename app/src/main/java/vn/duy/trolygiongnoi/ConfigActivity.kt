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

/** Màn hình Cấu hình: sửa câu nói, chữ giao diện, prompt, tính năng. Lưu là có hiệu lực ngay. */
class ConfigActivity : Activity() {

    private val inputs = linkedMapOf<String, () -> String>()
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

        body.addView(muted("Lưu xong là app dùng ngay, không cần cài lại. Trong câu nói có thể dùng: {ten} tên trợ lý, {chu} tên chủ nhà, {goi} cách gọi chủ nhà, {xung} cách trợ lý xưng, {buoi} sáng/trưa/chiều/tối, {n} số tin, {i} số thứ tự tin, {nguon} tên báo."))

        var group = ""
        for (f in AppConfig.FIELDS) {
            if (f.group != group) {
                group = f.group
                body.addView(TextView(this).apply {
                    text = group
                    textSize = 18f
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setPadding(0, px(22), 0, px(4))
                })
            }
            addField(body, f)
        }

        body.addView(button("Nghe thử câu chào") {
            save(silent = true)
            (application as App).speaker.say(AppConfig.text("loi_chao"))
        }.withTopMargin())
        body.addView(button("Sao chép cấu hình (gửi cho Claude)") { copyExport() }.withTopMargin())
        body.addView(button("Khôi phục tất cả về mặc định") { confirmReset() }.withTopMargin())
        setContentView(root)
    }

    private fun addField(parent: LinearLayout, f: AppConfig.Field) {
        val value = AppConfig.raw(f.key)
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
                inputType = when (f.type) {
                    AppConfig.Type.NUMBER -> InputType.TYPE_CLASS_NUMBER
                    AppConfig.Type.LONG -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                    else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                }
                if (f.type == AppConfig.Type.LONG) { minLines = 5; maxLines = 18 } else maxLines = 4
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

    // ---- tiện ích giao diện ----
    private fun px(v: Int) = (v * dp).toInt()

    private fun muted(s: String) = TextView(this).apply {
        text = s
        textSize = 13f
        setTextColor(getColor(R.color.muted))
        setPadding(0, px(4), 0, px(4))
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
