package com.shiati.messenger

import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** شاشة محادثة فردية — تُستكمل في المرحلة 5 (هيكل المرحلة 1). */
class ChatActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "محادثة (المرحلة 5)"
            textSize = 20f
            gravity = Gravity.CENTER
        })
    }
}
