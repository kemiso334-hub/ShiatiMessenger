package com.shiati.messenger

import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/** قائمة المحادثات — تُستكمل في المرحلة 5 (هيكل المرحلة 1). */
class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply {
            text = "المحادثات (المرحلة 5)"
            textSize = 20f
            gravity = Gravity.CENTER
        })
    }
}
