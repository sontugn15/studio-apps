package com.studioapp.screentranslator

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Display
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
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Reads the text the foreground app shows, translates it on device with ML Kit
 * and draws each translation exactly over the original lines, in the app's own
 * background and text colours (sampled from a screenshot on Android 11+), like
 * Google's in-place translation. Touches pass through. While the user scrolls
 * the overlay is hidden; when the scroll settles the screen is read again.
 */
class ScreenTranslateService : AccessibilityService() {

    /**
     * @param box tight bounds of the glyphs (from per-character locations when the app reports them)
     * @param area the view's bounds; a longer translation may spill into it
     * @param textPx estimated original text size
     */
    private data class Item(
        val text: String, val box: Rect, val area: Rect,
        val lines: Int, val textPx: Float, val centered: Boolean
    ) {
        val key get() = "$text|${box.left},${box.top},${box.right},${box.bottom}"
    }

    private data class Colors(val bg: Int, val fg: Int)

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager
    private lateinit var prefs: SharedPreferences
    private var overlay: FrameLayout? = null
    private var bubble: TextView? = null

    private var enabled = true
    private var target = "vi"
    private var items: List<Item> = emptyList()
    // drawn labels by item key; updated in place so nothing blinks between refreshes
    private val labels = HashMap<String, TextView>()

    // Text found by OCR in images and custom-drawn views (Android 11+, from the screenshot).
    private var ocrItems: List<Item> = emptyList()
    private var ocrOn = true
    private var ocrDirty = true
    private var lastOcrAt = 0L
    private var ocrUrgent = true // after a scroll or a new screen; plain content changes re-read at most every 3 s
    private var recognizer: TextRecognizer? = null
    private var recognizerJa: TextRecognizer? = null
    // set when the current screen shows kana: Han-only strings are then Japanese, and OCR uses the Japanese model
    private var japaneseScreen = false

    // Online engine (Google Translate). One worker so requests go out one batch at a time.
    private var engine = "google"
    private val net = Executors.newSingleThreadExecutor()
    private val outbox = LinkedHashMap<String, MutableList<String>>() // source language -> texts
    private val flushRunnable = Runnable { flushOnline() }
    private val ocrRetry = Runnable { if (wantOcr()) capture() }

    // text -> translation (null = keep original: already in target language / unknown)
    private val cache = lru<String?>(4000)
    private val colors = lru<Colors>(800)
    private val pending = HashSet<String>()
    private val translators = HashMap<String, Translator>()
    private val ready = HashSet<String>()
    private val waiting = HashMap<String, MutableList<String>>()
    private var langId: LanguageIdentifier? = null
    private var generation = 0

    private var firstPendingAt = 0L
    private var lastShotAt = 0L
    private var shooting = false
    private var shotFailed = false // fall back to plain labels if screenshots are refused
    private val refreshRunnable = Runnable { firstPendingAt = 0L; refresh() }
    private val renderRunnable = Runnable { render() }

    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { p, key ->
        when (key) {
            Prefs.TARGET -> {
                val t = Prefs.target(p)
                if (t != target) { target = t; resetTranslation(); updateBubble(); scheduleRefresh(0) }
            }
            Prefs.ENGINE -> {
                val e = p.getString(Prefs.ENGINE, "google") ?: "google"
                if (e != engine) { engine = e; resetTranslation(); scheduleRefresh(0) }
            }
            Prefs.OCR -> {
                ocrOn = p.getBoolean(Prefs.OCR, true)
                if (!ocrOn) ocrItems = emptyList() else ocrDirty = true
                scheduleRefresh(0)
            }
            Prefs.ENABLED -> {
                val e = p.getBoolean(Prefs.ENABLED, true)
                if (e != enabled) { enabled = e; applyEnabled() }
            }
        }
    }

    private fun <V> lru(maxSize: Int) = object : LinkedHashMap<String, V>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?) = size > maxSize
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onServiceConnected() {
        super.onServiceConnected()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        prefs = Prefs.get(this)
        target = Prefs.target(prefs)
        enabled = prefs.getBoolean(Prefs.ENABLED, true)
        ocrOn = prefs.getBoolean(Prefs.OCR, true)
        engine = prefs.getString(Prefs.ENGINE, "google") ?: "google"
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            recognizerJa = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        }
        langId = LanguageIdentification.getClient(
            LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.4f).build()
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
        try { wm.addView(tv, lp); bubble = tv } catch (e: Exception) { bubble = null }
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
        if (enabled) { ocrDirty = true; scheduleRefresh(0) } else { main.removeCallbacks(refreshRunnable); clearLabels() }
    }

    // ---------- events ----------

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !enabled) return
        if (event.packageName?.toString() == packageName) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                onScrolled(event)
                firstPendingAt = 0L
                scheduleRefresh(200)
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                clearLabels()
                colors.clear()
                ocrItems = emptyList(); ocrDirty = true; ocrUrgent = true
                scheduleRefresh(350)
            }
            else -> { ocrDirty = true; scheduleRefresh(300) }
        }
    }

    override fun onInterrupt() {}

    /**
     * Only labels inside the view that scrolled react: they follow the scroll when
     * the app reports how far it moved, otherwise they hide until the next refresh.
     * Everything else on screen stays put (auto-scrolling banners no longer blink the page).
     */
    private fun onScrolled(e: AccessibilityEvent) {
        ocrDirty = true; ocrUrgent = true
        val area = Rect()
        val src = e.source
        if (src != null) src.getBoundsInScreen(area) else area.set(0, 0, Int.MAX_VALUE, Int.MAX_VALUE)
        // OCR text inside the scrolled view has moved: drop it, it is read again once the scroll settles.
        ocrItems = ocrItems.filter { !Rect.intersects(it.box, area) }
        if (labels.isEmpty()) return
        var dx = 0; var dy = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            dx = e.scrollDeltaX.takeIf { it != -1 } ?: 0
            dy = e.scrollDeltaY.takeIf { it != -1 } ?: 0
        }
        for (tv in labels.values) {
            val r = tv.tag as? Rect ?: continue
            if (!Rect.intersects(r, area)) continue
            if (dx != 0 || dy != 0) {
                tv.translationX -= dx; tv.translationY -= dy
                val moved = Rect(r).apply { offset(tv.translationX.toInt(), tv.translationY.toInt()) }
                tv.visibility = if (area.contains(moved)) View.VISIBLE else View.INVISIBLE
            } else tv.visibility = View.INVISIBLE
        }
    }

    private fun clearLabels() {
        overlay?.removeAllViews()
        labels.clear()
    }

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
        while (stack.isNotEmpty() && visited < 8000 && out.size < 260) {
            val n = stack.pop()
            visited++
            if (!n.isVisibleToUser || n.isEditable || n.isPassword) continue
            // Many shopping apps (Taobao, Shopee…) draw text in custom views and only expose it as contentDescription.
            val t = (n.text ?: if (n.childCount == 0 && n.className?.contains("Image") != true) n.contentDescription else null)
                ?.toString()?.trim()
            if (t != null && t.length >= 2 && t.any { it.isLetter() }) {
                val area = Rect()
                n.getBoundsInScreen(area)
                if (area.width() > dp(6) && area.height() > dp(6) && Rect.intersects(area, screen)) {
                    val item = measure(n, t, area, screen)
                    if (item != null && seen.add(item.key)) out.add(item)
                }
            }
            for (i in n.childCount - 1 downTo 0) n.getChild(i)?.let { stack.push(it) }
        }
        items = out
        japaneseScreen = out.count { t -> t.text.any { it in '\u3040'..'\u30FF' } } >= 2
        for (it in out + ocrItems) if (!cache.containsKey(it.text) && it.text !in pending) request(it.text)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && (out.any { colors[it.text] == null } || wantOcr())) capture()
        else render()
    }

    /** Tight glyph bounds, line count and text size from per-character locations. */
    @Suppress("DEPRECATION")
    private fun measure(n: AccessibilityNodeInfo, t: String, area: Rect, screen: Rect): Item? {
        val raw = n.text?.toString() ?: return fallbackItem(t, area, screen)
        var chars: List<RectF> = emptyList()
        if (n.availableExtraData.contains(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY)) {
            val args = Bundle().apply {
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_START_INDEX, 0)
                putInt(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_ARG_LENGTH, min(raw.length, 800))
            }
            try {
                if (n.refreshWithExtraData(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY, args)) {
                    val arr = n.extras.getParcelableArray(AccessibilityNodeInfo.EXTRA_DATA_TEXT_CHARACTER_LOCATION_KEY)
                    if (arr != null) {
                        chars = arr.indices.mapNotNull { i ->
                            val r = arr[i] as? RectF
                            if (r != null && i < raw.length && !raw[i].isWhitespace() && r.width() > 0 && r.height() > 0) r else null
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        if (chars.isEmpty()) {
            val box = Rect(area); if (!box.intersect(screen)) return null
            val px = min(area.height() * 0.62f, 18f * resources.displayMetrics.scaledDensity)
            return Item(t, box, box, max(1, (area.height() / (px * 1.35f)).toInt()), px, false)
        }
        val u = RectF(chars[0]); chars.forEach { u.union(it) }
        val box = Rect(u.left.toInt(), u.top.toInt(), kotlin.math.ceil(u.right).toInt(), kotlin.math.ceil(u.bottom).toInt())
        if (!box.intersect(screen) || box.width() < 2) return null
        // lines: group characters by their top edge
        val heights = chars.map { it.height() }.sorted()
        val lineH = heights[heights.size / 2]
        var lines = 0; var lastTop = -1e9f
        for (c in chars.sortedBy { it.top }) if (c.top > lastTop + lineH * 0.5f) { lines++; lastTop = c.top }
        val leftGap = box.left - area.left; val rightGap = area.right - box.right
        val centered = lines == 1 && leftGap > dp(6) && abs(leftGap - rightGap) < dp(6)
        return Item(t, box, area, max(1, lines), lineH / 1.2f, centered)
    }

    // ---------- colours ----------

    /** Shown labels that would hide the original pixels we want to sample. */
    private fun covered(box: Rect): Boolean = labels.values.any { tv ->
        val r = tv.tag as? Rect
        tv.visibility == View.VISIBLE && r != null &&
            Rect.intersects(Rect(r).apply { offset(tv.translationX.toInt(), tv.translationY.toInt()) }, box)
    }

    /** Screenshot to read the app's colours. The overlay is never hidden for it, so nothing blinks. */
    private fun capture() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) { render(); return }
        if (shooting) return
        val now = SystemClock.uptimeMillis()
        if (now - lastShotAt < 360) {
            render()
            main.postDelayed({ if (items.any { colors[it.text] == null } || wantOcr()) capture() }, 380 - (now - lastShotAt))
            return
        }
        val todo = items.filter { colors[it.text] == null && !covered(it.box) }
        val gap = if (ocrUrgent) 1100L else 3000L
        val doOcr = wantOcr() && now - lastOcrAt > gap
        if (todo.isEmpty() && !doOcr) {
            render()
            if (wantOcr()) { main.removeCallbacks(ocrRetry); main.postDelayed(ocrRetry, max(50L, gap + 50 - (now - lastOcrAt))) }
            return
        }
        shooting = true
        lastShotAt = now
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    shooting = false
                    try {
                        val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                        val bmp = hw?.copy(Bitmap.Config.ARGB_8888, false)
                        result.hardwareBuffer.close()
                        if (bmp != null) {
                            for (it in todo) if (colors[it.text] == null) colors[it.text] = sample(bmp, it.box)
                            if (doOcr) runOcr(bmp) else bmp.recycle()
                        }
                    } catch (_: Exception) {}
                    render()
                }
                override fun onFailure(errorCode: Int) { shooting = false; shotFailed = true; render() }
            })
        } catch (_: Exception) { shooting = false; render() }
    }

    private fun wantOcr() = ocrOn && ocrDirty && recognizer != null && enabled

    private fun visibleLabelRects(): List<Rect> = labels.values.mapNotNull { tv ->
        val r = tv.tag as? Rect
        if (tv.visibility == View.VISIBLE && r != null) Rect(r).apply { offset(tv.translationX.toInt(), tv.translationY.toInt()) } else null
    }

    private fun overlap(a: Rect, b: Rect): Float {
        val i = Rect()
        if (!i.setIntersect(a, b)) return 0f
        return i.width().toFloat() * i.height() / max(1f, a.width().toFloat() * a.height())
    }

    /** Find text the accessibility tree does not expose (pictures, custom drawing) and add it as items. */
    private fun runOcr(bmp: Bitmap) {
        val rec = (if (japaneseScreen) recognizerJa else null) ?: recognizer ?: run { bmp.recycle(); return }
        ocrDirty = false; ocrUrgent = false
        lastOcrAt = SystemClock.uptimeMillis()
        val shown = visibleLabelRects()
        val gen = generation
        rec.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { result ->
                if (gen == generation && enabled && ocrOn) useOcr(result, bmp, shown)
                bmp.recycle()
                render()
            }
            .addOnFailureListener { bmp.recycle() }
    }

    private fun useOcr(result: Text, bmp: Bitmap, shown: List<Rect>) {
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBar = if (resId > 0) resources.getDimensionPixelSize(resId) else dp(24)
        val bubbleRect = Rect().also { r ->
            bubble?.let { b -> val l = IntArray(2); b.getLocationOnScreen(l); r.set(l[0], l[1], l[0] + b.width, l[1] + b.height) }
        }
        // keep earlier OCR text whose translation is on screen (OCR can't see under our own labels)
        val keep = ocrItems.filter { labels[it.key]?.visibility == View.VISIBLE }
        val found = ArrayList<Item>()
        for (block in result.textBlocks) {
            val box = block.boundingBox ?: continue
            if (box.top < statusBar || box.width() < dp(8) || box.height() < dp(6)) continue
            val lines = block.lines
            if (lines.isEmpty()) continue
            val joined = if (cjk(block.text) != null) lines.joinToString("") { it.text } else lines.joinToString(" ") { it.text }
            val t = joined.trim()
            if (t.length < 2 || !t.any { it.isLetter() }) continue
            if (Rect.intersects(box, bubbleRect)) continue
            if (shown.any { overlap(box, it) > 0.25f }) continue           // our own translation
            if (items.any { overlap(box, it.box) > 0.4f }) continue       // already read as real text
            if (keep.any { Rect.intersects(it.box, box) }) continue
            val heights = lines.mapNotNull { it.boundingBox?.height() }.sorted()
            val lineH = if (heights.isEmpty()) box.height().toFloat() / lines.size else heights[heights.size / 2].toFloat()
            if (colors[t] == null) colors[t] = sample(bmp, box)
            found.add(Item(t, Rect(box), Rect(box), lines.size, lineH * 0.82f, false))
        }
        ocrItems = keep + found
        for (it in found) if (!cache.containsKey(it.text) && it.text !in pending) request(it.text)
    }

    /** Background = most common colour around the glyph box; text = the interior colour furthest from it. */
    private fun sample(bmp: Bitmap, box: Rect): Colors {
        val pad = dp(2)
        val r = Rect(box.left - pad, box.top - pad, box.right + pad, box.bottom + pad)
        if (!r.intersect(0, 0, bmp.width - 1, bmp.height - 1)) return Colors(Color.WHITE, Color.BLACK)
        val buckets = HashMap<Int, IntArray>() // key -> [count, rSum, gSum, bSum]
        fun add(c: Int) {
            val k = ((Color.red(c) shr 4) shl 8) or ((Color.green(c) shr 4) shl 4) or (Color.blue(c) shr 4)
            val a = buckets.getOrPut(k) { IntArray(4) }
            a[0]++; a[1] += Color.red(c); a[2] += Color.green(c); a[3] += Color.blue(c)
        }
        val stepX = max(1, r.width() / 40); val stepY = max(1, r.height() / 12)
        var x = r.left
        while (x <= r.right) { add(bmp.getPixel(x, r.top)); add(bmp.getPixel(x, r.bottom)); x += stepX }
        var y = r.top
        while (y <= r.bottom) { add(bmp.getPixel(r.left, y)); add(bmp.getPixel(r.right, y)); y += stepY }
        val best = buckets.values.maxByOrNull { it[0] } ?: return Colors(Color.WHITE, Color.BLACK)
        val bg = Color.rgb(best[1] / best[0], best[2] / best[0], best[3] / best[0])

        var maxD = 0; val inner = ArrayList<Int>()
        val ix = max(1, box.width() / 60); val iy = max(1, box.height() / 16)
        y = max(box.top, 0)
        while (y < min(box.bottom, bmp.height)) {
            x = max(box.left, 0)
            while (x < min(box.right, bmp.width)) { inner.add(bmp.getPixel(x, y)); x += ix }
            y += iy
        }
        fun dist(c: Int) = abs(Color.red(c) - Color.red(bg)) + abs(Color.green(c) - Color.green(bg)) + abs(Color.blue(c) - Color.blue(bg))
        inner.forEach { maxD = max(maxD, dist(it)) }
        val fg = if (maxD < 90) {
            if (lum(bg) > 0.5) Color.rgb(17, 22, 29) else Color.WHITE
        } else {
            val strong = inner.filter { dist(it) >= maxD * 0.7 }
            Color.rgb(strong.sumOf { Color.red(it) } / strong.size, strong.sumOf { Color.green(it) } / strong.size, strong.sumOf { Color.blue(it) } / strong.size)
        }
        return Colors(bg, fg)
    }

    private fun lum(c: Int) = (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)) / 255.0

    // ---------- translate ----------

    private fun fallbackItem(t: String, area: Rect, screen: Rect): Item? {
        val box = Rect(area); if (!box.intersect(screen)) return null
        val px = min(area.height() * 0.62f, 18f * resources.displayMetrics.scaledDensity)
        return Item(t, box, box, max(1, (area.height() / (px * 1.35f)).toInt()), px, false)
    }

    /**
     * Chinese, Japanese and Korean are decided by their script: ML Kit's language ID
     * often calls short all-Han strings (店铺优惠后, 纯手工, 玻璃) Japanese, and the
     * Japanese model then returns them unchanged.
     */
    private fun cjk(t: String): String? = when {
        t.any { it in '\u3040'..'\u30FF' } -> TranslateLanguage.JAPANESE
        t.any { it in '\uAC00'..'\uD7AF' || it in '\u1100'..'\u11FF' } -> TranslateLanguage.KOREAN
        t.any { it in '\u4E00'..'\u9FFF' || it in '\u3400'..'\u4DBF' || it in '\uF900'..'\uFAFF' } ->
            if (japaneseScreen) TranslateLanguage.JAPANESE else TranslateLanguage.CHINESE
        else -> null
    }

    /** Script fallback when language ID is unsure on short strings. */
    private fun guessScript(t: String): String? = when {
        t.any { it in '぀'..'ヿ' } -> TranslateLanguage.JAPANESE
        t.any { it in '가'..'힯' } -> TranslateLanguage.KOREAN
        t.any { it in '一'..'鿿' || it in '㐀'..'䶿' } -> TranslateLanguage.CHINESE
        t.any { it in 'Ѐ'..'ӿ' } -> TranslateLanguage.RUSSIAN
        t.any { it in '฀'..'๿' } -> TranslateLanguage.THAI
        t.all { it.code < 128 } -> TranslateLanguage.ENGLISH
        else -> null
    }

    private fun request(text: String) {
        val id = langId ?: return
        pending.add(text)
        val gen = generation
        val byScript = cjk(text)
        if (byScript != null) {
            if (byScript == target) done(text, null) else route(byScript, text)
            return
        }
        id.identifyLanguage(text)
            .addOnSuccessListener { code ->
                if (gen != generation) return@addOnSuccessListener
                val lang = when {
                    code == "und" -> guessScript(text)
                    code.endsWith("-Latn") -> null // romanised Chinese/Japanese etc.
                    else -> TranslateLanguage.fromLanguageTag(code) ?: guessScript(text)
                }
                if (lang == target) { done(text, null); return@addOnSuccessListener }
                if (lang == null) {
                    // Unknown to ML Kit: Google can still detect it; offline has nothing to offer.
                    if (engine == "google") route("auto", text) else done(text, null)
                    return@addOnSuccessListener
                }
                route(lang, text)
            }
            .addOnFailureListener { if (gen == generation) pending.remove(text) }
    }

    /** Send to the chosen engine. Online failures fall back to the offline model. */
    private fun route(src: String, text: String) {
        if (engine != "google") { if (src == "auto") done(text, null) else translate(src, text); return }
        outbox.getOrPut(src) { mutableListOf() }.add(text)
        main.removeCallbacks(flushRunnable)
        main.postDelayed(flushRunnable, 60)
    }

    private fun flushOnline() {
        val gen = generation
        val tl = target
        val groups = outbox.entries.map { it.key to it.value.toList() }
        outbox.clear()
        for ((src, texts) in groups) {
            // batches of up to 40 strings / ~3500 characters, one line each
            var batch = ArrayList<String>(); var chars = 0
            val batches = ArrayList<List<String>>()
            for (t in texts) {
                if (batch.isNotEmpty() && (batch.size >= 40 || chars + t.length > 3500)) { batches.add(batch); batch = ArrayList(); chars = 0 }
                batch.add(t); chars += t.length + 1
            }
            if (batch.isNotEmpty()) batches.add(batch)
            for (b in batches) net.execute {
                val res = try { googleBatch(src, tl, b) } catch (_: Exception) { null }
                main.post {
                    if (gen != generation) return@post
                    for (t in b) {
                        val r = res?.get(t)
                        when {
                            r != null -> done(t, if (r.isBlank()) null else r)
                            src != "auto" -> translate(src, t) // offline fallback
                            else -> pending.remove(t)
                        }
                    }
                }
            }
        }
    }

    private fun gCode(c: String) = when (c) { "zh" -> "zh-CN"; "he" -> "iw"; else -> c }

    /** Google Translate web endpoint. Lines in, lines out; a batch that comes back misaligned is retried one by one. */
    private fun googleBatch(src: String, tl: String, texts: List<String>): Map<String, String> {
        val lines = texts.map { it.replace('\n', ' ').replace('\r', ' ') }
        val out = HashMap<String, String>()
        val joined = googleCall(src, tl, lines.joinToString("\n"))
        val parts = joined?.split('\n')?.map { it.trim() }
        if (parts != null && parts.size == lines.size) {
            texts.forEachIndexed { i, t -> out[t] = parts[i] }
        } else if (texts.size > 1) {
            texts.forEachIndexed { i, t -> googleCall(src, tl, lines[i])?.let { out[t] = it.trim() } }
        } else if (joined != null) out[texts[0]] = joined.trim()
        return out
    }

    private fun googleCall(src: String, tl: String, q: String): String? {
        val conn = URL("https://translate.googleapis.com/translate_a/single").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 6000; conn.readTimeout = 8000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded;charset=UTF-8")
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) ScreenTranslator")
            val body = "client=gtx&dt=t&sl=" + gCode(src) + "&tl=" + gCode(tl) + "&q=" + URLEncoder.encode(q, "UTF-8")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode != 200) return null
            val json = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val segs = JSONArray(json).optJSONArray(0) ?: return null
            val sb = StringBuilder()
            for (i in 0 until segs.length()) {
                val seg = segs.optJSONArray(i) ?: continue
                if (!seg.isNull(0)) sb.append(seg.optString(0))
            }
            return sb.toString()
        } finally { conn.disconnect() }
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
        Toast.makeText(this, "Đang chuẩn bị gói dịch ${src.uppercase()} → ${target.uppercase()}…", Toast.LENGTH_SHORT).show()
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
        cache.clear(); pending.clear(); ready.clear(); waiting.clear(); outbox.clear()
        translators.values.forEach { it.close() }
        translators.clear()
        clearLabels()
    }

    // ---------- draw ----------

    private fun render() {
        val ov = overlay ?: return
        if (!enabled) { clearLabels(); return }
        if (shooting) return // the capture callback renders
        val loc = IntArray(2)
        ov.getLocationOnScreen(loc)
        val sd = resources.displayMetrics.scaledDensity
        val wanted = HashSet<String>()
        for (item in items + ocrItems) {
            if (item.key in wanted) continue
            val tr = cache[item.text] ?: continue
            if (tr.isBlank() || tr.equals(item.text, ignoreCase = true)) continue
            val c = colors[item.text]
            // On Android 11+ wait for the real colours instead of flashing a white label first.
            if (c == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !shotFailed) continue
            wanted.add(item.key)
            val old = labels[item.key]
            if (old != null) {
                old.translationX = 0f; old.translationY = 0f
                old.visibility = View.VISIBLE
                if (old.text.toString() != tr) old.text = tr
                continue
            }
            val box = item.box
            // Single lines may run on to the end of their view, as a translation is often longer.
            val left: Int; val right: Int
            if (item.centered) { left = item.area.left; right = item.area.right }
            else { left = box.left; right = if (item.lines == 1) max(box.right, item.area.right) else box.right }
            val w = right - left
            val h = box.height()
            val maxPx = max(7f * sd, item.textPx)
            val minPx = max(6f * sd, item.textPx * 0.55f)
            val tv = TextView(this).apply {
                text = tr
                includeFontPadding = false
                setPadding(0, 0, 0, 0)
                gravity = (if (item.centered) Gravity.CENTER_HORIZONTAL else Gravity.START) or Gravity.CENTER_VERTICAL
                maxLines = item.lines
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(0f, 0.95f)
                if (c != null) {
                    setTextColor(c.fg)
                    background = GradientDrawable().apply { cornerRadius = dp(2).toFloat(); setColor(c.bg) }
                } else {
                    setTextColor(Color.rgb(17, 22, 29))
                    background = GradientDrawable().apply { cornerRadius = dp(2).toFloat(); setColor(Color.argb(225, 255, 255, 255)) }
                }
                setAutoSizeTextTypeUniformWithConfiguration(
                    minPx.toInt(), max(minPx.toInt() + 1, maxPx.toInt()), 1, TypedValue.COMPLEX_UNIT_PX
                )
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                tag = Rect(left, box.top, right, box.bottom)
            }
            val lp = FrameLayout.LayoutParams(w, h).apply {
                leftMargin = left - loc[0]
                topMargin = box.top - loc[1]
            }
            ov.addView(tv, lp)
            labels[item.key] = tv
        }
        val it = labels.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key !in wanted) { ov.removeView(e.value); it.remove() }
        }
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        try { prefs.unregisterOnSharedPreferenceChangeListener(prefListener) } catch (_: Exception) {}
        overlay?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        bubble?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        translators.values.forEach { it.close() }
        langId?.close()
        recognizer?.close()
        recognizerJa?.close()
        net.shutdownNow()
        super.onDestroy()
    }
}
