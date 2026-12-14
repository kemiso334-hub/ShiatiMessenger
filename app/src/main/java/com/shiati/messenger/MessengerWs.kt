package com.shiati.messenger

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * اتصال WebSocket حي واحد للتطبيق: يستقبل الرسائل فوراً ويعيد الاتصال
 * تلقائياً بتراجع أسي ما دام المستخدم مسجلاً. يخزن الرسائل محلياً
 * ويبلّغ الشاشة الأمامية الحالية عبر Listener.
 */
object MessengerWs {
    interface Listener {
        fun onNewMessage(message: ChatMessage)
        fun onPeerRead(peer: String)
        fun onConnectionChanged(connected: Boolean)
    }

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var shouldStayConnected = false
    @Volatile private var myUsername: String? = null
    private var store: MessengerStore? = null
    private var reconnectThread: Thread? = null

    @Volatile var listener: Listener? = null

    fun connect(context: Context) {
        val app = context.applicationContext
        myUsername = SessionStore.username(app)
        if (store == null) store = MessengerStore(app)
        shouldStayConnected = SessionStore.isLoggedIn(app)
        if (!shouldStayConnected) return
        if (socket != null) return
        Thread { connectLoop(app) }.start()
    }

    fun disconnect() {
        shouldStayConnected = false
        try { socket?.close(1000, "logout") } catch (ignored: Exception) {}
        socket = null
    }

    private fun connectLoop(app: Context) {
        var backoffMs = 1000L
        while (shouldStayConnected) {
            val token = SessionStore.token(app)
            if (token.isNullOrEmpty()) break
            try {
                val request = Request.Builder().url(ApiClient.wsUrl(app)).build()
                val myName = myUsername ?: ""
                val latch = java.util.concurrent.CountDownLatch(1)
                val ws = client.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        socket = webSocket
                        backoffMs = 1000L
                        listener?.onConnectionChanged(true)
                        latch.countDown()
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        try {
                            val json = JSONObject(text)
                            when (json.optString("type")) {
                                "message" -> {
                                    val o = json.optJSONObject("message") ?: return
                                    val msg = ChatMessage(
                                        id = o.optLong("id"),
                                        from = o.optString("from"),
                                        to = o.optString("to"),
                                        body = o.optString("body"),
                                        createdAt = o.optLong("created_at"),
                                        read = o.optBoolean("read")
                                    )
                                    val peer = if (msg.from == myName) msg.to else msg.from
                                    store?.insertMessages(peer, listOf(msg), myName)
                                    listener?.onNewMessage(msg)
                                }
                                "read" -> {
                                    val from = json.optString("from")
                                    if (from.isNotEmpty()) {
                                        store?.markOutgoingRead(from, myName)
                                        listener?.onPeerRead(from)
                                    }
                                }
                            }
                        } catch (ignored: Exception) {}
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        listener?.onConnectionChanged(false)
                        latch.countDown()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        listener?.onConnectionChanged(false)
                        latch.countDown()
                    }
                })
                socket = ws
                latch.await()
                try { ws.close(1000, "done") } catch (ignored: Exception) {}
                socket = null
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
}
