package com.translator.livescreen

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.LruCache
import android.view.Gravity
import android.view.MotionEvent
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

class ScreenTranslatorService : AccessibilityService() {

    private var windowManager: WindowManager? = null
    private var floatingButton: TextView? = null
    private var overlayContainer: FrameLayout? = null
    private var isTranslating = false
    private var isDownloadingModel = false

    private val handler = Handler(Looper.getMainLooper())
    private var translateRunnable: Runnable? = null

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
        overlayContainer = FrameLayout(this)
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
            gravity = Gravity.TOP or Gravity.START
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
                Toast.makeText(this@ScreenTranslatorService, "جاري فحص وترجمة الشاشة...", Toast.LENGTH_SHORT).show()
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
            val root = rootInActiveWindow
            if (root == null) {
                Toast.makeText(this, "تعذر الوصول لمحتوى هذه الشاشة", Toast.LENGTH_SHORT).show()
                return
            }

            val nodes = mutableListOf<Pair<String, Rect>>()
            collectTextNodes(root, nodes)

            if (nodes.isEmpty()) {
                Toast.makeText(this, "لم يتم العثور على نصوص أجنبية ظاهرة", Toast.LENGTH_SHORT).show()
                return
            }

            overlayContainer?.removeAllViews()
            for ((originalText, bounds) in nodes.take(25)) {
                val cached = translationCache.get(originalText)
                if (cached != null) {
                    addOverlayLabel(cached, bounds)
                } else {
                    identifyAndTranslate(originalText, bounds)
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, "تنبيه: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun collectTextNodes(node: AccessibilityNodeInfo, out: MutableList<Pair<String, Rect>>) {
        try {
            val rawText = node.text ?: node.contentDescription
            val text = rawText?.toString()?.trim()
            if (!text.isNullOrEmpty() && text.length > 1 && !arabicRegex.containsMatchIn(text)) {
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

    private fun identifyAndTranslate(text: String, bounds: Rect) {
        try {
            languageIdentifier.identifyLanguage(text)
                .addOnSuccessListener { langCode ->
                    if (!isTranslating) return@addOnSuccessListener
                    val finalCode = if (langCode == "und") "en" else langCode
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
                        Toast.makeText(this, "جاري تجهيز الترجمة (قد يستغرق لحظات لأول مرة)...", Toast.LENGTH_SHORT).show()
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
                        .addOnFailureListener { e ->
                            Toast.makeText(this, "فشل تحميل ملف اللغة: ${e.localizedMessage}", Toast.LENGTH_LONG).show()
                        }
                }
                .addOnFailureListener { e ->
                    Toast.makeText(this, "تعذر تحديد اللغة: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
                }
        } catch (e: Exception) {
            Toast.makeText(this, "خطأ في الترجمة: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun addOverlayLabel(arabicText: String, bounds: Rect) {
        val container = overlayContainer ?: return
        val label = TextView(this).apply {
            text = arabicText
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#E6121212"))
            setPadding(10, 4, 10, 4)
            maxWidth = bounds.width().coerceAtLeast(220)
        }
        val params = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            leftMargin = bounds.left.coerceAtLeast(0)
            topMargin = bounds.top.coerceAtLeast(0)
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
        } catch (_: Exception) {
        }
    }
}
