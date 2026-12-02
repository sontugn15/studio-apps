package com.studioapp.screentranslator

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var downloadInfo: TextView

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = Prefs.get(this)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }

        col.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 28f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#11161D"))
        })
        col.addView(text("Lướt tới đâu, bản dịch hiện đè lên đúng chỗ chữ gốc tới đó, trong mọi ứng dụng: Facebook, Chrome, báo, email… Chọn dịch online bằng Google cho câu tự nhiên, hoặc offline ngay trên máy cho riêng tư."))

        status = TextView(this).apply {
            textSize = 16f
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setTypeface(typeface, Typeface.BOLD)
        }
        col.addView(status, lp(top = 18))

        col.addView(heading("1. Bật dịch vụ"))
        col.addView(text("Mở Cài đặt › Trợ năng › Ứng dụng đã tải xuống (Installed apps) › Dịch màn hình › Bật."))
        col.addView(button("Mở cài đặt Trợ năng") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        col.addView(text("Nếu nút bật bị mờ và báo \"Cài đặt bị hạn chế\" (Android 13 trở lên với app cài từ file APK): mở Thông tin ứng dụng, bấm dấu ⋮ góc trên phải › \"Cho phép cài đặt bị hạn chế\", rồi quay lại bật."))
        col.addView(button("Mở Thông tin ứng dụng") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })

        col.addView(heading("2. Dịch sang"))
        val codes = TranslateLanguage.getAllLanguages()
            .sortedBy { name(it) }
        val spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, codes.map { name(it) })
        spinner.setSelection(codes.indexOf(Prefs.target(prefs)).coerceAtLeast(0))
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (codes[pos] != Prefs.target(prefs)) prefs.edit().putString(Prefs.TARGET, codes[pos]).apply()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        col.addView(spinner, lp(top = 6))

        col.addView(heading("Bộ dịch"))
        val engines = listOf("google" to "Google Dịch online: câu tự nhiên hơn, cần mạng. Chữ trên màn hình được gửi tới Google để dịch.",
            "offline" to "Offline trên máy (ML Kit): riêng tư, không cần mạng, nhưng câu cứng hơn.")
        val group = RadioGroup(this)
        val current = prefs.getString(Prefs.ENGINE, "google")
        engines.forEachIndexed { i, (code, label) ->
            group.addView(RadioButton(this).apply {
                id = 1000 + i
                text = label
                textSize = 15f
                isChecked = code == current
                setPadding(0, dp(6), 0, dp(6))
            })
        }
        group.setOnCheckedChangeListener { _, checked -> prefs.edit().putString(Prefs.ENGINE, engines[checked - 1000].first).apply() }
        col.addView(group, lp(top = 4))

        col.addView(CheckBox(this).apply {
            text = "Dịch cả chữ trong ảnh và chữ vẽ riêng (OCR, Android 11 trở lên)"
            textSize = 15f
            isChecked = prefs.getBoolean(Prefs.OCR, true)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(Prefs.OCR, on).apply() }
            layoutParams = lp(top = 10)
        })

        col.addView(heading("3. Gói dịch offline (dự phòng khi mất mạng, nên tải bằng Wi-Fi)"))
        col.addView(text("Mỗi cặp ngôn ngữ cần một gói khoảng 30 MB, tải một lần rồi dịch không cần mạng. Gói cho ngôn ngữ khác sẽ tự tải khi gặp."))
        downloadInfo = text("")
        col.addView(button("Tải gói Tiếng Anh → ngôn ngữ đã chọn") { predownload(TranslateLanguage.ENGLISH, Prefs.target(prefs)) })
        col.addView(button("Tải gói Tiếng Trung → ngôn ngữ đã chọn") { predownload(TranslateLanguage.CHINESE, Prefs.target(prefs)) })
        col.addView(button("Tải gói Tiếng Nhật → ngôn ngữ đã chọn") { predownload(TranslateLanguage.JAPANESE, Prefs.target(prefs)) })
        col.addView(downloadInfo)

        col.addView(heading("Cách dùng"))
        col.addView(text("• Khi dịch vụ bật, một nút tròn nhỏ hiện ở mép màn hình. Chạm để tạm tắt/bật lại bản dịch. Kéo để dời chỗ. Nhấn giữ để mở màn hình này.\n• Khi đang lướt, bản dịch ẩn đi; dừng tay là bản dịch hiện lại ở phần mới.\n• Tự nhận ra tiếng Trung, Anh, Nhật, Hàn… và hơn 50 ngôn ngữ khác. Muốn dịch sang tiếng Trung thì chọn \"Tiếng Trung\" ở bước 2.\n• Bản dịch nằm sát đúng dòng chữ gốc, dùng lại màu nền và màu chữ của ứng dụng (Android 11 trở lên).\n• Chữ đã ở ngôn ngữ đích sẽ được giữ nguyên.\n• Chữ trong ảnh (logo, nhãn, ảnh sản phẩm) được đọc bằng OCR sau khi dừng lướt khoảng 1 giây. Chữ trong video đang chạy và game chưa dịch được."))

        setContentView(ScrollView(this).apply {
            setBackgroundColor(Color.WHITE)
            addView(col)
        })
    }

    override fun onResume() {
        super.onResume()
        val on = isServiceOn()
        status.text = if (on) "● Đang bật: mở ứng dụng bất kỳ và lướt để xem bản dịch" else "○ Dịch vụ chưa bật: làm bước 1"
        status.setTextColor(Color.parseColor(if (on) "#1D7A3C" else "#B3261E"))
        status.background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(Color.parseColor(if (on) "#E8F5EC" else "#FCEBEA"))
        }
    }

    private fun isServiceOn(): Boolean {
        val cn = ComponentName(this, ScreenTranslateService::class.java).flattenToString()
        val list = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return list.split(':').any { it.equals(cn, ignoreCase = true) }
    }

    private fun predownload(src: String, target: String) {
        if (target == src) {
            downloadInfo.text = "Ngôn ngữ đích trùng ngôn ngữ nguồn: không cần gói này."
            return
        }
        downloadInfo.text = "Đang tải gói ${name(src)} → ${name(target)}…"
        val tr = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(src)
                .setTargetLanguage(target)
                .build()
        )
        tr.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener { downloadInfo.text = "Đã có gói ${name(src)} → ${name(target)}."; tr.close() }
            .addOnFailureListener { downloadInfo.text = "Tải thất bại: ${it.message}. Kiểm tra mạng rồi thử lại."; tr.close() }
    }

    private fun name(code: String): String =
        Locale.forLanguageTag(code).getDisplayName(Locale("vi"))
            .replaceFirstChar { it.titlecase(Locale("vi")) }

    private fun lp(top: Int = 0) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(top) }

    private fun heading(s: String) = TextView(this).apply {
        text = s
        textSize = 18f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(Color.parseColor("#11161D"))
        layoutParams = lp(top = 24)
    }

    private fun text(s: String) = TextView(this).apply {
        text = s
        textSize = 15f
        setTextColor(Color.parseColor("#3D4650"))
        setLineSpacing(0f, 1.2f)
        layoutParams = lp(top = 6)
    }

    private fun button(s: String, onClick: () -> Unit) = Button(this).apply {
        text = s
        isAllCaps = false
        setOnClickListener { onClick() }
        layoutParams = lp(top = 8)
    }
}
