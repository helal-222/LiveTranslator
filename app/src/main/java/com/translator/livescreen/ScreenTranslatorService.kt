package com.translator.livescreen

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.TextViewCompat
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentifier
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors

class ScreenTranslatorService : AccessibilityService() {

    private var windowManager: WindowManager? = null
    private var floatingButton: TextView? = null
    private var overlayContainer: FrameLayout? = null
    private var isTranslating = false
    private var isDownloadingModel = false
    private var translationGeneration = 0

    private val handler = Handler(Looper.getMainLooper())
    private var translateRunnable: Runnable? = null
    private val networkExecutor = Executors.newFixedThreadPool(4)

    private val languageIdentifier: LanguageIdentifier by lazy {
        LanguageIdentification.getClient()
    }
    private val translators = mutableMapOf<String, Translator>()
    private val translationCache = LruCache<String, String>(500)
    private val arabicRegex = Regex("[\\u0600-\\u06FF]")

    private val overlayWindowType: Int
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE

    override fun onServiceConnected() {
        super.onServiceConnected()
        try {
            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            if (Settings.canDrawOverlays(this)) {
                setupOverlayContainer()
                setupFloatingButton()
            }
        } catch (e: Exception) {
            Toast.makeText(this, "خطأ في تشغيل الزر العائم: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
        }
    }

    private fun setupOverlayContainer() {
        val wm = windowManager ?: return
        overlayContainer = FrameLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
        }
        wm.addView(overlayContainer, params)
    }

    private fun setupFloatingButton() {
        val wm = windowManager ?: return
        val btn = TextView(this).apply {
            text = "ترجمة"
            textSize = 14f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#CC1E88E5"))
            setPadding(28, 18, 28, 18)
            elevation = 12f
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = 40
            y = 300
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isClick = true

        btn.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isClick = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (kotlin.math.abs(dx) > 10 || kotlin.math.abs(dy) > 10) {
                        isClick = false
                        params.x = initialX + dx
                        params.y = initialY + dy
                        wm.updateViewLayout(btn, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (isClick) {
                        toggleTranslation()
                    }
                    true
                }
                else -> false
            }
        }

        floatingButton = btn
        wm.addView(btn, params)
    }

    private fun toggleTranslation() {
        isTranslating = !isTranslating
        translationGeneration++
        floatingButton?.apply {
            if (isTranslating) {
                text = "إيقاف"
                setBackgroundColor(Color.parseColor("#CCE53935"))
                scheduleTranslate()
            } else {
                text = "ترجمة"
                setBackgroundColor(Color.parseColor("#CC1E88E5"))
                overlayContainer?.removeAllViews()
            }
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!isTranslating || event == null) return
        if (event.packageName == packageName) return
        scheduleTranslate()
    }

    private fun scheduleTranslate() {
        translateRunnable?.let { handler.removeCallbacks(it) }
        val task = Runnable { performLiveTranslation() }
        translateRunnable = task
        handler.postDelayed(task, 250)
    }

    private fun performLiveTranslation() {
        if (!isTranslating) return
        try {
            val root = rootInActiveWindow ?: return
            val nodes = mutableListOf<Pair<String, Rect>>()
            collectTextNodes(root, nodes)

            if (nodes.isEmpty()) return

            translationGeneration++
            val currentGen = translationGeneration

            overlayContainer?.removeAllViews()
            val seen = mutableSetOf<String>()

            for ((originalText, bounds) in nodes.take(45)) {
                val key = "${bounds.left},${bounds.top},${bounds.width()},${bounds.height()}"
                if (!seen.add(key)) continue

                val cached = translationCache.get(originalText)
                if (cached != null) {
                    if (isValidArabicTranslation(originalText, cached)) {
                        addOverlayLabel(originalText, cached, bounds)
                    }
                } else {
                    translateHybrid(originalText, bounds, currentGen)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun collectTextNodes(node: AccessibilityNodeInfo, out: MutableList<Pair<String, Rect>>) {
        try {
            val className = node.className?.toString() ?: ""
            val isIgnoredClass = className.contains("ImageView", ignoreCase = true) ||
                className.contains("ImageButton", ignoreCase = true) ||
                className.contains("Icon", ignoreCase = true) ||
                className.contains("EditText", ignoreCase = true)

            if (!isIgnoredClass) {
                val rawText = node.text?.toString()?.trim()
                if (rawText != null && isTranslatableText(rawText)) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (rect.width() > 12 && rect.height() > 10 && rect.bottom > 0 && rect.right > 0) {
                        out.add(rawText to rect)
                    }
                }
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collectTextNodes(child, out)
            }
        } catch (_: Exception) {
        }
    }

    private fun isTranslatableText(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length < 2) return false
        if (arabicRegex.containsMatchIn(trimmed)) return false

        // يجب أن يوجد حرفان متتاليان على الأقل (يمنع ترجمة النقاط والرموز والأرقام المنفردة)
        if (!Regex("[A-Za-z\\u00C0-\\u024F\\u0400-\\u04FF]{2,}").containsMatchIn(trimmed)) {
            return false
        }

        // استبعاد الروابط والمسارات
        if (trimmed.contains("://") || trimmed.startsWith("www.", ignoreCase = true)) return false
        if (!trimmed.contains(" ") && (
                trimmed.contains("/") ||
                    trimmed.contains(".com", ignoreCase = true) ||
                    trimmed.contains(".org", ignoreCase = true) ||
                    trimmed.contains(".net", ignoreCase = true) ||
                    trimmed.contains("@")
                )
        ) return false

        // استبعاد أسماء الملفات مثل build.yml
        if (Regex("\\.(yml|yaml|kt|java|xml|gradle|kts|md|txt|zip|apk|json|so|png|jpg)$", RegexOption.IGNORE_CASE)
                .containsMatchIn(trimmed)
        ) return false

        // استبعاد المعرفات والأرقام مثل helal-222 أو ad21ce6
        if (!trimmed.contains(" ")) {
            if (trimmed.any { it.isDigit() } &&
                (trimmed.contains("-") || trimmed.contains("_") || trimmed.contains("."))
            ) {
                return false
            }
            if (Regex("^[0-9a-f]{6,}$", RegexOption.IGNORE_CASE).matches(trimmed)) {
                return false
            }
            if (Regex("^[a-z]+[A-Z][A-Za-z0-9]*$").matches(trimmed)) {
                return false
            }
            if (Regex("^[A-Z]{2,4}$").matches(trimmed)) {
                return false
            }
        }

        // تنظيف الرموز ومسافات والتأكد من بقاء حرفين على الأقل
        val cleaned = trimmed.replace(Regex("[\\s\\p{Punct}\\p{S}\\d]+"), "")
        if (cleaned.length < 2) return false

        return true
    }

    private fun isValidArabicTranslation(original: String, translated: String): Boolean {
        val t = translated.trim()
        if (t.isEmpty()) return false
        if (t.equals(original.trim(), ignoreCase = true)) return false
        if (!arabicRegex.containsMatchIn(t)) return false
        return true
    }

    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    private fun translateHybrid(text: String, bounds: Rect, gen: Int) {
        if (!isNetworkAvailable()) {
            identifyAndTranslateOffline(text, bounds, gen)
            return
        }

        networkExecutor.execute {
            try {
                val encoded = URLEncoder.encode(text, "UTF-8")
                val url = URL("https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=ar&dt=t&q=$encoded")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                    connectTimeout = 2000
                    readTimeout = 2000
                }

                if (conn.responseCode == 200) {
                    val response = conn.inputStream.bufferedReader().use { it.readText() }
                    val jsonArray = JSONArray(response).getJSONArray(0)
                    val sb = StringBuilder()
                    for (i in 0 until jsonArray.length()) {
                        sb.append(jsonArray.getJSONArray(i).getString(0))
                    }
                    val translated = sb.toString().trim()
                    if (translated.isNotEmpty()) {
                        handler.post {
                            if (isTranslating && gen == translationGeneration) {
                                translationCache.put(text, translated)
                                if (isValidArabicTranslation(text, translated)) {
                                    addOverlayLabel(text, translated, bounds)
                                }
                            }
                        }
                        return@execute
                    }
                }
            } catch (_: Exception) {
            }
            handler.post {
                if (isTranslating && gen == translationGeneration) {
                    identifyAndTranslateOffline(text, bounds, gen)
                }
            }
        }
    }

    private fun identifyAndTranslateOffline(text: String, bounds: Rect, gen: Int) {
        try {
            languageIdentifier.identifyPossibleLanguages(text)
                .addOnSuccessListener { languages ->
                    if (!isTranslating || gen != translationGeneration) return@addOnSuccessListener
                    val top = languages.firstOrNull()
                    val finalCode = if (top != null && top.confidence >= 0.75f && top.languageTag != "und") {
                        top.languageTag
                    } else {
                        "en"
                    }
                    val sourceLang = TranslateLanguage.fromLanguageTag(finalCode) ?: return@addOnSuccessListener
                    if (sourceLang == TranslateLanguage.ARABIC) return@addOnSuccessListener

                    val translator = translators.getOrPut(sourceLang) {
                        val options = TranslatorOptions.Builder()
                            .setSourceLanguage(sourceLang)
                            .setTargetLanguage(TranslateLanguage.ARABIC)
                            .build()
                        Translation.getClient(options)
                    }

                    if (!isDownloadingModel) {
                        isDownloadingModel = true
                        Toast.makeText(this, "جاري تجهيز قاموس اللغة للعمل بدون إنترنت...", Toast.LENGTH_SHORT).show()
                    }

                    val conditions = DownloadConditions.Builder().build()
                    translator.downloadModelIfNeeded(conditions)
                        .addOnSuccessListener {
                            translator.translate(text)
                                .addOnSuccessListener { translated ->
                                    if (isTranslating && gen == translationGeneration) {
                                        translationCache.put(text, translated)
                                        if (isValidArabicTranslation(text, translated)) {
                                            addOverlayLabel(text, translated, bounds)
                                        }
                                    }
                                }
                        }
                }
        } catch (_: Exception) {
        }
    }

    private fun addOverlayLabel(originalText: String, arabicText: String, bounds: Rect) {
        val container = overlayContainer ?: return
        val loc = IntArray(2)
        container.getLocationOnScreen(loc)

        val density = resources.displayMetrics.density
        val screenWidth = resources.displayMetrics.widthPixels
        val heightDp = bounds.height() / density
        val widthDp = bounds.width() / density

        // تمييز أيقونة التطبيق مع اسمها في الشاشة الرئيسية
        val isIconWithLabel = heightDp in 48f..130f &&
            widthDp <= 140f &&
            heightDp >= widthDp * 0.85f

        // تمييز النصوص الممتدة بعرض الشاشة (مثل القوائم أو الفقرات)
        val isWideRow = !isIconWithLabel && bounds.width() >= screenWidth * 0.55f && heightDp <= 32f

        val coverWidth = when {
            isIconWithLabel -> bounds.width()
            isWideRow -> {
                val paint = Paint().apply {
                    textSize = (heightDp * 0.58f * density).coerceIn(10f * density, 18f * density)
                    typeface = Typeface.DEFAULT_BOLD
                }
                val measured = paint.measureText(originalText).toInt() + (16 * density).toInt()
                measured.coerceIn((36 * density).toInt(), bounds.width())
            }
            else -> bounds.width()
        }

        val stripHeight = if (isIconWithLabel) {
            (18 * density).toInt().coerceAtMost(bounds.height())
        } else {
            bounds.height().coerceAtLeast((18 * density).toInt())
        }

        val rawTop = if (isIconWithLabel) {
            (bounds.bottom - stripHeight - (2 * density).toInt()).coerceAtLeast(bounds.top)
        } else {
            bounds.top
        }

        val marginLeft = (bounds.left - loc[0]).coerceAtLeast(0)
        val marginTop = (rawTop - loc[1]).coerceAtLeast(0)
        val maxAvailableWidth = (screenWidth - marginLeft - (6 * density).toInt()).coerceAtLeast(coverWidth)

        val label = TextView(this).apply {
            text = arabicText
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = if (isIconWithLabel) {
                Gravity.CENTER_VERTICAL or Gravity.CENTER_HORIZONTAL
            } else {
                Gravity.CENTER_VERTICAL or Gravity.LEFT
            }
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#FF000000"))
            setPadding((6 * density).toInt(), 2, (6 * density).toInt(), 2)
            maxLines = if (isIconWithLabel) 1 else 3
            ellipsize = TextUtils.TruncateAt.END
            minWidth = coverWidth
            minHeight = stripHeight
            maxWidth = if (isIconWithLabel) {
                (bounds.width() + (20 * density).toInt()).coerceAtMost(maxAvailableWidth)
            } else {
                maxAvailableWidth
            }
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this,
                9,
                13,
                1,
                TypedValue.COMPLEX_UNIT_SP
            )
        }

        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            if (isIconWithLabel) stripHeight else FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.LEFT
        ).apply {
            this.leftMargin = marginLeft
            this.topMargin = marginTop
        }
        container.addView(label, params)
    }

    override fun onInterrupt() {
        isTranslating = false
        translationGeneration++
        overlayContainer?.removeAllViews()
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            floatingButton?.let { windowManager?.removeView(it) }
            overlayContainer?.let { windowManager?.removeView(it) }
            translators.values.forEach { it.close() }
            networkExecutor.shutdownNow()
        } catch (_: Exception) {
        }
    }
}
