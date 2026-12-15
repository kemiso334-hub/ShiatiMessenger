package com.shiati.messenger

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** قائمة المحادثات + بحث مستخدم + تسجيل خروج. تتزامن مع الخادم عند الفتح وتستقبل فورياً عبر WS. */
class MainActivity : AppCompatActivity() {

    private lateinit var store: MessengerStore
    private lateinit var listContainer: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var disabledBanner: Button
    private var actionsView: View? = null
    private var accountRowView: View? = null
    private var listScrollView: View? = null
    private lateinit var myUsername: String
    private var updateCheckedOnce = false

    private val wsListener = object : MessengerWs.Listener {
        override fun onNewMessage(message: ChatMessage) {
            runOnUiThread { renderConversations() }
        }

        override fun onGroupMessage(message: ChatMessage) {
            runOnUiThread { renderConversations() }
        }

        override fun onPeerRead(peer: String) {
            runOnUiThread { renderConversations() }
        }

        override fun onGroupRead(groupId: Long, from: String) {
            runOnUiThread { renderConversations() }
        }

        override fun onGroupDeleted(groupId: Long) {
            runOnUiThread { renderConversations() }
        }

        override fun onGroupRemoved(groupId: Long, username: String) {
            runOnUiThread { renderConversations(); syncGroups() }
        }

        override fun onGroupRoleChanged(groupId: Long, username: String, role: String) {
            runOnUiThread { renderConversations(); syncGroups() }
        }

        override fun onGroupMessageDeleted(groupId: Long, messageId: Long) {
            runOnUiThread { renderConversations() }
        }

        override fun onConnectionChanged(connected: Boolean) {
            runOnUiThread {
                statusText.text = if (connected) "متصل" else "غير متصل — إعادة محاولة تلقائية..."
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!SessionStore.isLoggedIn(this)) {
            startActivity(Intent(this, LoginActivity::class.java))
            finish()
            return
        }
        myUsername = SessionStore.username(this) ?: ""
        store = MessengerStore(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 41)
        }
        buildUi()
        renderConversations()
    }

    override fun onResume() {
        super.onResume()
        MessengerWs.listener = wsListener
        MessengerWs.appInForeground = true
        MessengerWs.openChatKey = null
        MessengerWs.connect(this)
        syncConversations()
        syncGroups()
        autoUpdateCheck()
        checkAppEnabled()
    }

    override fun onPause() {
        super.onPause()
        MessengerWs.appInForeground = false
        if (MessengerWs.listener === wsListener) MessengerWs.listener = null
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun roundedBg(fill: Int, stroke: Int, radiusDp: Int): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = dp(radiusDp).toFloat()
        d.setColor(fill)
        if (stroke != 0) d.setStroke(dp(1), stroke)
        return d
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(16))
            setBackgroundColor(Color.parseColor("#F3F8F4"))
        }

        root.addView(TextView(this).apply {
            text = "ماسنجر شيعتي"
            textSize = 28f
            gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#0B6B44"))
            setPadding(0, 0, 0, dp(4))
        })
        root.addView(TextView(this).apply {
            text = "مسجل باسم: $myUsername"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#64796B"))
            setPadding(0, 0, 0, dp(16))
        })

        statusText = TextView(this).apply {
            text = "جارٍ الاتصال..."
            textSize = 13f
            setTextColor(Color.parseColor("#64796B"))
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(statusText)

        disabledBanner = Button(this).apply {
            text = "⏸ التطبيق متوقف حالياً من إدارة التطبيق\nاضغط هنا لإعادة الفحص"
            textSize = 17f
            isAllCaps = false
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = roundedBg(Color.parseColor("#C62828"), 0, 14)
            setPadding(dp(16), dp(18), dp(16), dp(18))
            visibility = View.GONE
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 0, 0, dp(12))
            layoutParams = lp
            setOnClickListener { checkAppEnabled() }
        }
        root.addView(disabledBanner)

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actionsView = actions
        val searchBtn = actionButton("بحث عن مستخدم") { showSearchDialog() }
        actions.addView(searchBtn)
        val groupBtn = actionButton("مجموعة جديدة") { showCreateGroupDialog() }
        actions.addView(groupBtn)
        if (SessionStore.isOwner(this)) {
            val adminBtn = actionButton("لوحة المالك") {
                startActivity(Intent(this@MainActivity, AdminActivity::class.java))
            }
            actions.addView(adminBtn)
        }
        val logoutBtn = actionButton("تسجيل الخروج") {
            MessengerWs.disconnect()
            SessionStore.clear(this@MainActivity)
            startActivity(Intent(this@MainActivity, LoginActivity::class.java))
            finish()
        }
        actions.addView(logoutBtn)
        root.addView(actions)

        val accountRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, dp(8), 0, 0)
            layoutParams = lp
        }
        accountRow.addView(actionButton("تغيير كلمة المرور") { showChangePasswordDialog() })
        accountRow.addView(actionButton("التحقق من التحديث") { manualUpdateCheck() })
        accountRowView = accountRow
        root.addView(accountRow)

        val scroll = ScrollView(this)
        listScrollView = scroll
        listContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listContainer)
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        )
        lp.setMargins(0, dp(16), 0, 0)
        scroll.layoutParams = lp
        root.addView(scroll)

        setContentView(root)
    }

    private fun actionButton(text: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            this.text = text
            textSize = 15f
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

    private fun syncConversations() {
        ApiClient.fetchConversations(this,
            onOk = { list ->
                runOnUiThread {
                    for (c in list) store.upsertPeer(c)
                    renderConversations()
                }
            },
            onErr = { msg ->
                runOnUiThread {
                    renderConversations()
                    statusText.text = msg
                }
            })
    }

    private fun syncGroups() {
        ApiClient.fetchGroups(this,
            onOk = { list ->
                runOnUiThread {
                    for (g in list) store.upsertGroup(g)
                    renderConversations()
                }
            },
            onErr = {})
    }

    private fun renderConversations() {
        listContainer.removeAllViews()
        val peers = store.peers().filter { !store.isPeerHidden(it.username, it.lastAt) }
        val groups = store.groups()
        if (peers.isEmpty() && groups.isEmpty()) {
            listContainer.addView(TextView(this).apply {
                text = "لا محادثات بعد.\nابحث عن مستخدم أو أنشئ مجموعة لبدء المحادثة."
                textSize = 16f
                gravity = Gravity.CENTER
                setPadding(0, dp(32), 0, 0)
                setTextColor(Color.parseColor("#64796B"))
            })
            return
        }
        // دمج المحادثات الفردية والمجموعات مرتبة زمنياً
        val merged = ArrayList<Pair<Long, View>>()
        for (conv in peers) merged.add(conv.lastAt to conversationRow(conv))
        for (g in groups) merged.add(g.lastAt to groupRow(g))
        merged.sortByDescending { it.first }
        for ((_, row) in merged) listContainer.addView(row)
    }

    private fun groupRow(g: GroupInfo): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedBg(Color.parseColor("#EAF4EE"), Color.parseColor("#BFE3CF"), 14)
            setOnClickListener {
                val intent = Intent(this@MainActivity, ChatActivity::class.java)
                intent.putExtra("groupId", g.id)
                intent.putExtra("groupName", g.name)
                intent.putExtra("myRole", g.myRole)
                startActivity(intent)
            }
            setOnLongClickListener {
                showGroupActions(g)
                true
            }
        }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, 0, 0, dp(8))
        row.layoutParams = lp

        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = g.name
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#14231B"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(TextView(this).apply {
            val roleBadge = when (g.myRole) {
                "owner" -> "المنشئ · "
                "deputy" -> "وكيل · "
                "moderator" -> "مشرف · "
                else -> ""
            }
            text = roleBadge + if (g.lastBody.isEmpty()) "مجموعة · ${g.memberCount} عضو" else "${g.memberCount} عضو · ${g.lastBody}"
            textSize = 14f
            setTextColor(Color.parseColor("#64796B"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        row.addView(texts)

        row.addView(TextView(this).apply {
            text = formatTime(g.lastAt)
            textSize = 12f
            setTextColor(Color.parseColor("#64796B"))
            setPadding(dp(8), 0, 0, 0)
        })

        if (g.unread > 0) {
            row.addView(TextView(this).apply {
                text = g.unread.toString()
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#0B6B44"))
                }
                val sz = dp(26)
                layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                    setMargins(dp(8), 0, 0, 0)
                }
            })
        }
        return row
    }

    private fun showCreateGroupDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val nameInput = EditText(this).apply {
            hint = "اسم المجموعة"
            textSize = 17f
            setSingleLine(true)
        }
        container.addView(nameInput)
        val membersInput = EditText(this).apply {
            hint = "الأعضاء: أسماء مستخدمين مفصولة بفاصلة"
            textSize = 17f
            setSingleLine(false)
            maxLines = 3
        }
        container.addView(membersInput)
        AlertDialog.Builder(this)
            .setTitle("مجموعة جديدة")
            .setView(container)
            .setPositiveButton("إنشاء") { _, _ ->
                val name = nameInput.text.toString().trim()
                val members = membersInput.text.toString()
                    .split(',').map { it.trim() }.filter { it.isNotEmpty() }
                if (name.isEmpty()) {
                    Toast.makeText(this, "أدخل اسم المجموعة", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (members.isEmpty()) {
                    Toast.makeText(this, "أضف عضواً واحداً على الأقل", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                ApiClient.createGroup(this, name, members,
                    onOk = { gid, gname ->
                        runOnUiThread {
                            store.upsertGroup(
                                GroupInfo(gid, gname, "", System.currentTimeMillis(), 0, members.size + 1)
                            )
                            renderConversations()
                            val intent = Intent(this@MainActivity, ChatActivity::class.java)
                            intent.putExtra("groupId", gid)
                            intent.putExtra("groupName", gname)
                            startActivity(intent)
                        }
                    },
                    onErr = { msg ->
                        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
                    })
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun conversationRow(conv: Conversation): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedBg(Color.WHITE, Color.parseColor("#D8EADD"), 14)
            setOnClickListener {
                val intent = Intent(this@MainActivity, ChatActivity::class.java)
                intent.putExtra("peer", conv.username)
                startActivity(intent)
            }
            setOnLongClickListener {
                showConversationActions(conv)
                true
            }
        }
        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(0, 0, 0, dp(8))
        row.layoutParams = lp

        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = conv.username
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.parseColor("#14231B"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(TextView(this).apply {
            text = if (conv.lastBody.isEmpty()) "ابدأ المحادثة..." else conv.lastBody
            textSize = 14f
            setTextColor(Color.parseColor("#64796B"))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        row.addView(texts)

        row.addView(TextView(this).apply {
            text = formatTime(conv.lastAt)
            textSize = 12f
            setTextColor(Color.parseColor("#64796B"))
            setPadding(dp(8), 0, 0, 0)
        })

        if (conv.unread > 0) {
            row.addView(TextView(this).apply {
                text = conv.unread.toString()
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#0B6B44"))
                }
                val sz = dp(26)
                layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                    setMargins(dp(8), 0, 0, 0)
                }
            })
        }
        return row
    }

    private fun showSearchDialog() {
        val input = EditText(this).apply {
            hint = "اسم المستخدم كاملاً (دون أي خطأ)..."
            textSize = 17f
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("بحث عن مستخدم — الاسم الكامل فقط")
            .setView(input)
            .setPositiveButton("بحث") { _, _ ->
                val q = input.text.toString().trim()
                if (q.isEmpty()) {
                    Toast.makeText(this, "أدخل اسم مستخدم للبحث", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                ApiClient.searchUsers(this, q,
                    onOk = { users ->
                        runOnUiThread { showSearchResults(q, users) }
                    },
                    onErr = { msg -> runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() } })
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showSearchResults(query: String, users: List<String>) {
        if (users.isEmpty()) {
            Toast.makeText(this, "لا يوجد مستخدم بهذا الاسم الكامل", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("نتائج البحث عن: $query")
            .setItems(users.toTypedArray()) { _, which ->
                val peer = users[which]
                store.upsertPeer(
                    Conversation(peer, "", System.currentTimeMillis(), 0)
                )
                val intent = Intent(this, ChatActivity::class.java)
                intent.putExtra("peer", peer)
                startActivity(intent)
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    /** إن أوقف المالك التطبيق: شاشة توقف للمستخدمين (المالك مستثنى فيعرض طبيعي). */
    private fun checkAppEnabled() {
        if (SessionStore.isOwner(this)) { applyAppEnabled(true); return }
        ApiClient.appStatus(this,
            onOk = { enabled -> runOnUiThread { applyAppEnabled(enabled) } },
            onErr = {})
    }

    private fun applyAppEnabled(enabled: Boolean) {
        val off = !enabled && !SessionStore.isOwner(this)
        if (!::disabledBanner.isInitialized) return
        disabledBanner.visibility = if (off) View.VISIBLE else View.GONE
        actionsView?.visibility = if (off) View.GONE else View.VISIBLE
        accountRowView?.visibility = if (off) View.GONE else View.VISIBLE
        listScrollView?.visibility = if (off) View.GONE else View.VISIBLE
        if (!off) renderConversations()
    }

    private fun showConversationActions(conv: Conversation) {
        AlertDialog.Builder(this)
            .setTitle(conv.username)
            .setItems(arrayOf("فتح المحادثة", "حذف المحادثة من قائمتي")) { _, which ->
                if (which == 0) {
                    val intent = Intent(this, ChatActivity::class.java)
                    intent.putExtra("peer", conv.username)
                    startActivity(intent)
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("حذف المحادثة؟")
                        .setMessage("ستُحذف المحادثة من قائمتك على جهازك فقط، وتبقى الرسائل عند ${conv.username}. إن أرسل لك رسالة جديدة ستظهر المحادثة مجدداً.")
                        .setPositiveButton("حذف") { _, _ ->
                            store.hideConversationFromList(conv.username)
                            renderConversations()
                            Toast.makeText(this, "حُذفت المحادثة من قائمتك", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("إلغاء", null)
                        .show()
                }
            }
            .show()
    }

    private fun showGroupActions(g: GroupInfo) {
        val labels = ArrayList<String>()
        labels.add("فتح المجموعة")
        val canDelete = g.myRole == "owner" || g.myRole == "deputy"
        if (canDelete) labels.add("حذف المجموعة نهائياً")
        if (g.myRole != "owner") labels.add("مغادرة المجموعة")
        AlertDialog.Builder(this)
            .setTitle(g.name)
            .setItems(labels.toTypedArray()) { _, which ->
                when (labels[which]) {
                    "فتح المجموعة" -> {
                        val intent = Intent(this, ChatActivity::class.java)
                        intent.putExtra("groupId", g.id)
                        intent.putExtra("groupName", g.name)
                        intent.putExtra("myRole", g.myRole)
                        startActivity(intent)
                    }
                    "حذف المجموعة نهائياً" -> {
                        AlertDialog.Builder(this)
                            .setTitle("حذف المجموعة؟")
                            .setMessage("ستُحذف المجموعة نهائياً ورسائلها من كل الأعضاء. لا يمكن التراجع.")
                            .setPositiveButton("حذف نهائي") { _, _ ->
                                ApiClient.deleteGroup(this, g.id,
                                    onOk = {
                                        runOnUiThread {
                                            store.deleteGroupLocal(g.id)
                                            renderConversations()
                                            Toast.makeText(this, "حُذفت المجموعة", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    onErr = { msg -> runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() } })
                            }
                            .setNegativeButton("إلغاء", null)
                            .show()
                    }
                    "مغادرة المجموعة" -> {
                        AlertDialog.Builder(this)
                            .setTitle("مغادرة المجموعة؟")
                            .setMessage("ستغادر «${g.name}» ولن تصلك رسائلها.")
                            .setPositiveButton("مغادرة") { _, _ ->
                                ApiClient.leaveGroup(this, g.id,
                                    onOk = {
                                        runOnUiThread {
                                            store.deleteGroupLocal(g.id)
                                            renderConversations()
                                            Toast.makeText(this, "غادرت المجموعة", Toast.LENGTH_SHORT).show()
                                        }
                                    },
                                    onErr = { msg -> runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() } })
                            }
                            .setNegativeButton("إلغاء", null)
                            .show()
                    }
                }
            }
            .show()
    }

    private fun autoUpdateCheck() {
        if (updateCheckedOnce) return
        updateCheckedOnce = true
        ApiClient.fetchLatestRelease { result ->
            if (result != null && ApiClient.isNewerVersion(result.first, ApiClient.currentAppVersion(this))) {
                runOnUiThread { showUpdateDialog(result.first, result.second) }
            }
        }
    }

    private fun manualUpdateCheck() {
        Toast.makeText(this, "جارٍ فحص التحديثات...", Toast.LENGTH_SHORT).show()
        ApiClient.fetchLatestRelease { result ->
            runOnUiThread {
                val current = ApiClient.currentAppVersion(this)
                when {
                    result == null -> Toast.makeText(this, "تعذر فحص التحديثات (لا اتصال؟)", Toast.LENGTH_LONG).show()
                    ApiClient.isNewerVersion(result.first, current) -> showUpdateDialog(result.first, result.second)
                    else -> Toast.makeText(this, "التطبيق محدث — آخر إصدار v$current", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showUpdateDialog(latest: String, downloadUrl: String) {
        val current = ApiClient.currentAppVersion(this)
        AlertDialog.Builder(this)
            .setTitle("يتوفر تحديث جديد v$latest")
            .setMessage("لديك الإصدار v$current. حدّث الآن لتحصل على آخر إصدار.")
            .setPositiveButton("تحديث الآن") { _, _ ->
                try {
                    val intent = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(downloadUrl))
                    startActivity(intent)
                } catch (e: Exception) {
                    Toast.makeText(this, "تعذر فتح صفحة التحميل", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("لاحقاً", null)
            .show()
    }

    private fun showChangePasswordDialog() {
        fun passwordField(hint: String): EditText = EditText(this).apply {
            this.hint = hint
            textSize = 17f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), 0)
        }
        val currentField = passwordField("كلمة المرور الحالية")
        val newField = passwordField("كلمة المرور الجديدة (6 أحرف على الأقل)")
        val confirmField = passwordField("تأكيد كلمة المرور الجديدة")
        container.addView(currentField)
        container.addView(newField)
        container.addView(confirmField)
        AlertDialog.Builder(this)
            .setTitle("تغيير كلمة المرور")
            .setView(container)
            .setPositiveButton("تغيير") { _, _ ->
                val current = currentField.text.toString()
                val next = newField.text.toString()
                val confirm = confirmField.text.toString()
                when {
                    next.length < 6 -> Toast.makeText(this, "كلمة المرور قصيرة (6 أحرف على الأقل)", Toast.LENGTH_LONG).show()
                    next != confirm -> Toast.makeText(this, "التأكيد لا يطابق كلمة المرور الجديدة", Toast.LENGTH_LONG).show()
                    else -> ApiClient.changePassword(this, current, next,
                        onOk = {
                            runOnUiThread {
                                Toast.makeText(this, "تم تغيير كلمة المرور بنجاح", Toast.LENGTH_LONG).show()
                            }
                        },
                        onErr = { msg ->
                            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
                        })
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    companion object {
        fun groupRoleLabel(role: String): String = when (role) {
            "owner" -> "المنشئ (المالك)"
            "deputy" -> "وكيل"
            "moderator" -> "مشرف"
            else -> "عضو"
        }

        fun formatTime(ms: Long): String {
            if (ms <= 0L) return ""
            val now = java.util.Calendar.getInstance()
            val cal = java.util.Calendar.getInstance().apply { timeInMillis = ms }
            val sameDay = now.get(java.util.Calendar.YEAR) == cal.get(java.util.Calendar.YEAR) &&
                now.get(java.util.Calendar.DAY_OF_YEAR) == cal.get(java.util.Calendar.DAY_OF_YEAR)
            return if (sameDay) {
                SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))
            } else {
                SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(Date(ms))
            }
        }
    }
}
