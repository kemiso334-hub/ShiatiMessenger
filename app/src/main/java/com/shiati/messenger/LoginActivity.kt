package com.shiati.messenger

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/** شاشة الدخول/التسجيل (المرحلة 4): اسم مستخدم + كلمة مرور + عنوان خادم قابل للتعديل. */
class LoginActivity : AppCompatActivity() {

    private lateinit var serverField: EditText
    private lateinit var usernameField: EditText
    private lateinit var passwordField: EditText
    private lateinit var statusText: TextView
    private lateinit var loginBtn: Button
    private lateinit var registerBtn: Button

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // جلسة محفوظة: تخطَّ الشاشة مباشرة إلى الرئيسية
        if (SessionStore.isLoggedIn(this)) {
            goToMain()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(48), dp(24), dp(24))
            setBackgroundColor(Color.parseColor("#F3F8F4"))
        }

        root.addView(TextView(this).apply {
            text = "ماسنجر شيعتي"
            textSize = 30f
            gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#0B6B44"))
            setPadding(0, 0, 0, dp(8))
        })
        root.addView(TextView(this).apply {
            text = "سجّل دخولك أو أنشئ حساباً جديداً لبدء المراسلة"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#64796B"))
            setPadding(0, 0, 0, dp(28))
        })

        serverField = field("عنوان الخادم (ثابت)", SessionStore.DEFAULT_BASE_URL).apply {
            isEnabled = false
        }
        root.addView(serverField)
        usernameField = field("للتسجيل: بريد إلكتروني أو رقم هاتف · للدخول: أي معرّف", "")
        root.addView(usernameField)
        passwordField = field("كلمة المرور", "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        root.addView(passwordField)

        statusText = TextView(this).apply {
            textSize = 15f
            setTextColor(Color.parseColor("#C62828"))
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(statusText)

        loginBtn = primaryButton("تسجيل الدخول") { submit(login = true) }
        root.addView(loginBtn)
        registerBtn = plainButton("إنشاء حساب جديد") { submit(login = false) }
        root.addView(registerBtn)

        root.setOnApplyWindowInsetsListener { v, insets ->
            var imeBottom = 0
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                imeBottom = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom
            }
            v.setPadding(dp(24), dp(48), dp(24), dp(24) + imeBottom)
            insets
        }

        setContentView(root)
    }

    private fun field(hint: String, value: String): EditText {
        return EditText(this).apply {
            this.hint = hint
            setText(value)
            textSize = 17f
            setSingleLine(true)
            setBackground(roundedBg(Color.WHITE, Color.parseColor("#D8EADD"), 12))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setTextColor(Color.parseColor("#14231B"))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 0, 0, dp(12))
            layoutParams = lp
        }
    }

    private fun roundedBg(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = dp(radiusDp).toFloat()
        d.setColor(fill)
        if (stroke != 0) d.setStroke(dp(1), stroke)
        return d
    }

    private fun primaryButton(text: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
            textSize = 17f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = RippleDrawable(
                ColorStateList.valueOf(0x33FFFFFF),
                roundedBg(Color.parseColor("#0B6B44"), 0, 16), null
            )
            setPadding(dp(14), dp(13), dp(14), dp(13))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, dp(6), 0, dp(6))
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private fun plainButton(text: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
            textSize = 17f
            isAllCaps = false
            setTextColor(Color.parseColor("#0B6B44"))
            background = roundedBg(Color.WHITE, Color.parseColor("#D8EADD"), 16)
            setPadding(dp(14), dp(13), dp(14), dp(13))
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, dp(6), 0, dp(6))
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    /** بريد (يحتوي @) أو هاتف (أرقام و+ فقط بعد إزالة المسافات والشرطات، 7–15 رقماً). */
    private fun isEmailOrPhone(v: String): Boolean {
        val s = v.trim()
        if (s.contains("@")) return true
        val cleaned = s.replace(" ", "").replace("-", "")
        return Regex("^\\+?[0-9]{7,15}$").matches(cleaned)
    }

    private fun submit(login: Boolean) {
        val base = SessionStore.DEFAULT_BASE_URL
        val username = usernameField.text.toString().trim()
        val password = passwordField.text.toString()
        statusText.text = ""
        if (base.isEmpty()) { statusText.text = "أدخل عنوان الخادم"; return }
        if (username.length < 3) { statusText.text = "المعرّف قصير (3 أحرف على الأقل)"; return }
        // التسجيل الجديد بالبريد الإلكتروني أو رقم الهاتف فقط (اسم المستخدم وحده لا يكفي)
        if (!login && !isEmailOrPhone(username)) {
            statusText.text = "التسجيل يتطلب بريداً إلكترونياً أو رقم هاتف — الدخول ممكن بأي معرّف"
            return
        }
        if (password.length < 6) { statusText.text = "كلمة المرور قصيرة (6 أحرف على الأقل)"; return }
        setBusy(true)
        val cb = object : ApiClient.AuthCallback {
            override fun onSuccess(token: String, savedUsername: String, role: String) {
                runOnUiThread {
                    setBusy(false)
                    // حذف القاعدة المشتركة القديمة (messenger.db) إن بقيت — الآن لكل حساب قاعدته الخاصة
                    try { this@LoginActivity.deleteDatabase("messenger.db") } catch (ignored: Exception) {}
                    SessionStore.save(this@LoginActivity, token, savedUsername, base, role)
                    Toast.makeText(this@LoginActivity, "مرحباً $savedUsername", Toast.LENGTH_SHORT).show()
                    goToMain()
                }
            }

            override fun onError(message: String) {
                runOnUiThread {
                    setBusy(false)
                    statusText.text = message
                }
            }
        }
        if (login) ApiClient.login(base, username, password, cb)
        else ApiClient.register(base, username, password, cb)
    }

    private fun setBusy(busy: Boolean) {
        loginBtn.isEnabled = !busy
        registerBtn.isEnabled = !busy
        loginBtn.text = if (busy) "جارٍ الاتصال..." else "تسجيل الدخول"
        serverField.isEnabled = false
        usernameField.isEnabled = !busy
        passwordField.isEnabled = !busy
    }

    private fun goToMain() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
