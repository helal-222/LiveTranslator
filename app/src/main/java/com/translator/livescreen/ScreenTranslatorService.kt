package com.translator.livescreen

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.LruCache
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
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

    private val handler = Handler(Looper.getMainLooper())
    private var translateRunnable: Runnable? = null
    private val networkExecutor = Executors.newFixedThreadPool(4)

    private val languageIdentifier: LanguageIdentifier by lazy {
        LanguageIdentification.getClient()
    }
    private val translators = mutableMapOf<String, Translator>()
    private val translationCache = LruCache<String, String>(500)
    private val arabicRegex = Regex("[\\u0600-\\u06FF]")

    override fun onServiceConnected() {
        super.onServiceConnected()
        try {
            windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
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
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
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
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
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

            overlayContainer?.removeAllViews()
            for ((originalText, bounds) in nodes.take(30)) {
                val cached = translationCache.get(originalText)
                if (cached != null) {
                    addOverlayLabel(cached, bounds)
                } else {
                    translateHybrid(originalText, bounds)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun collectTextNodes(node: AccessibilityNodeInfo, out: MutableList<Pair<String, Rect>>) {
        try {
            val rawText = node.text ?: node.contentDescription
            val text = rawText?.toString()?.trim()
            val hasLetters = text != null && text.any { it.isLetter() }
            val isUrlOrPath = text != null && !text.contains(" ") && (text.contains("/") || text.contains(".com"))
            if (hasLetters && text!!.length > 1 && !isUrlOrPath && !arabicRegex.containsMatchIn(text)) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 15 && rect.height() > 10 && rect.bottom > 0) {
                    out.add(text to rect)
                }
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                collectTextNodes(child, out)
            }
        } catch (_: Exception) {
        }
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

    private fun translateHybrid(text: String, bounds: Rect) {
        if (!isNetworkAvailable()) {
            identifyAndTranslateOffline(text, bounds)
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
                    if (translated.isNotEmpty() && isTranslating) {
                        handler.post {
                            if (isTranslating) {
                                translationCache.put(text, translated)
                                addOverlayLabel(translated, bounds)
                            }
                        }
                        return@execute
                    }
                }
            } catch (_: Exception) {
            }
            handler.post {
                if (isTranslating) {
                    identifyAndTranslateOffline(text, bounds)
                }
            }
        }
    }

    private fun identifyAndTranslateOffline(text: String, bounds: Rect) {
        try {
            languageIdentifier.identifyPossibleLanguages(text)
                .addOnSuccessListener { languages ->
                    if (!isTranslating) return@addOnSuccessListener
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
                                    if (isTranslating) {
                                        translationCache.put(text, translated)
                                        addOverlayLabel(translated, bounds)
                                    }
                                }
                        }
                }
        } catch (_: Exception) {
        }
    }

    private fun addOverlayLabel(arabicText: String, bounds: Rect) {
        val container = overlayContainer ?: return
        val loc = IntArray(2)
        container.getLocationOnScreen(loc)

        val isTallElement = bounds.height() > 110
        val rawTop = if (isTallElement) (bounds.bottom - 56) else bounds.top

        val label = TextView(this).apply {
            text = arabicText
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL or Gravity.LEFT
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#FF0A0C10"))
            setPadding(10, 3, 10, 3)
            maxWidth = (bounds.width() + 120).coerceAtLeast(240)
        }
        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.LEFT
        ).apply {
            leftMargin = (bounds.left - loc[0]).coerceAtLeast(0)
            topMargin = (rawTop - loc[1]).coerceAtLeast(0)
        }
        container.addView(label, params)
    }

    override fun onInterrupt() {
        isTranslating = false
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
