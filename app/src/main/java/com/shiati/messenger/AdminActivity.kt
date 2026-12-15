package com.shiati.messenger

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** لوحة المالك: كل الحسابات (حظر/إلغاء حظر) وكل المجموعات ورسائلها دون الانضمام إليها. */
class AdminActivity : AppCompatActivity() {

    private lateinit var listContainer: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var appToggleBtn: Button
    private var appCurrentlyEnabled = true
    private var myUsername: String = ""
    private var showingGroups = false

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun roundedBg(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = dp(radiusDp).toFloat()
        d.setColor(fill)
        if (stroke != 0) d.setStroke(dp(1), stroke)
        return d
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!SessionStore.isLoggedIn(this) || !SessionStore.isOwner(this)) {
            Toast.makeText(this, "لوحة المالك للمالك فقط", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        myUsername = SessionStore.username(this) ?: ""
        buildUi()
        loadAppState()
        loadUsers()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(16))
            setBackgroundColor(Color.parseColor("#F3F8F4"))
        }
        root.addView(TextView(this).apply {
            text = "لوحة المالك"
            textSize = 28f
            gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#0B6B44"))
            setPadding(0, 0, 0, dp(4))
        })
        root.addView(TextView(this).apply {
            text = "المالك: $myUsername"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#64796B"))
            setPadding(0, 0, 0, dp(12))
        })

        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabs.addView(tabButton("المستخدمون") {
            showingGroups = false
            loadUsers()
        })
        tabs.addView(tabButton("المجموعات") {
            showingGroups = true
            loadGroups()
        })
        root.addView(tabs)

        appToggleBtn = Button(this).apply {
            text = "حالة التطبيق: جارٍ الفحص..."
            textSize = 16f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundedBg(Color.parseColor("#C62828"), 0, 14)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(dp(4), dp(10), dp(4), 0)
            layoutParams = lp
            setOnClickListener { onAppToggleTap() }
        }
        root.addView(appToggleBtn)

        statusText = TextView(this).apply {
            text = "جارٍ التحميل..."
            textSize = 14f
            setTextColor(Color.parseColor("#64796B"))
            setPadding(0, dp(10), 0, dp(4))
        }
        root.addView(statusText)

        val scroll = ScrollView(this)
        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listContainer)
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        )
        lp.setMargins(0, dp(8), 0, 0)
        scroll.layoutParams = lp
        root.addView(scroll)
        setContentView(root)
    }

    private fun tabButton(text: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
            textSize = 16f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundedBg(Color.parseColor("#0B6B44"), 0, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            lp.setMargins(dp(4), 0, dp(4), 0)
            layoutParams = lp
            setOnClickListener { onClick() }
        }
    }

    private fun fmtDate(ms: Long): String =
        if (ms <= 0L) "—" else SimpleDateFormat("dd/MM/yyyy", Locale.getDefault()).format(Date(ms))

    private fun loadAppState() {
        ApiClient.appStatus(this,
            onOk = { enabled -> runOnUiThread { setAppToggleLabel(enabled) } },
            onErr = { msg -> runOnUiThread { appToggleBtn.text = "تعذر فحص حالة التطبيق" } })
    }

    private fun setAppToggleLabel(enabled: Boolean) {
        appCurrentlyEnabled = enabled
        appToggleBtn.text = if (enabled) {
            "⏸ إيقاف التطبيق عن كل المستخدمين"
        } else {
            "▶ تشغيل التطبيق لكل المستخدمين"
        }
        appToggleBtn.background = roundedBg(
            Color.parseColor(if (enabled) "#C62828" else "#0B6B44"), 0, 14
        )
    }

    private fun onAppToggleTap() {
        val target = !appCurrentlyEnabled
        val title = if (target) "تشغيل التطبيق؟" else "إيقاف التطبيق؟"
        val message = if (target) {
            "سيعود كل المستخدمين قادرين على استخدام التطبيق فوراً."
        } else {
            "سيُمنع كل المستخدمين من استخدام التطبيق فوراً (الدخول والمحادثات)، وتبقى أنت كمالك داخلاً وتتحكم من هنا. يمكنك إعادة تشغيله متى أردت."
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(if (target) "تشغيل التطبيق" else "إيقاف التطبيق") { _, _ ->
                ApiClient.adminSetAppEnabled(this, target,
                    onOk = {
                        runOnUiThread {
                            setAppToggleLabel(target)
                            Toast.makeText(this, if (target) "شُغّل التطبيق لكل المستخدمين" else "أُوقف التطبيق عن كل المستخدمين", Toast.LENGTH_LONG).show()
                        }
                    },
                    onErr = { msg -> runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() } })
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun loadUsers() {
        statusText.text = "جارٍ تحميل الحسابات..."
        ApiClient.adminUsers(this,
            onOk = { users -> runOnUiThread { renderUsers(users) } },
            onErr = { msg -> runOnUiThread { statusText.text = msg } })
    }

    private fun renderUsers(users: List<AdminUser>) {
        listContainer.removeAllViews()
        statusText.text = "الحسابات: ${users.size} — اضغط مستخدماً لحظره أو إلغاء حظره"
        if (users.isEmpty()) {
            listContainer.addView(emptyText("لا حسابات"))
            return
        }
        for (u in users) listContainer.addView(userRow(u))
    }

    private fun userRow(u: AdminUser): View {
        val badge = when {
            u.isOwner -> "  · مالك"
            u.isBanned -> "  · محظور"
            !u.contactVerified -> "  · غير موثق"
            else -> ""
        }
        val badgeColor = when {
            u.isOwner -> Color.parseColor("#0B6B44")
            u.isBanned -> Color.parseColor("#C62828")
            !u.contactVerified -> Color.parseColor("#E65100")
            else -> Color.parseColor("#64796B")
        }
        val contact = listOf(u.email, u.phone).filter { it.isNotEmpty() }.joinToString(" · ")
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedBg(Color.WHITE, Color.parseColor("#D8EADD"), 14)
            setOnClickListener { onUserTap(u) }
        }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, 0, 0, dp(8))
        row.layoutParams = lp

        val title = TextView(this).apply {
            text = u.username + badge
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(badgeColor)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        row.addView(title)
        row.addView(TextView(this).apply {
            text = if (contact.isEmpty()) "بدون بريد/هاتف" else contact
            textSize = 14f
            setTextColor(Color.parseColor("#14231B"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        row.addView(TextView(this).apply {
            text = "مجموعات: ${u.groupsCount} · رسائل: ${u.messagesCount} · منذ ${fmtDate(u.createdAt)}"
            textSize = 13f
            setTextColor(Color.parseColor("#64796B"))
        })
        return row
    }

    private fun onUserTap(u: AdminUser) {
        if (u.isOwner || u.username == myUsername) {
            Toast.makeText(this, "لا يمكن حظر المالك", Toast.LENGTH_SHORT).show()
            return
        }
        val action = if (u.isBanned) "إلغاء حظر" else "حظر"
        AlertDialog.Builder(this)
            .setTitle(u.username)
            .setMessage(
                "البريد: ${u.email.ifEmpty { "—" }}\nالهاتف: ${u.phone.ifEmpty { "—" }}\n" +
                    "الحالة: ${if (u.isBanned) "محظور" else "نشط"}\n" +
                    "موثق (بريد/هاتف صالح): ${if (u.contactVerified) "نعم" else "لا"}"
            )
            .setPositiveButton("$action المستخدم") { _, _ ->
                ApiClient.adminSetBan(this, u.id, !u.isBanned,
                    onOk = {
                        runOnUiThread {
                            Toast.makeText(this, "$action ${u.username} تم", Toast.LENGTH_SHORT).show()
                            loadUsers()
                        }
                    },
                    onErr = { msg ->
                        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
                    })
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun loadGroups() {
        statusText.text = "جارٍ تحميل المجموعات..."
        ApiClient.adminGroups(this,
            onOk = { groups -> runOnUiThread { renderGroups(groups) } },
            onErr = { msg -> runOnUiThread { statusText.text = msg } })
    }

    private fun renderGroups(groups: List<AdminGroup>) {
        listContainer.removeAllViews()
        statusText.text = "المجموعات: ${groups.size} — اضغط مجموعة لقراءة رسائلها"
        if (groups.isEmpty()) {
            listContainer.addView(emptyText("لا مجموعات"))
            return
        }
        for (g in groups) listContainer.addView(groupRow(g))
    }

    private fun groupRow(g: AdminGroup): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedBg(Color.parseColor("#EAF4EE"), Color.parseColor("#BFE3CF"), 14)
            setOnClickListener { onGroupTap(g) }
        }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, 0, 0, dp(8))
        row.layoutParams = lp

        row.addView(TextView(this).apply {
            text = g.name
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#14231B"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        row.addView(TextView(this).apply {
            text = "بواسطة: ${g.creatorName.ifEmpty { "—" }} · أعضاء: ${g.memberCount} · رسائل: ${g.messageCount}"
            textSize = 14f
            setTextColor(Color.parseColor("#14231B"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        row.addView(TextView(this).apply {
            text = if (g.lastBody.isEmpty()) "بدون رسائل" else g.lastBody
            textSize = 13f
            setTextColor(Color.parseColor("#64796B"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        return row
    }

    private fun onGroupTap(g: AdminGroup) {
        Toast.makeText(this, "جارٍ تحميل رسائل المجموعة...", Toast.LENGTH_SHORT).show()
        ApiClient.adminGroupMessages(this, g.id,
            onOk = { msgs ->
                runOnUiThread {
                    val body = if (msgs.isEmpty()) "لا رسائل" else msgs.joinToString("\n") { m ->
                        "${m.from}: ${m.body}  (${MainActivity.formatTime(m.createdAt)})"
                    }
                    val tv = TextView(this).apply {
                        text = body
                        textSize = 15f
                        setTextColor(Color.parseColor("#14231B"))
                        setPadding(dp(16), dp(8), dp(16), dp(8))
                    }
                    val scroll = ScrollView(this).apply { addView(tv) }
                    AlertDialog.Builder(this)
                        .setTitle("رسائل: ${g.name}")
                        .setView(scroll)
                        .setNegativeButton("إغلاق", null)
                        .show()
                }
            },
            onErr = { msg ->
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
            })
    }

    private fun emptyText(text: String): View = TextView(this).apply {
        this.text = text
        textSize = 16f
        gravity = Gravity.CENTER
        setPadding(0, dp(32), 0, 0)
        setTextColor(Color.parseColor("#64796B"))
    }
}
