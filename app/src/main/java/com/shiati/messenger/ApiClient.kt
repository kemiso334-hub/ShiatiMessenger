package com.shiati.messenger

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** حفظ الجلسة محلياً (الرمز واسم المستخدم وعنوان الخادم). */
object SessionStore {
    private const val PREFS = "messenger_prefs"
    private const val KEY_TOKEN = "token"
    private const val KEY_USERNAME = "username"
    private const val KEY_BASE_URL = "server_url"
    const val DEFAULT_BASE_URL = "http://127.0.0.1:8787"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun save(context: Context, token: String, username: String, baseUrl: String) {
        prefs(context).edit()
            .putString(KEY_TOKEN, token)
            .putString(KEY_USERNAME, username)
            .putString(KEY_BASE_URL, baseUrl.trimEnd('/'))
            .apply()
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    fun token(context: Context): String? = prefs(context).getString(KEY_TOKEN, null)
    fun username(context: Context): String? = prefs(context).getString(KEY_USERNAME, null)
    fun baseUrl(context: Context): String =
        (prefs(context).getString(KEY_BASE_URL, null) ?: DEFAULT_BASE_URL).trimEnd('/')

    fun isLoggedIn(context: Context): Boolean = !token(context).isNullOrEmpty()
}

/** عميل API بسيط: تسجيل ودخول عبر OkHttp مع رد JSON. */
object ApiClient {
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    interface AuthCallback {
        fun onSuccess(token: String, username: String)
        fun onError(message: String)
    }

    fun register(baseUrl: String, username: String, password: String, cb: AuthCallback) {
        postAuth(baseUrl, "/api/register", username, password, cb)
    }

    fun login(baseUrl: String, username: String, password: String, cb: AuthCallback) {
        postAuth(baseUrl, "/api/login", username, password, cb)
    }

    private fun postAuth(baseUrl: String, path: String, username: String, password: String, cb: AuthCallback) {
        val body = JSONObject()
            .put("username", username)
            .put("password", password)
            .toString()
            .toRequestBody("application/json".toMediaType())
        val request = Request.Builder()
            .url(baseUrl.trimEnd('/') + path)
            .post(body)
            .build()
        client.newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                cb.onError("تعذر الاتصال بالخادم. تأكد من عنوان الخادم وأن الخادم يعمل.")
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                val text = response.body?.string() ?: ""
                if (response.isSuccessful) {
                    try {
                        val json = JSONObject(text)
                        cb.onSuccess(json.getString("token"), json.getString("username"))
                    } catch (e: Exception) {
                        cb.onError("رد غير صالح من الخادم")
                    }
                } else {
                    val code = try { JSONObject(text).optString("error", "") } catch (e: Exception) { "" }
                    cb.onError(
                        when (code) {
                            "invalid_credentials" -> "بيانات الدخول غير صحيحة"
                            "username_taken" -> "اسم المستخدم مستخدم مسبقاً، اختر اسماً آخر"
                            "invalid_username" -> "اسم مستخدم غير صالح (3–20 حرفاً أو رقماً أو شرطة سفلية)"
                            "password_too_short" -> "كلمة المرور قصيرة (6 أحرف على الأقل)"
                            else -> "تعذر إتمام العملية (رمز " + response.code + ")"
                        }
                    )
                }
            }
        })
    }
}
