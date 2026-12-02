package com.studioapp.screentranslator

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.languageid.LanguageIdentifier
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Reads the text the foreground app shows, translates it on device with ML Kit
 * and draws each translation over the original text, in an overlay that lets
 * touches pass through. While the user scrolls the overlay is hidden; when the
 * scroll settles the visible text is read again and the overlay is redrawn.
 */
class ScreenTranslateService : AccessibilityService() {

    private data class Item(val text: String, val rect: Rect)

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private var overlay: FrameLayout? = null
    private var bubble: TextView? = null
    private var bubbleLp: WindowManager.LayoutParams? = null

    private var enabled = true
    private var target = "vi"
    private var items: List<Item> = emptyList()

    // text -> translation (null = keep original: already in target language / unknown)
    private val cache = object : LinkedHashMap<String, String?>(512, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>?) = size > 4000
    }
    private val pending = HashSet<String>()
    private val translators = HashMap<String, Translator>()
    private val ready = HashSet<String>()
    private val waiting = HashMap<String, MutableList<String>>()
    private var langId: LanguageIdentifier? = null
    private var generation = 0

    private var firstPendingAt = 0L
    private val refreshRunnable = Runnable { firstPendingAt = 0L; refresh() }
    private val renderRunnable = Runnable { render() }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        when (key) {
            Prefs.TARGET -> {
                val t = Prefs.target(p)
                if (t != target) { target = t; resetTranslation(); updateBubble(); scheduleRefresh(0) }
            }
            Prefs.ENABLED -> {
                val e = p.getBoolean(Prefs.ENABLED, true)
                if (e != enabled) { enabled = e; applyEnabled() }
            }
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onServiceConnected() {
        super.onServiceConnected()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = Prefs.get(this)
        target = Prefs.target(prefs)
        enabled = prefs.getBoolean(Prefs.ENABLED, true)
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        langId = LanguageIdentification.getClient(
            LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.45f).build()
        )
        addOverlay()
        addBubble()
        scheduleRefresh(300)
    }

    // ---------- windows ----------

    private fun addOverlay() {
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        val v = FrameLayout(this)
        try { wm.addView(v, lp); overlay = v } catch (e: Exception) { overlay = null }
    }

    private fun addBubble() {
        val size = dp(46)
        val tv = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
            elevation = dp(4).toFloat()
        }
        val lp = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        val dm = resources.displayMetrics
        lp.x = prefs.getInt(Prefs.BUBBLE_X, dm.widthPixels - size - dp(6))
        lp.y = prefs.getInt(Prefs.BUBBLE_Y, (dm.heightPixels * 0.42f).toInt())

        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        val longPress = Runnable {
            moved = true
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        tv.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = lp.x; startY = lp.y; moved = false
                    main.postDelayed(longPress, 650)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (!moved && (abs(dx) > dp(8) || abs(dy) > dp(8))) { moved = true; main.removeCallbacks(longPress) }
                    if (moved) {
                        lp.x = (startX + dx).toInt(); lp.y = (startY + dy).toInt()
                        try { wm.updateViewLayout(tv, lp) } catch (_: Exception) {}
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(longPress)
                    if (!moved && e.actionMasked == MotionEvent.ACTION_UP) toggle()
                    else prefs.edit().putInt(Prefs.BUBBLE_X, lp.x).putInt(Prefs.BUBBLE_Y, lp.y).apply()
                }
            }
            true
        }
        try { wm.addView(tv, lp); bubble = tv; bubbleLp = lp } catch (e: Exception) { bubble = null }
        updateBubble()
    }

    private fun updateBubble() {
        val b = bubble ?: return
        b.text = if (enabled) target.uppercase() else "Tắt"
        b.alpha = if (enabled) 0.95f else 0.6f
        b.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor(if (enabled) "#1450B4" else "#56606C"))
            setStroke(dp(2), Color.WHITE)
        }
    }

    private fun toggle() {
        enabled = !enabled
        prefs.edit().putBoolean(Prefs.ENABLED, enabled).apply()
        applyEnabled()
        Toast.makeText(this, if (enabled) "Đã bật dịch màn hình" else "Đã tạm tắt dịch", Toast.LENGTH_SHORT).show()
    }

    private fun applyEnabled() {
        updateBubble()
        if (enabled) scheduleRefresh(0) else { main.removeCallbacks(refreshRunnable); overlay?.removeAllViews() }
    }

    // ---------- events ----------

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !enabled) return
        if (event.packageName?.toString() == packageName) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                overlay?.alpha = 0f
                firstPendingAt = 0L
                scheduleRefresh(170)
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                overlay?.removeAllViews()
                scheduleRefresh(350)
            }
            else -> scheduleRefresh(280)
        }
    }

    override fun onInterrupt() {}

    /** Debounce, but never wait more than ~1 s while content keeps changing. */
    private fun scheduleRefresh(delay: Long) {
        val now = SystemClock.uptimeMillis()
        if (firstPendingAt == 0L) firstPendingAt = now
        main.removeCallbacks(refreshRunnable)
        val d = if (now - firstPendingAt > 1000) 0L else delay
        main.postDelayed(refreshRunnable, d)
    }

    // ---------- read screen ----------

    private fun refresh() {
        if (!enabled) return
        val roots = ArrayList<AccessibilityNodeInfo>()
        try {
            for (w in windows) {
                if (w.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                val r = w.root ?: continue
                if (r.packageName?.toString() == packageName) continue
                roots.add(r)
            }
        } catch (_: Exception) {}
        if (roots.isEmpty()) rootInActiveWindow?.let { if (it.packageName?.toString() != packageName) roots.add(it) }

        val dm = resources.displayMetrics
        val screen = Rect(0, 0, dm.widthPixels, dm.heightPixels + dp(80))
        val out = ArrayList<Item>()
        val seen = HashSet<String>()
        var visited = 0
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        roots.forEach { stack.push(it) }
        while (stack.isNotEmpty() && visited < 2500 && out.size < 180) {
            val n = stack.pop()
            visited++
            if (!n.isVisibleToUser || n.isEditable || n.isPassword) continue
            val t = n.text?.toString()?.trim()
            if (t != null && t.length >= 2 && t.any { it.isLetter() }) {
                val r = Rect()
                n.getBoundsInScreen(r)
                if (r.width() > dp(6) && r.height() > dp(6) && r.intersect(screen)) {
                    val key = "$t|${r.left},${r.top},${r.right},${r.bottom}"
                    if (seen.add(key)) out.add(Item(t, r))
                }
            }
            for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { stack.push(it) }
        }
        items = out
        for (it in out) if (!cache.containsKey(it.text) && it.text !in pending) request(it.text)
        render()
    }

    // ---------- translate ----------

    private fun request(text: String) {
        val id = langId ?: return
        pending.add(text)
        val gen = generation
        id.identifyLanguage(text)
            .addOnSuccessListener { code ->
                if (gen != generation) return@addOnSuccessListener
                var src: String? = code
                if (code == "und") src = if (text.all { it.code < 128 }) TranslateLanguage.ENGLISH else null
                val lang = src?.let { TranslateLanguage.fromLanguageTag(it) }
                if (lang == null || lang == target) { done(text, null); return@addOnSuccessListener }
                translate(lang, text)
            }
            .addOnFailureListener { if (gen == generation) pending.remove(text) }
    }

    private fun translate(src: String, text: String) {
        val key = "$src>$target"
        val tr = translators.getOrPut(key) {
            Translation.getClient(
                TranslatorOptions.Builder().setSourceLanguage(src).setTargetLanguage(target).build()
            )
        }
        if (key in ready) { run(tr, text); return }
        val list = waiting[key]
        if (list != null) { list.add(text); return }
        waiting[key] = mutableListOf(text)
        val gen = generation
        Toast.makeText(this, "Đang tải gói dịch ${src.uppercase()} → ${target.uppercase()} (lần đầu)…", Toast.LENGTH_SHORT).show()
        tr.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                if (gen != generation) return@addOnSuccessListener
                ready.add(key)
                waiting.remove(key)?.forEach { run(tr, it) }
            }
            .addOnFailureListener {
                if (gen != generation) return@addOnFailureListener
                waiting.remove(key)?.forEach { t -> pending.remove(t) }
                Toast.makeText(this, "Không tải được gói dịch. Kiểm tra mạng.", Toast.LENGTH_SHORT).show()
            }
    }

    private fun run(tr: Translator, text: String) {
        val gen = generation
        tr.translate(text)
            .addOnSuccessListener { if (gen == generation) done(text, it) }
            .addOnFailureListener { if (gen == generation) pending.remove(text) }
    }

    private fun done(text: String, result: String?) {
        pending.remove(text)
        cache[text] = result
        main.removeCallbacks(renderRunnable)
        main.postDelayed(renderRunnable, 40)
    }

    private fun resetTranslation() {
        generation++
        cache.clear(); pending.clear(); ready.clear(); waiting.clear()
        translators.values.forEach { it.close() }
        translators.clear()
        overlay?.removeAllViews()
    }

    // ---------- draw ----------

    private fun render() {
        val ov = overlay ?: return
        ov.removeAllViews()
        if (!enabled) return
        val loc = IntArray(2)
        ov.getLocationOnScreen(loc)
        val minPx = 7f * resources.displayMetrics.scaledDensity
        val capPx = 26f * resources.displayMetrics.density
        for (item in items) {
            val tr = cache[item.text] ?: continue
            if (tr.isBlank() || tr.equals(item.text, ignoreCase = true)) continue
            val w = item.rect.width(); val h = item.rect.height()
            val tv = TextView(this).apply {
                text = tr
                setTextColor(Color.parseColor("#11161D"))
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPadding(dp(2), 0, dp(2), 0)
                includeFontPadding = false
                background = GradientDrawable().apply {
                    cornerRadius = dp(3).toFloat()
                    setColor(Color.parseColor("#F7FFFDF2"))
                }
                val maxPx = max(minPx + 1f, min(capPx, h * 0.78f))
                setAutoSizeTextTypeUniformWithConfiguration(
                    minPx.toInt(), maxPx.toInt(), 1, TypedValue.COMPLEX_UNIT_PX
                )
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val lp = FrameLayout.LayoutParams(w, h).apply {
                leftMargin = item.rect.left - loc[0]
                topMargin = item.rect.top - loc[1]
            }
            ov.addView(tv, lp)
        }
        ov.alpha = 1f
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        try { prefs.unregisterOnSharedPreferenceChangeListener(prefListener) } catch (_: Exception) {}
        overlay?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        bubble?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        translators.values.forEach { it.close() }
        langId?.close()
        super.onDestroy()
    }
}
