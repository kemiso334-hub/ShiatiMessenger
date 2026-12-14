package com.shiati.messenger

import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** شاشة الدخول — تُستكمل في المرحلة 4 (هيكل المرحلة 1). */
class LoginActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "ماسنجر شيعتي\nتسجيل الدخول (المرحلة 4)"
            textSize = 20f
            gravity = Gravity.CENTER
        })
    }
}
