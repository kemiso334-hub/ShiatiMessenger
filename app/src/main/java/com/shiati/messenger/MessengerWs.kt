package com.shiati.messenger

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * اتصال WebSocket حي واحد للتطبيق: يستقبل الرسائل فوراً ويعيد الاتصال
 * تلقائياً بتراجع أسي ما دام المستخدم مسجلاً. يخزن الرسائل محلياً،
 * يبلّغ الشاشة الأمامية الحالية، وينشر إشعاراً محلياً عند وصول رسالة
 * لمحادثة غير مفتوحة الآن (ما دام التطبيق حياً في الذاكرة).
 */
object MessengerWs {
    interface Listener {
        fun onNewMessage(message: ChatMessage) {}
        fun onGroupMessage(message: ChatMessage) {}
        fun onPeerRead(peer: String) {}
        fun onGroupRead(groupId: Long, from: String) {}
        fun onGroupDeleted(groupId: Long) {}
        fun onGroupRemoved(groupId: Long, username: String) {}
        fun onGroupRoleChanged(groupId: Long, username: String, role: String) {}
        fun onGroupMessageDeleted(groupId: Long, messageId: Long) {}
        fun onConnectionChanged(connected: Boolean) {}
    }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var shouldStayConnected = false
    @Volatile private var myUsername: String? = null
    @Volatile var listener: Listener? = null

    /** مفتاح المحادثة المفتوحة الآن: "dm:<peer>" أو "group:<id>" أو null. */
    @Volatile var openChatKey: String? = null
    @Volatile var appInForeground: Boolean = false

    private var store: MessengerStore? = null
    private var storeUser: String? = null
    private var appContext: Context? = null
    private val notifIdSeq = AtomicLong(5000)

    fun connect(context: Context) {
        val app = context.applicationContext
        appContext = app
        myUsername = SessionStore.username(app)
        // لكل حساب مخزن منفصل: إن تغيّر الحساب أغلق مخزن السابق وافتح مخزن الجديد
        if (store == null || storeUser != (myUsername ?: "")) {
            try { store?.close() } catch (ignored: Exception) {}
            store = MessengerStore(app)
            storeUser = myUsername ?: ""
        }
        shouldStayConnected = SessionStore.isLoggedIn(app)
        if (!shouldStayConnected) return
        if (socket != null) return
        // خدمة أمامية تُبقي الاتصال حياً في الخلفية (تُوقف عند الخروج)
        try { MessengerService.start(app) } catch (ignored: Exception) {}
        Thread { connectLoop(app) }.start()
    }

    fun disconnect() {
        shouldStayConnected = false
        try { socket?.close(1000, "logout") } catch (ignored: Exception) {}
        socket = null
        appContext?.let { try { MessengerService.stop(it) } catch (ignored: Exception) {} }
    }

    private fun connectLoop(app: Context) {
        var backoffMs = 1000L
        while (shouldStayConnected) {
            val token = SessionStore.token(app)
            if (token.isNullOrEmpty()) break
            try {
                val request = Request.Builder().url(ApiClient.wsUrl(app)).build()
                val myName = myUsername ?: ""
                val closedLatch = CountDownLatch(1)
                val ws = client.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        socket = webSocket
                        backoffMs = 1000L
                        listener?.onConnectionChanged(true)
                        // ملحوظة: لا نُغلق المزلاج هنا — يبقى الاتصال حياً حتى
                        // يغلق الخادم أو ينقطع فعلاً (إصلاح تأخير الرسائل داخل المحادثة)
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        try {
                            val json = JSONObject(text)
                            when (json.optString("type")) {
                                "message" -> {
                                    val o = json.optJSONObject("message") ?: return
                                    val msg = parseWsMessage(o)
                                    val peer = if (msg.from == myName) msg.to else msg.from
                                    val storeRef = store ?: return
                                    if (msg.groupId != null) {
                                        storeRef.insertGroupMessages(msg.groupId, listOf(msg), myName)
                                        listener?.onGroupMessage(msg)
                                        notifyIfNeeded(app, msg, "group:" + msg.groupId)
                                    } else {
                                        storeRef.insertMessages(peer, listOf(msg), myName)
                                        listener?.onNewMessage(msg)
                                        notifyIfNeeded(app, msg, "dm:$peer")
                                    }
                                }
                                "read" -> {
                                    val from = json.optString("from")
                                    if (from.isNotEmpty()) {
                                        store?.markOutgoingRead(from, myName)
                                        listener?.onPeerRead(from)
                                    }
                                }
                                "group_deleted" -> {
                                    val gid = json.optLong("groupId")
                                    if (gid != 0L) {
                                        store?.deleteGroupLocal(gid)
                                        listener?.onGroupDeleted(gid)
                                    }
                                }
                                "group_member_removed" -> {
                                    val gid = json.optLong("groupId")
                                    val uname = json.optString("username")
                                    if (gid != 0L && uname.isNotEmpty()) {
                                        if (uname == myName) store?.deleteGroupLocal(gid)
                                        listener?.onGroupRemoved(gid, uname)
                                    }
                                }
                                "group_role_changed" -> {
                                    val gid = json.optLong("groupId")
                                    val uname = json.optString("username")
                                    val role = json.optString("role")
                                    if (gid != 0L && uname.isNotEmpty()) {
                                        if (uname == myName) store?.setGroupMyRole(gid, role)
                                        listener?.onGroupRoleChanged(gid, uname, role)
                                    }
                                }
                                "group_owner_transferred" -> {
                                    val gid = json.optLong("groupId")
                                    val from = json.optString("from")
                                    val to = json.optString("to")
                                    if (gid != 0L) {
                                        if (to == myName) store?.setGroupMyRole(gid, "owner")
                                        if (from == myName) store?.setGroupMyRole(gid, "deputy")
                                        listener?.onGroupRoleChanged(gid, to, "owner")
                                        listener?.onGroupRoleChanged(gid, from, "deputy")
                                    }
                                }
                                "group_message_deleted" -> {
                                    val gid = json.optLong("groupId")
                                    val mid = json.optLong("messageId")
                                    if (gid != 0L && mid != 0L) {
                                        store?.deleteLocalGroupMessage(gid, mid)
                                        listener?.onGroupMessageDeleted(gid, mid)
                                    }
                                }
                                "group_read" -> {
                                    val gid = json.optLong("groupId")
                                    val from = json.optString("from")
                                    if (gid != 0L && from.isNotEmpty()) {
                                        store?.markGroupOutgoingRead(gid, myName)
                                        listener?.onGroupRead(gid, from)
                                    }
                                }
                            }
                        } catch (ignored: Exception) {}
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        listener?.onConnectionChanged(false)
                        closedLatch.countDown()
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        listener?.onConnectionChanged(false)
                        closedLatch.countDown()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        listener?.onConnectionChanged(false)
                        closedLatch.countDown()
                    }
                })
                socket = ws
                closedLatch.await()
                try { ws.close(1000, "done") } catch (ignored: Exception) {}
                if (socket === ws) socket = null
            } catch (ignored: Exception) {
            }
            if (!shouldStayConnected) break
            try {
                Thread.sleep(backoffMs)
            } catch (ignored: InterruptedException) {
                break
            }
            backoffMs = (backoffMs * 2).coerceAtMost(30000L)
        }
    }

    private fun parseWsMessage(o: JSONObject): ChatMessage {
        val gid = if (o.has("groupId") && !o.isNull("groupId")) o.optLong("groupId") else null
        return ChatMessage(
            id = o.optLong("id"),
            from = o.optString("from"),
            to = o.optString("to"),
            body = o.optString("body"),
            createdAt = o.optLong("created_at"),
            read = o.optBoolean("read"),
            groupId = gid,
            groupName = if (o.has("groupName") && !o.isNull("groupName")) o.optString("groupName") else null
        )
    }

    // ---------- إشعارات محلية عند وصول رسالة لمحادثة غير مفتوحة ----------

    private fun notifyIfNeeded(app: Context, msg: ChatMessage, chatKey: String) {
        if (msg.from == myUsername) return // رسالتي أنا لا تُشعَر
        if (appInForeground && openChatKey == chatKey) return // أقرأها الآن على الشاشة
        try {
            ensureChannel(app)
            val intent = Intent(app, ChatActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                if (msg.groupId != null) {
                    putExtra("groupId", msg.groupId)
                    putExtra("groupName", msg.groupName ?: "")
                } else {
                    putExtra("peer", msg.from)
                }
            }
            val pending = PendingIntent.getActivity(
                app, (msg.groupId ?: 0).toInt() * 31 + msg.from.hashCode(),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val title = if (msg.groupId != null) (msg.groupName ?: "مجموعة") else msg.from
            val text = if (msg.groupId != null) "${msg.from}: ${msg.body}" else msg.body
            val notification = NotificationCompat.Builder(app, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.sym_action_chat)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pending)
                .build()
            val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(notifIdSeq.incrementAndGet().toInt(), notification)
        } catch (ignored: Exception) {}
    }

    fun ensureChannel(app: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID, "رسائل ماسنجر شيعتي", NotificationManager.IMPORTANCE_HIGH
                )
                channel.description = "إشعارات الرسائل الجديدة"
                manager.createNotificationChannel(channel)
            }
        }
    }

    const val CHANNEL_ID = "messages"
}
