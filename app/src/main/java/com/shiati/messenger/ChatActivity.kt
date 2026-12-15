package com.shiati.messenger

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/** محادثة فردية أو جماعية: عرض الرسائل (محلياً ثم مزامنة) وإرسال واستقبال فوري عبر WS. */
class ChatActivity : AppCompatActivity() {

    private lateinit var store: MessengerStore
    private var peer: String = ""
    private var groupId: Long = 0L
    private var groupName: String = ""
    private var myRole: String = "member"

    private fun isGroup(): Boolean = groupId > 0L
    private fun chatKey(): String = if (isGroup()) "group:$groupId" else "dm:$peer"
    private lateinit var myUsername: String
    private lateinit var messagesContainer: LinearLayout
    private lateinit var scrollView: ScrollView
    private lateinit var inputField: EditText
    private lateinit var statusText: TextView
    private lateinit var emojiPanel: ScrollView

    private val wsListener = object : MessengerWs.Listener {
        override fun onNewMessage(message: ChatMessage) {
            if (message.from == peer || message.to == peer) {
                runOnUiThread {
                    renderAll()
                    if (message.from == peer) markReadNow()
                }
            }
        }

        override fun onGroupMessage(message: ChatMessage) {
            if (isGroup() && message.groupId == groupId) {
                runOnUiThread {
                    renderAll()
                    if (message.from != myUsername) markReadNow()
                }
            }
        }

        override fun onPeerRead(from: String) {
            if (!isGroup() && from == peer) runOnUiThread { renderAll() }
        }

        override fun onGroupDeleted(gid: Long) {
            if (isGroup() && gid == groupId) {
                runOnUiThread {
                    Toast.makeText(this@ChatActivity, "حُذفت المجموعة", Toast.LENGTH_LONG).show()
                    finish()
                }
            }
        }

        override fun onGroupRemoved(gid: Long, username: String) {
            if (isGroup() && gid == groupId) {
                if (username == myUsername) {
                    runOnUiThread {
                        Toast.makeText(this@ChatActivity, "أُزيلت من المجموعة", Toast.LENGTH_LONG).show()
                        finish()
                    }
                } else {
                    runOnUiThread { renderAll() }
                }
            }
        }

        override fun onGroupRoleChanged(gid: Long, username: String, role: String) {
            if (isGroup() && gid == groupId && username == myUsername) {
                myRole = role
                runOnUiThread {
                    Toast.makeText(this@ChatActivity, "دورك الآن: ${MainActivity.groupRoleLabel(role)}", Toast.LENGTH_LONG).show()
                }
            }
        }

        override fun onGroupMessageDeleted(gid: Long, messageId: Long) {
            if (isGroup() && gid == groupId) runOnUiThread { renderAll() }
        }

        override fun onGroupRead(groupId: Long, from: String) {
            if (isGroup() && groupId == this@ChatActivity.groupId) {
                runOnUiThread { renderAll() }
            }
        }

        override fun onConnectionChanged(connected: Boolean) {
            runOnUiThread {
                statusText.text = if (connected) "متصل" else "غير متصل — إعادة محاولة تلقائية..."
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        groupId = intent.getLongExtra("groupId", 0L)
        groupName = intent.getStringExtra("groupName") ?: ""
        myRole = intent.getStringExtra("myRole") ?: "member"
        peer = intent.getStringExtra("peer") ?: ""
        if (!isGroup() && peer.isEmpty()) {
            finish()
            return
        }
        if (!SessionStore.isLoggedIn(this)) {
            finish()
            return
        }
        myUsername = SessionStore.username(this) ?: ""
        store = MessengerStore(this)
        if (isGroup()) {
            store.groups().firstOrNull { it.id == groupId }?.let { myRole = it.myRole }
        }
        buildUi()
        renderAll()
        syncFromServer()
    }

    override fun onResume() {
        super.onResume()
        MessengerWs.listener = wsListener
        MessengerWs.appInForeground = true
        MessengerWs.openChatKey = chatKey()
        MessengerWs.connect(this)
        syncFromServer()
    }

    override fun onPause() {
        super.onPause()
        MessengerWs.appInForeground = false
        if (MessengerWs.openChatKey == chatKey()) MessengerWs.openChatKey = null
        if (MessengerWs.listener === wsListener) MessengerWs.listener = null
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun roundedBg(fill: Int, radiusDp: Int): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = dp(radiusDp).toFloat()
        d.setColor(fill)
        return d
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F3F8F4"))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(10))
            setBackgroundColor(Color.parseColor("#0B6B44"))
        }
        header.addView(TextView(this).apply {
            text = if (isGroup()) groupName.ifEmpty { "مجموعة" } else peer
            textSize = 21f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(Color.WHITE)
        })
        statusText = TextView(this).apply {
            text = "جارٍ الاتصال..."
            textSize = 13f
            setTextColor(Color.parseColor("#BFE3CF"))
        }
        header.addView(statusText)
        if (isGroup()) {
            header.addView(TextView(this).apply {
                text = "الأعضاء — اضغط هنا"
                textSize = 13f
                setTextColor(Color.parseColor("#BFE3CF"))
                setPadding(0, dp(4), 0, 0)
                setOnClickListener { showMembersDialog() }
            })
        }
        root.addView(header)

        scrollView = ScrollView(this)
        messagesContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        scrollView.addView(messagesContainer)
        root.addView(
            scrollView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
            setBackgroundColor(Color.WHITE)
        }
        inputField = EditText(this).apply {
            hint = "اكتب رسالة..."
            textSize = 17f
            setSingleLine(false)
            maxLines = 4
            setTextColor(Color.parseColor("#14231B"))
            background = roundedBg(Color.parseColor("#F3F8F4"), 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val emojiBtn = Button(this).apply {
            text = "😀"
            textSize = 20f
            isAllCaps = false
            background = roundedBg(Color.parseColor("#F3F8F4"), 14)
            setPadding(dp(8), dp(10), dp(8), dp(10))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(0, 0, dp(8), 0)
            layoutParams = lp
            setOnClickListener {
                emojiPanel.visibility = if (emojiPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                if (emojiPanel.visibility == View.VISIBLE) scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
            }
        }
        inputRow.addView(emojiBtn)
        inputRow.addView(inputField)
        val sendBtn = Button(this).apply {
            text = "إرسال"
            textSize = 16f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = roundedBg(Color.parseColor("#0B6B44"), 14)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            lp.setMargins(dp(8), 0, 0, 0)
            layoutParams = lp
            setOnClickListener { onSend() }
        }
        inputRow.addView(sendBtn)
        emojiPanel = buildEmojiPanel()
        root.addView(emojiPanel)
        root.addView(inputRow)

        // مع edge-to-edge (targetSdk 35) لا يكفي adjustResize وحده:
        // الحشوة السفلية = الأكبر بين الكيبورد وشريط تنقل الجهاز، فلا يغطي الشريط
        // زر الإرسال ولا لوحة الإيموجي أبداً، ونمرّر لأسفل الرسائل تلقائياً.
        root.setOnApplyWindowInsetsListener { v, insets ->
            var bottomInset = 0
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                val imeBottom = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom
                val navBottom = insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
                bottomInset = maxOf(imeBottom, navBottom)
            }
            v.setPadding(0, 0, 0, bottomInset)
            v.post { scrollView.fullScroll(View.FOCUS_DOWN) }
            insets
        }

        setContentView(root)
    }

    private fun renderAll() {
        messagesContainer.removeAllViews()
        val messages = if (isGroup()) store.groupMessagesFor(groupId) else store.messagesFor(peer)
        if (messages.isEmpty()) {
            messagesContainer.addView(TextView(this).apply {
                text = "لا رسائل بعد. أرسل أول رسالة!"
                textSize = 16f
                gravity = Gravity.CENTER
                setPadding(0, dp(32), 0, 0)
                setTextColor(Color.parseColor("#64796B"))
            })
            return
        }
        for (m in messages) {
            messagesContainer.addView(bubbleView(m))
        }
        scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
    }

    private fun bubbleView(m: ChatMessage): View {
        val mine = m.from == myUsername
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = if (mine) Gravity.END else Gravity.START
            setPadding(0, dp(3), 0, dp(3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = roundedBg(
                if (mine) Color.parseColor("#0B6B44") else Color.WHITE, 14
            )
            if (!mine) {
                // حدّ نعناعي خفيف لفقاعات الطرف الآخر عبر Stroke في خلفية مرسومة يدوياً
                (background as GradientDrawable).setStroke(dp(1), Color.parseColor("#D8EADD"))
            }
        }
        column.setOnLongClickListener {
            onBubbleLongPress(m, mine)
            true
        }
        if (isGroup() && !mine) {
            column.addView(TextView(this).apply {
                text = m.from
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(Color.parseColor("#0B6B44"))
                setPadding(0, 0, 0, dp(2))
            })
        }
        column.addView(TextView(this).apply {
            text = m.body
            textSize = 17f
            setTextColor(if (mine) Color.WHITE else Color.parseColor("#14231B"))
        })
        val meta = MainActivity.formatTime(m.createdAt) +
            if (mine) (if (m.read) "  ✓✓" else "  ✓") else ""
        column.addView(TextView(this).apply {
            text = meta
            textSize = 11f
            gravity = Gravity.END
            setTextColor(if (mine) Color.parseColor("#BFE3CF") else Color.parseColor("#64796B"))
            setPadding(0, dp(3), 0, 0)
        })
        row.addView(column)
        return row
    }

    private fun onSend() {
        val text = inputField.text.toString().trim()
        if (text.isEmpty()) return
        inputField.text.clear()
        val onErr = { err: String ->
            runOnUiThread {
                inputField.setText(text)
                Toast.makeText(this, err, Toast.LENGTH_LONG).show()
            }
        }
        if (isGroup()) {
            ApiClient.sendGroupMessage(this, groupId, text,
                onOk = { msg ->
                    runOnUiThread {
                        store.insertGroupMessages(groupId, listOf(msg), myUsername)
                        renderAll()
                    }
                },
                onErr = onErr)
        } else {
            ApiClient.sendMessage(this, peer, text,
                onOk = { msg ->
                    runOnUiThread {
                        store.insertMessages(peer, listOf(msg), myUsername)
                        renderAll()
                    }
                },
                onErr = onErr)
        }
    }

    private fun syncFromServer() {
        if (isGroup()) {
            val afterG = store.groupLastServerId(groupId)
            ApiClient.fetchGroupMessages(this, groupId, afterG,
                onOk = { list ->
                    runOnUiThread {
                        if (list.isNotEmpty()) {
                            store.insertGroupMessages(groupId, list, myUsername)
                            renderAll()
                        }
                        markReadNow()
                    }
                },
                onErr = { err ->
                    runOnUiThread { statusText.text = err }
                })
            return
        }
        val after = store.lastServerId(peer)
        ApiClient.fetchMessages(this, peer, after,
            onOk = { list ->
                runOnUiThread {
                    if (list.isNotEmpty()) {
                        store.insertMessages(peer, list, myUsername)
                        renderAll()
                    }
                    markReadNow()
                }
            },
            onErr = { err ->
                runOnUiThread { statusText.text = err }
            })
    }

    private fun markReadNow() {
        if (isGroup()) {
            if (store.countGroupUnread(groupId, myUsername) == 0) return
            store.markGroupIncomingRead(groupId, myUsername)
            ApiClient.markGroupRead(this, groupId,
                onOk = { runOnUiThread { renderAll() } },
                onErr = {})
            return
        }
        if (store.countUnread(peer, myUsername) == 0) return
        store.markIncomingRead(peer, myUsername)
        ApiClient.markRead(this, peer,
            onOk = { runOnUiThread { renderAll() } },
            onErr = {})
    }

    /** لوحة رموز تعبيرية بأقسام كثيرة — الضغط على رمز يُدرجه في حقل الإدخال. */
    private fun buildEmojiPanel(): ScrollView {
        val categories: List<Pair<String, String>> = listOf(
            "وجوه" to "😀 😁 😂 🤣 😊 😍 😘 😎 🤩 🥳 😏 😌 😴 🤤 😜 🤪 😝 🤑 🤗 🤔 🤨 😐 😑 😶 🙄 😒 😔 😕 🙃 🫠 🥲 😢 😭 😤 😡 🥵 🥶 😱 😨 😰 😥 😓 🤯 🥴 😵 🤠",
            "إيماءات اليد" to "👍 👎 👏 🙌 👐 🤲 🤝 👌 🤌 🤏 ✌️ 🤞 🤟 🤘 👈 👉 👆 👇 ☝️ ✋ 🤚 🖐️ 🖖 👋 🤙 💪 🙏 ✍️ 💅 🤳",
            "قلوب ولمعان" to "❤️ 🧡 💛 💚 💙 💜 🖤 🤍 🤎 💔 ❣️ 💕 💞 💓 💗 💖 💘 💝 💟 ⭐ 🔥 ✨ 💯",
            "حيوانات وطبيعة" to "🐶 🐱 🐭 🐹 🐰 🦊 🐻 🐼 🐨 🐯 🦁 🐮 🐷 🐸 🐵 🐔 🐧 🐦 🦆 🦅 🦉 🐝 🐛 🦋 🐌 🐞 🐜 🦟 🦗 🐢 🐍 🦎 🐙 🦑 🦐 🦀 🐠 🐟 🐬 🐳 🌵 🌲 🌴 🌿 ☘️ 🍀 🌹 🌺 🌻 🌷 🌸 💐 🍄 🌍 🌙 ☀️ 🌈 ⚡ 💧 ❄️",
            "طعام وشراب" to "🍎 🍐 🍊 🍋 🍌 🍉 🍇 🍓 🫐 🍒 🍑 🥭 🍍 🥥 🥝 🍅 🍆 🥑 🥦 🥒 🌶️ 🌽 🥕 🧄 🧅 🥔 🍞 🥐 🧀 🍳 🍔 🍟 🍕 🌭 🥪 🌮 🌯 🍿 🍩 🍪 🎂 🍰 🧁 🍫 🍬 🍭 ☕ 🍵 🧃 🥤 🍺 🍷",
            "أشياء ونشاطات" to "📱 💻 ⌚ 📷 💡 🔑 🔨 ⚙️ ✂️ 📌 📎 ✏️ 📝 📚 📖 🔍 🔒 🔓 💰 💳 💎 ⚖️ 🛠️ 🎧 🎮 🎲 🎯 🏆 🥇 ⚽ 🏀 🎾 🚗 🚕 🚌 🚲 ✈️ 🚀 🏠 🏥 🏫 🌉 🎓 💼 📞 💬",
            "أعلام" to "🇮🇶 🇸🇦 🇦🇪 🇰🇼 🇶🇦 🇧🇭 🇴🇲 🇾🇪 🇪🇬 🇯🇴 🇱🇧 🇸🇾 🇲🇦 🇩🇿 🇹🇳 🇱🇾 🇸🇩 🇵🇸 🇺🇸 🇬🇧 🇹🇷 🇮🇷 🇫🇷 🇩🇪 🇨🇳 🇯🇵"
        )
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(10))
            setBackgroundColor(Color.WHITE)
        }
        for ((title, emojis) in categories) {
            container.addView(TextView(this).apply {
                text = title
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(Color.parseColor("#0B6B44"))
                setPadding(0, dp(8), 0, dp(4))
            })
            val grid = GridLayout(this).apply { columnCount = 8 }
            for (e in emojis.trim().split(Regex("\\s+"))) {
                if (e.isEmpty()) continue
                grid.addView(TextView(this).apply {
                    text = e
                    textSize = 24f
                    gravity = Gravity.CENTER
                    setPadding(dp(4), dp(6), dp(4), dp(6))
                    layoutParams = GridLayout.LayoutParams().apply {
                        width = dp(44)
                        height = dp(44)
                    }
                    setOnClickListener {
                        inputField.append(e)
                        inputField.requestFocus()
                    }
                })
            }
            container.addView(grid)
        }
        return ScrollView(this).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(200)
            )
            addView(container)
        }
    }

    private fun onBubbleLongPress(m: ChatMessage, mine: Boolean) {
        val privileged = myRole == "owner" || myRole == "deputy" || myRole == "moderator"
        if (isGroup() && !mine && !privileged) {
            Toast.makeText(this, "لا صلاحية لحذف رسائل الآخرين", Toast.LENGTH_SHORT).show()
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("حذف الرسالة؟")
            .setMessage(m.body)
            .setPositiveButton("حذف") { _, _ ->
                if (isGroup()) {
                    ApiClient.deleteGroupMessage(this, groupId, m.id,
                        onOk = {
                            runOnUiThread {
                                store.deleteLocalGroupMessage(groupId, m.id)
                                renderAll()
                            }
                        },
                        onErr = { err -> runOnUiThread { Toast.makeText(this, err, Toast.LENGTH_LONG).show() } })
                } else {
                    // فردية: حذف من جهازي فقط
                    store.deleteLocalMessage(m.id)
                    renderAll()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun refreshMyRole() {
        ApiClient.fetchGroups(this,
            onOk = { list ->
                runOnUiThread {
                    for (g in list) {
                        store.upsertGroup(g)
                        if (g.id == groupId) myRole = g.myRole
                    }
                }
            },
            onErr = {})
    }

    private fun confirmGroupAction(title: String, message: String, positive: String, action: () -> Unit) {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(positive) { _, _ -> action() }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun afterGroupAction(msg: String) {
        runOnUiThread {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            refreshMyRole()
            showMembersDialog()
        }
    }

    private fun groupActionErr(err: String) {
        runOnUiThread { Toast.makeText(this, err, Toast.LENGTH_LONG).show() }
    }

    private fun showMembersDialog() {
        ApiClient.fetchGroupMembers(this, groupId,
            onOk = { members ->
                runOnUiThread {
                    val labels = members.map { m ->
                        "${m.username} — ${MainActivity.groupRoleLabel(m.role)}" +
                            if (m.username == myUsername) " (أنت)" else ""
                    }.toTypedArray()
                    androidx.appcompat.app.AlertDialog.Builder(this)
                        .setTitle("أعضاء المجموعة (${members.size}) — دورك: ${MainActivity.groupRoleLabel(myRole)}")
                        .setItems(labels) { _, which -> onMemberTap(members[which]) }
                        .setPositiveButton("إضافة عضو") { _, _ -> showAddMemberDialog() }
                        .setNegativeButton("إغلاق", null)
                        .show()
                }
            },
            onErr = { err ->
                runOnUiThread { Toast.makeText(this, err, Toast.LENGTH_LONG).show() }
            })
    }

    private fun onMemberTap(m: GroupMemberInfo) {
        data class Act(val label: String, val run: () -> Unit)
        val acts = ArrayList<Act>()
        val isPrivileged = myRole == "owner" || myRole == "deputy"
        if (m.username == myUsername) {
            if (myRole != "owner") {
                acts.add(Act("مغادرة المجموعة") {
                    confirmGroupAction("مغادرة المجموعة؟", "ستغادر «$groupName» نهائياً.", "مغادرة") {
                        ApiClient.leaveGroup(this, groupId,
                            onOk = { runOnUiThread { store.deleteGroupLocal(groupId); finish() } },
                            onErr = { err -> groupActionErr(err) })
                    }
                })
            }
        } else if (m.role != "owner") {
            if (myRole == "owner") {
                if (m.role != "deputy") {
                    acts.add(Act("تعيينه وكيلاً للمجموعة") {
                        ApiClient.setGroupMemberRole(this, groupId, m.username, "deputy",
                            onOk = { afterGroupAction("صار ${m.username} وكيل المجموعة (الوكيل السابق صار مشرفاً إن وجد)") },
                            onErr = { err -> groupActionErr(err) })
                    })
                }
                acts.add(Act("نقل ملكية المجموعة له") {
                    confirmGroupAction("نقل الملكية؟", "سيصبح ${m.username} منشئ/مالك المجموعة، وتصبح أنت الوكيل. هذا الإجراء لمنشئ المجموعة فقط.", "نقل الملكية") {
                        ApiClient.transferGroupOwner(this, groupId, m.username,
                            onOk = { afterGroupAction("نُقلت ملكية المجموعة إلى ${m.username} — دورك الآن: وكيل") },
                            onErr = { err -> groupActionErr(err) })
                    }
                })
            }
            if (isPrivileged) {
                when (m.role) {
                    "moderator" -> acts.add(Act("إزالة الإشراف عنه") {
                        ApiClient.setGroupMemberRole(this, groupId, m.username, "member",
                            onOk = { afterGroupAction("أُزيل الإشراف عن ${m.username}") },
                            onErr = { err -> groupActionErr(err) })
                    })
                    "member" -> acts.add(Act("تعيينه مشرفاً") {
                        ApiClient.setGroupMemberRole(this, groupId, m.username, "moderator",
                            onOk = { afterGroupAction("صار ${m.username} مشرفاً") },
                            onErr = { err -> groupActionErr(err) })
                    })
                    "deputy" -> if (myRole == "owner") {
                        acts.add(Act("إزالة الوكالة عنه") {
                            ApiClient.setGroupMemberRole(this, groupId, m.username, "member",
                                onOk = { afterGroupAction("أُزيلت الوكالة عن ${m.username}") },
                                onErr = { err -> groupActionErr(err) })
                        })
                    }
                }
                acts.add(Act("طرده من المجموعة") {
                    confirmGroupAction("طرد ${m.username}؟", "سيُزال من المجموعة فوراً ولن يرى رسائلها الجديدة.", "طرد") {
                        ApiClient.removeGroupMember(this, groupId, m.username,
                            onOk = { afterGroupAction("طُرد ${m.username} من المجموعة") },
                            onErr = { err -> groupActionErr(err) })
                    }
                })
            } else if (myRole == "moderator" && m.role == "member") {
                acts.add(Act("طرده من المجموعة") {
                    confirmGroupAction("طرد ${m.username}؟", "سيُزال من المجموعة فوراً.", "طرد") {
                        ApiClient.removeGroupMember(this, groupId, m.username,
                            onOk = { afterGroupAction("طُرد ${m.username} من المجموعة") },
                            onErr = { err -> groupActionErr(err) })
                    }
                })
            }
        }
        if (acts.isEmpty()) {
            Toast.makeText(this, "لا إجراءات متاحة لهذا العضو بدورك الحالي", Toast.LENGTH_SHORT).show()
            return
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("${m.username} — ${MainActivity.groupRoleLabel(m.role)}")
            .setItems(acts.map { it.label }.toTypedArray()) { _, which -> acts[which].run() }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showAddMemberDialog() {
        val input = EditText(this).apply {
            hint = "اسم المستخدم أو البريد أو رقم الهاتف"
            textSize = 17f
            setSingleLine(true)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("إضافة عضو")
            .setView(input)
            .setPositiveButton("إضافة") { _, _ ->
                val identifier = input.text.toString().trim()
                if (identifier.isEmpty()) return@setPositiveButton
                ApiClient.addGroupMember(this, groupId, identifier,
                    onOk = { members ->
                        runOnUiThread {
                            store.upsertGroup(GroupInfo(groupId, groupName.ifEmpty { "مجموعة" }, "", 0L, 0, members.size))
                            Toast.makeText(this, "أُضيف العضو (${members.size} عضواً)", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onErr = { err ->
                        runOnUiThread { Toast.makeText(this, err, Toast.LENGTH_LONG).show() }
                    })
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }
}
