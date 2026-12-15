package com.translator.livescreen

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }

        val title = TextView(this).apply {
            text = "مترجم الشاشة الحي إلى العربية"
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 32)
        }

        statusText = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 40)
        }

        val btnOverlay = Button(this).apply {
            text = "1. تفعيل إذن الظهور فوق التطبيقات"
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                }
            }
        }

        val btnAccessibility = Button(this).apply {
            text = "2. تفعيل خدمة الترجمة الحية (إمكانية الوصول)"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }

        val noteText = TextView(this).apply {
            text = "ملاحظة: بعد تفعيل الإذنين، سيظهر زر عائم على الشاشة. انقر عليه في أي تطبيق أو متصفح لتفعيل الترجمة الحية أثناء التمرير."
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 48, 0, 0)
        }

        layout.addView(title)
        layout.addView(statusText)
        layout.addView(btnOverlay)
        layout.addView(btnAccessibility)
        layout.addView(noteText)

        setContentView(layout)
    }

    override fun onResume() {
        super.onResume()
        val hasOverlay = Settings.canDrawOverlays(this)
        statusText.text = if (hasOverlay) {
            "إذن الظهور فوق التطبيقات: مفعّل ✅\nتأكد من تفعيل خدمة الترجمة من الزر الثاني"
        } else {
            "يرجى تفعيل الإذنين بالترتيب بالأسفل"
        }
    }
}
