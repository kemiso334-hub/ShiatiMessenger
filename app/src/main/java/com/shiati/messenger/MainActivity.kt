package com.shiati.messenger

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** الشاشة الرئيسية: تعرض المستخدم الحالي وتسجيل الخروج (قائمة المحادثات في المرحلة 5). */
class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!SessionStore.isLoggedIn(this)) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(48), dp(24), dp(24))
            setBackgroundColor(Color.parseColor("#F3F8F4"))
        }
        root.addView(TextView(this).apply {
            text = "ماسنجر شيعتي"
            textSize = 28f
            gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#0B6B44"))
            setPadding(0, 0, 0, dp(12))
        })
        root.addView(TextView(this).apply {
            text = "مسجل باسم: " + (SessionStore.username(this@MainActivity) ?: "")
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#14231B"))
            setPadding(0, 0, 0, dp(8))
        })
        root.addView(TextView(this).apply {
            text = "الخادم: " + SessionStore.baseUrl(this@MainActivity)
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#64796B"))
            setPadding(0, 0, 0, dp(28))
        })
        root.addView(Button(this).apply {
            text = "تسجيل الخروج"
            textSize = 17f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(Color.parseColor("#0B6B44"))
            }
            setPadding(dp(14), dp(13), dp(14), dp(13))
            setOnClickListener {
                SessionStore.clear(this@MainActivity)
                startActivity(Intent(this@MainActivity, LoginActivity::class.java))
                finish()
            }
        })
        setContentView(root)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()
}
