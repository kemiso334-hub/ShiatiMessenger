package com.shiati.messenger

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** حفظ الجلسة محلياً (الرمز واسم المستخدم وعنوان الخادم). */
object SessionStore {
    private const val PREFS = "messenger_prefs"
    private const val KEY_TOKEN = "token"
    private const val KEY_USERNAME = "username"
    private const val KEY_ROLE = "role"
    private const val KEY_BASE_URL = "server_url"
    const val DEFAULT_BASE_URL = "https://shiati-messenger.shiati-messenger.workers.dev"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun save(context: Context, token: String, username: String, baseUrl: String, role: String = "user") {
        // الخادم ثابت داخل التطبيق ولا يتغير بتعديل الحقل أو بيانات قديمة.
        prefs(context).edit()
            .putString(KEY_TOKEN, token)
            .putString(KEY_USERNAME, username)
            .putString(KEY_ROLE, role)
            .putString(KEY_BASE_URL, DEFAULT_BASE_URL)
            .apply()
    }

    fun role(context: Context): String = prefs(context).getString(KEY_ROLE, "user") ?: "user"
    fun isOwner(context: Context): Boolean = role(context) == "owner"

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    fun token(context: Context): String? = prefs(context).getString(KEY_TOKEN, null)
    fun username(context: Context): String? = prefs(context).getString(KEY_USERNAME, null)
    fun baseUrl(context: Context): String = DEFAULT_BASE_URL

    fun isLoggedIn(context: Context): Boolean =
        !token(context).isNullOrEmpty() &&
            prefs(context).getString(KEY_BASE_URL, null) == DEFAULT_BASE_URL
}

data class Conversation(
    val username: String,
    val lastBody: String,
    val lastAt: Long,
    val unread: Int
)

data class GroupInfo(
    val id: Long,
    val name: String,
    val lastBody: String,
    val lastAt: Long,
    val unread: Int,
    val memberCount: Int,
    val myRole: String = "member"
)

/** عضو مجموعة مع دوره: owner (المنشئ) / deputy (وكيل) / moderator (مشرف) / member. */
data class GroupMemberInfo(
    val username: String,
    val email: String = "",
    val phone: String = "",
    val role: String = "member"
)

data class AdminUser(
    val id: Long,
    val username: String,
    val email: String,
    val phone: String,
    val role: String,
    val status: String,
    val contactVerified: Boolean,
    val createdAt: Long,
    val groupsCount: Int,
    val messagesCount: Int
) {
    val isOwner: Boolean get() = role == "owner"
    val isBanned: Boolean get() = status == "banned"
}

data class AdminGroup(
    val id: Long,
    val name: String,
    val creatorName: String,
    val createdAt: Long,
    val memberCount: Int,
    val messageCount: Int,
    val lastBody: String,
    val lastAt: Long
)

data class ChatMessage(
    val id: Long,
    val from: String,
    val to: String,
    val body: String,
    val createdAt: Long,
    val read: Boolean,
    val groupId: Long? = null,
    val groupName: String? = null
)

/** عميل API: مصادقة ومحادثات ومجموعات ورسائل عبر OkHttp مع ردات JSON. */
object ApiClient {
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private val JSON_MEDIA = "application/json".toMediaType()

    interface AuthCallback {
        fun onSuccess(token: String, username: String, role: String)
        fun onError(message: String)
    }

    fun register(baseUrl: String, identifier: String, password: String, cb: AuthCallback) {
        postAuth(baseUrl, "/api/register", identifier, password, cb)
    }

    fun login(baseUrl: String, identifier: String, password: String, cb: AuthCallback) {
        postAuth(baseUrl, "/api/login", identifier, password, cb)
    }

    private fun postAuth(baseUrl: String, path: String, identifier: String, password: String, cb: AuthCallback) {
        val body = JSONObject()
            .put("identifier", identifier)
            .put("username", identifier)
            .put("password", password)
            .toString()
        request("POST", baseUrl, path, body, null,
            onOk = { json ->
                try {
                    cb.onSuccess(json.getString("token"), json.getString("username"), json.optString("role", "user"))
                } catch (e: Exception) {
                    cb.onError("رد غير صالح من الخادم")
                }
            },
            onErr = { msg -> cb.onError(msg) })
    }

    fun searchUsers(context: Context, query: String,
                    onOk: (List<String>) -> Unit, onErr: (String) -> Unit) {
        val encoded = java.net.URLEncoder.encode(query, "UTF-8")
        get(context, "/api/users?q=$encoded",
            onOk = { json ->
                val arr = json.optJSONArray("users") ?: JSONArray()
                val out = ArrayList<String>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val u = o.optString("username")
                    if (u.isNotEmpty()) out.add(u)
                }
                onOk(out)
            },
            onErr = onErr)
    }

    fun fetchConversations(context: Context,
                           onOk: (List<Conversation>) -> Unit, onErr: (String) -> Unit) {
        get(context, "/api/conversations",
            onOk = { json ->
                val arr = json.optJSONArray("conversations") ?: JSONArray()
                val out = ArrayList<Conversation>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out.add(
                        Conversation(
                            username = o.optString("username"),
                            lastBody = o.optString("last_body"),
                            lastAt = o.optLong("last_at"),
                            unread = o.optInt("unread")
                        )
                    )
                }
                onOk(out)
            },
            onErr = onErr)
    }

    fun fetchMessages(context: Context, peer: String, afterId: Long,
                      onOk: (List<ChatMessage>) -> Unit, onErr: (String) -> Unit) {
        val encPeer = java.net.URLEncoder.encode(peer, "UTF-8")
        get(context, "/api/messages?user=$encPeer&after=$afterId&limit=200",
            onOk = { json -> onOk(parseMessages(json)) },
            onErr = onErr)
    }

    fun sendMessage(context: Context, to: String, body: String,
                    onOk: (ChatMessage) -> Unit, onErr: (String) -> Unit) {
        val payload = JSONObject().put("to", to).put("body", body).toString()
        request("POST", SessionStore.baseUrl(context), "/api/messages", payload, SessionStore.token(context),
            onOk = { json ->
                try {
                    onOk(parseMessage(json))
                } catch (e: Exception) {
                    onErr("رد غير صالح من الخادم")
                }
            },
            onErr = onErr)
    }

    fun markRead(context: Context, from: String,
                 onOk: () -> Unit, onErr: (String) -> Unit) {
        val payload = JSONObject().put("from", from).toString()
        request("POST", SessionStore.baseUrl(context), "/api/messages/read", payload, SessionStore.token(context),
            onOk = { onOk() },
            onErr = onErr)
    }

    // ---------- المجموعات ----------

    fun fetchGroups(context: Context,
                    onOk: (List<GroupInfo>) -> Unit, onErr: (String) -> Unit) {
        get(context, "/api/groups",
            onOk = { json ->
                val arr = json.optJSONArray("groups") ?: JSONArray()
                val out = ArrayList<GroupInfo>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out.add(
                        GroupInfo(
                            id = o.optLong("id"),
                            name = o.optString("name"),
                            lastBody = if (o.isNull("last_body")) "" else o.optString("last_body"),
                            lastAt = o.optLong("last_at"),
                            unread = o.optInt("unread"),
                            memberCount = o.optInt("member_count"),
                            myRole = o.optString("my_role", "member")
                        )
                    )
                }
                onOk(out)
            },
            onErr = onErr)
    }

    fun createGroup(context: Context, name: String, members: List<String>,
                    onOk: (Long, String) -> Unit, onErr: (String) -> Unit) {
        val payload = JSONObject()
            .put("name", name)
            .put("members", JSONArray(members))
            .toString()
        request("POST", SessionStore.baseUrl(context), "/api/groups", payload, SessionStore.token(context),
            onOk = { json ->
                try {
                    onOk(json.getLong("id"), json.getString("name"))
                } catch (e: Exception) {
                    onErr("رد غير صالح من الخادم")
                }
            },
            onErr = onErr)
    }

    fun fetchGroupMembers(context: Context, groupId: Long,
                          onOk: (List<GroupMemberInfo>) -> Unit, onErr: (String) -> Unit) {
        get(context, "/api/groups/$groupId/members",
            onOk = { json ->
                val arr = json.optJSONArray("members") ?: JSONArray()
                val out = ArrayList<GroupMemberInfo>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val u = o.optString("username")
                    if (u.isNotEmpty()) {
                        out.add(
                            GroupMemberInfo(
                                username = u,
                                email = if (o.isNull("email")) "" else o.optString("email"),
                                phone = if (o.isNull("phone")) "" else o.optString("phone"),
                                role = o.optString("role", "member")
                            )
                        )
                    }
                }
                onOk(out)
            },
            onErr = onErr)
    }

    private fun groupAction(context: Context, path: String, payload: JSONObject,
                            onOk: () -> Unit, onErr: (String) -> Unit) {
        request("POST", SessionStore.baseUrl(context), path, payload.toString(), SessionStore.token(context),
            onOk = { onOk() },
            onErr = onErr)
    }

    fun deleteGroupMessage(context: Context, groupId: Long, messageId: Long,
                           onOk: () -> Unit, onErr: (String) -> Unit) {
        groupAction(context, "/api/groups/$groupId/messages/$messageId/delete", JSONObject(), onOk, onErr)
    }

    fun setGroupMemberRole(context: Context, groupId: Long, username: String, role: String,
                           onOk: () -> Unit, onErr: (String) -> Unit) {
        groupAction(context, "/api/groups/$groupId/role",
            JSONObject().put("username", username).put("role", role), onOk, onErr)
    }

    fun transferGroupOwner(context: Context, groupId: Long, username: String,
                           onOk: () -> Unit, onErr: (String) -> Unit) {
        groupAction(context, "/api/groups/$groupId/transfer-owner",
            JSONObject().put("username", username), onOk, onErr)
    }

    fun removeGroupMember(context: Context, groupId: Long, username: String,
                          onOk: () -> Unit, onErr: (String) -> Unit) {
        groupAction(context, "/api/groups/$groupId/remove-member",
            JSONObject().put("username", username), onOk, onErr)
    }

    fun leaveGroup(context: Context, groupId: Long,
                   onOk: () -> Unit, onErr: (String) -> Unit) {
        groupAction(context, "/api/groups/$groupId/leave", JSONObject(), onOk, onErr)
    }

    fun deleteGroup(context: Context, groupId: Long,
                    onOk: () -> Unit, onErr: (String) -> Unit) {
        groupAction(context, "/api/groups/$groupId/delete", JSONObject(), onOk, onErr)
    }

    fun addGroupMember(context: Context, groupId: Long, username: String,
                       onOk: (List<String>) -> Unit, onErr: (String) -> Unit) {
        val payload = JSONObject().put("username", username).toString()
        request("POST", SessionStore.baseUrl(context), "/api/groups/$groupId/members", payload, SessionStore.token(context),
            onOk = { json ->
                val arr = json.optJSONArray("members") ?: JSONArray()
                val out = ArrayList<String>()
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i)
                    if (u.isNotEmpty()) out.add(u)
                }
                onOk(out)
            },
            onErr = onErr)
    }

    fun fetchGroupMessages(context: Context, groupId: Long, afterId: Long,
                           onOk: (List<ChatMessage>) -> Unit, onErr: (String) -> Unit) {
        get(context, "/api/groups/$groupId/messages?after=$afterId&limit=200",
            onOk = { json -> onOk(parseMessages(json)) },
            onErr = onErr)
    }

    fun sendGroupMessage(context: Context, groupId: Long, body: String,
                         onOk: (ChatMessage) -> Unit, onErr: (String) -> Unit) {
        val payload = JSONObject().put("body", body).toString()
        request("POST", SessionStore.baseUrl(context), "/api/groups/$groupId/messages", payload, SessionStore.token(context),
            onOk = { json ->
                try {
                    onOk(parseMessage(json))
                } catch (e: Exception) {
                    onErr("رد غير صالح من الخادم")
                }
            },
            onErr = onErr)
    }

    fun markGroupRead(context: Context, groupId: Long,
                      onOk: () -> Unit, onErr: (String) -> Unit) {
        val payload = JSONObject().toString()
        request("POST", SessionStore.baseUrl(context), "/api/groups/$groupId/read", payload, SessionStore.token(context),
            onOk = { onOk() },
            onErr = onErr)
    }

    private fun parseMessages(json: JSONObject): List<ChatMessage> {
        val arr = json.optJSONArray("messages") ?: JSONArray()
        val out = ArrayList<ChatMessage>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(parseMessage(o))
        }
        return out
    }

    private fun parseMessage(o: JSONObject): ChatMessage {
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

    private fun get(context: Context, path: String,
                    onOk: (JSONObject) -> Unit, onErr: (String) -> Unit) {
        request("GET", SessionStore.baseUrl(context), path, null, SessionStore.token(context), onOk, onErr)
    }

    private fun request(method: String, baseUrl: String, path: String, bodyJson: String?,
                        token: String?, onOk: (JSONObject) -> Unit, onErr: (String) -> Unit) {
        val builder = Request.Builder().url(baseUrl.trimEnd('/') + path)
        if (token != null) builder.header("Authorization", "Bearer $token")
        if (method == "POST") {
            builder.post((bodyJson ?: "{}").toRequestBody(JSON_MEDIA))
        }
        client.newCall(builder.build()).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                onErr("تعذر الاتصال بالخادم")
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                val text = response.body?.string() ?: ""
                if (response.isSuccessful) {
                    try {
                        onOk(JSONObject(text))
                    } catch (e: Exception) {
                        onErr("رد غير صالح من الخادم")
                    }
                } else {
                    val code = try { JSONObject(text).optString("error", "") } catch (e: Exception) { "" }
                    onErr(
                        when (code) {
                            "unauthorized" -> "انتهت الجلسة، سجّل الدخول من جديد"
                            "user_not_found" -> "المستخدم غير موجود"
                            "invalid_message" -> "رسالة غير صالحة"
                            "message_too_long" -> "الرسالة طويلة جداً"
                            "cannot_message_self" -> "لا يمكنك مراسلة نفسك"
                            "invalid_username" -> "اسم مستخدم غير صالح (3–20 حرفاً أو رقماً أو شرطة سفلية)"
                            "invalid_email" -> "بريد إلكتروني غير صالح"
                            "invalid_phone" -> "رقم هاتف غير صالح"
                            "email_taken" -> "هذا البريد مسجل مسبقاً"
                            "phone_taken" -> "هذا الرقم مسجل مسبقاً"
                            "wrong_current_password" -> "كلمة المرور الحالية خاطئة"
                            "password_too_short" -> "كلمة المرور قصيرة (6 أحرف على الأقل)"
                            "app_disabled" -> "التطبيق متوقف حالياً من إدارة التطبيق"
                            "banned" -> "هذا الحساب محظور من المالك"
                            "email_or_phone_required" -> "التسجيل يتطلب بريداً إلكترونياً أو رقم هاتف"
                            "forbidden_admin" -> "لوحة المالك للمالك فقط"
                            "cannot_ban_self" -> "لا يمكنك حظر نفسك"
                            "cannot_ban_owner" -> "لا يمكن حظر المالك"
                            "forbidden_role" -> "ليست لديك صلاحية لهذا الإجراء في المجموعة"
                            "not_group_owner" -> "نقل الملكية لمنشئ المجموعة فقط"
                            "cannot_change_owner_role" -> "لا يمكن تغيير دور منشئ المجموعة"
                            "cannot_remove_owner" -> "لا يمكن طرد منشئ المجموعة"
                            "owner_cannot_leave" -> "المالك لا يغادر: انقل الملكية أولاً أو احذف المجموعة"
                            "target_not_member" -> "هذا الشخص ليس عضواً في المجموعة"
                            "invalid_role" -> "دور غير صالح"
                            "message_not_found" -> "الرسالة غير موجودة"
                            "group_not_found" -> "المجموعة غير موجودة"
                            "not_group_member" -> "لست عضواً في هذه المجموعة"
                            "invalid_group_name" -> "اسم مجموعة غير صالح"
                            else -> "خطأ من الخادم (رمز " + response.code + ")"
                        }
                    )
                }
            }
        })
    }

    // ---------- لوحة المالك (Owner) ----------

    fun adminUsers(context: Context,
                   onOk: (List<AdminUser>) -> Unit, onErr: (String) -> Unit) {
        get(context, "/api/admin/users",
            onOk = { json ->
                val arr = json.optJSONArray("users") ?: JSONArray()
                val out = ArrayList<AdminUser>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out.add(
                        AdminUser(
                            id = o.optLong("id"),
                            username = o.optString("username"),
                            email = if (o.isNull("email")) "" else o.optString("email"),
                            phone = if (o.isNull("phone")) "" else o.optString("phone"),
                            role = o.optString("role", "user"),
                            status = o.optString("status", "active"),
                            contactVerified = o.optBoolean("contact_verified"),
                            createdAt = o.optLong("created_at"),
                            groupsCount = o.optInt("groups_count"),
                            messagesCount = o.optInt("messages_count")
                        )
                    )
                }
                onOk(out)
            },
            onErr = onErr)
    }

    fun adminSetBan(context: Context, userId: Long, banned: Boolean,
                    onOk: () -> Unit, onErr: (String) -> Unit) {
        val path = "/api/admin/users/$userId/" + if (banned) "ban" else "unban"
        request("POST", SessionStore.baseUrl(context), path, "{}", SessionStore.token(context),
            onOk = { onOk() },
            onErr = onErr)
    }

    fun adminGroups(context: Context,
                    onOk: (List<AdminGroup>) -> Unit, onErr: (String) -> Unit) {
        get(context, "/api/admin/groups",
            onOk = { json ->
                val arr = json.optJSONArray("groups") ?: JSONArray()
                val out = ArrayList<AdminGroup>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    out.add(
                        AdminGroup(
                            id = o.optLong("id"),
                            name = o.optString("name"),
                            creatorName = if (o.isNull("creator_name")) "" else o.optString("creator_name"),
                            createdAt = o.optLong("created_at"),
                            memberCount = o.optInt("member_count"),
                            messageCount = o.optInt("message_count"),
                            lastBody = if (o.isNull("last_body")) "" else o.optString("last_body"),
                            lastAt = o.optLong("last_at")
                        )
                    )
                }
                onOk(out)
            },
            onErr = onErr)
    }

    fun adminGroupMessages(context: Context, groupId: Long,
                           onOk: (List<ChatMessage>) -> Unit, onErr: (String) -> Unit) {
        get(context, "/api/admin/groups/$groupId/messages?after=0&limit=200",
            onOk = { json -> onOk(parseMessages(json)) },
            onErr = onErr)
    }

    /** حالة التطبيق العامة من السيرفر (بلا دخول): false = موقوف من المالك عن الجميع. */
    fun appStatus(context: Context, onOk: (Boolean) -> Unit, onErr: (String) -> Unit) {
        get(context, "/api/app-status",
            onOk = { json -> onOk(json.optBoolean("enabled", true)) },
            onErr = onErr)
    }

    fun adminSetAppEnabled(context: Context, enabled: Boolean,
                           onOk: () -> Unit, onErr: (String) -> Unit) {
        val payload = JSONObject().put("enabled", enabled).toString()
        request("POST", SessionStore.baseUrl(context), "/api/admin/app", payload, SessionStore.token(context),
            onOk = { onOk() },
            onErr = onErr)
    }

    fun changePassword(context: Context, current: String, next: String,
                       onOk: () -> Unit, onErr: (String) -> Unit) {
        val payload = JSONObject()
            .put("current_password", current)
            .put("new_password", next)
            .toString()
        request("POST", SessionStore.baseUrl(context), "/api/change-password", payload, SessionStore.token(context),
            onOk = { onOk() },
            onErr = onErr)
    }

    // ---------- فحص التحديثات عبر GitHub Releases ----------

    fun currentAppVersion(context: Context): String {
        return try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0.0"
        } catch (e: Exception) {
            "0.0"
        }
    }

    fun isNewerVersion(latest: String, current: String): Boolean {
        fun parts(v: String) = v.trim().trimStart('v', 'V').split('.').map { it.toIntOrNull() ?: 0 }
        val a = parts(latest); val b = parts(current)
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val av = a.getOrElse(i) { 0 }; val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av > bv
        }
        return false
    }

    /** يجلب آخر إصدار منشور. onResult(version بلا v، رابط تحميل APK أو صفحة الإصدار) أو null عند الفشل. */
    fun fetchLatestRelease(onResult: (Pair<String, String>?) -> Unit) {
        try {
            val req = Request.Builder()
                .url("https://api.github.com/repos/kemiso334-hub/ShiatiMessenger/releases/latest")
                .header("Accept", "application/vnd.github+json")
                .header("User-Agent", "ShiatiMessenger")
                .build()
            client.newCall(req).enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    onResult(null)
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    try {
                        val text = response.body?.string() ?: ""
                        if (!response.isSuccessful) { onResult(null); return }
                        val json = JSONObject(text)
                        val tag = json.optString("tag_name").trim().trimStart('v', 'V')
                        var downloadUrl = json.optString("html_url", "")
                        val assets = json.optJSONArray("assets")
                        if (assets != null) {
                            for (i in 0 until assets.length()) {
                                val a = assets.optJSONObject(i) ?: continue
                                if (a.optString("name").lowercase().endsWith(".apk")) {
                                    downloadUrl = a.optString("browser_download_url", downloadUrl)
                                    break
                                }
                            }
                        }
                        if (tag.isEmpty() || downloadUrl.isEmpty()) onResult(null)
                        else onResult(tag to downloadUrl)
                    } catch (e: Exception) {
                        onResult(null)
                    }
                }
            })
        } catch (e: Exception) {
            onResult(null)
        }
    }

    fun wsUrl(context: Context): String {
        val base = SessionStore.baseUrl(context)
        val wsBase = when {
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            base.startsWith("http://") -> "ws://" + base.removePrefix("http://")
            else -> base
        }
        val token = SessionStore.token(context) ?: ""
        return wsBase.trimEnd('/') + "/ws?token=" + java.net.URLEncoder.encode(token, "UTF-8")
    }
}
