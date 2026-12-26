package com.paxti.hdrezkaapp.models

import android.content.Context
import android.util.ArrayMap
import android.util.Log
import android.webkit.CookieManager
import com.paxti.hdrezkaapp.objects.SettingsData
import com.paxti.hdrezkaapp.objects.UserData
import com.paxti.hdrezkaapp.utils.AnubisSolver
import com.paxti.hdrezkaapp.utils.CookieStorage
import com.paxti.hdrezkaapp.utils.Telemetry
import org.json.JSONObject
import org.jsoup.Connection
import org.jsoup.HttpStatusException
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

object UserModel {
    private const val TAG = "UserModel"
    private const val USER_PAGE: String = "/user/"
    private const val LOGIN_AJAX: String = "/ajax/login/"
    private const val REGISTER_AJAX: String = "/engine/ajax/quick_register.php"

    fun getUserAvatarLink(): String? {
        val userId: String? = CookieStorage.getCookie(SettingsData.provider, "dle_user_id")
        val doc: Document = BaseModel.getJsoup(SettingsData.provider + USER_PAGE + userId)
            .header("Cookie", CookieManager.getInstance().getCookie(SettingsData.provider))
            .get()
        val str = doc.select("div.b-userprofile__avatar_holder img").attr("src")

        return if (str.contains("//static") && str.contains("http") && str.contains("noavatar")) {
            // has protocol, is noavatar
            null
        } else if (!str.contains("//static") && !str.contains("http") && str.contains("noavatar")) {
            // no protocol, is noavatar
            null
        } else if (str.contains("//static") && str.contains("http")) {
            // has protocol, no noavatar
            null
/*        } else if (!str.contains("//static") && !str.contains("http")) {
            // no protocol, no noavatar
            null*/
        } else if (str.contains("http") && str.contains("upload")) {
            // has protocol, user avatar
            str
        } else if (!str.contains("http") && str.contains("upload")) {
            // no protocol, user avatar
            SettingsData.provider + str
        } else {
            null
        }
    }

    fun login(name: String, password: String, context: Context) {
        val data: ArrayMap<String, String> = ArrayMap()
        data["login_name"] = name
        data["login_password"] = password
        data["login_not_save"] = "0"
        Telemetry.breadcrumb("login: start")

        val res: Connection.Response = BaseModel.getJsoup(SettingsData.provider + LOGIN_AJAX)
            .data(data)
            .method(Connection.Method.POST)
            .ignoreHttpErrors(true)
            .execute()

        val body = res.body()
        if (AnubisSolver.isChallenge(body)) {
            Log.w(TAG, "Login got an Anubis challenge from ${Telemetry.sanitizeUrl(res.url().toString())} (status ${res.statusCode()})")
            val e = HttpStatusException("Login blocked by bot check", res.statusCode(), res.url().toString())
            Telemetry.nonFatal(e, "stage" to "login", "anubis" to true, "http_status" to res.statusCode(), "url_host" to res.url().host)
            throw e
        }

        val jsonObject = try {
            JSONObject(body)
        } catch (e: Exception) {
            Log.w(TAG, "Login: non-JSON response from ${Telemetry.sanitizeUrl(res.url().toString())} (status ${res.statusCode()})")
            val err = HttpStatusException("failed to login", res.statusCode(), res.url().toString())
            Telemetry.nonFatal(err, "stage" to "login", "anubis" to false, "http_status" to res.statusCode(), "url_host" to res.url().host)
            throw err
        }

        if (jsonObject.optBoolean("success", false)) {
            // Keep every cookie the site set (dle_user_id, dle_password, dle_user_token,
            // device_rzk_id, PHPSESSID, ...) with its own domain/expiry, not just a chosen few.
            BaseModel.persistCookies(res)
            // File backup of the auth pair, used to restore the session if CookieManager loses it.
            UserData.saveSession(res.cookie("dle_user_id"), res.cookie("dle_password"), res.cookie("PHPSESSID"), context)
            Log.d(TAG, "Login ok via ${res.url().host}; premium header=${res.header("x-premium-user")}")
            Telemetry.breadcrumb("login: ok via ${res.url().host}")
        } else {
            throw Exception(parseLoginMessage(jsonObject.opt("message")))
        }
    }

    // The site used to send `message` as a string; it now sends an object keyed by field,
    // e.g. {"email": "Введен неверный email или пароль"}.
    private fun parseLoginMessage(message: Any?): String {
        return when (message) {
            is String -> message
            is JSONObject -> message.keys().asSequence().map { message.optString(it) }.filter { it.isNotEmpty() }.joinToString("\n")
            else -> "failed to login"
        }
    }

    fun register(email: String, username: String, password: String, context: Context) {
        val data: ArrayMap<String, String> = ArrayMap()
        data["data"] = "email=$email&prevent_autofill_name=&name=$username&prevent_autofill_password1=&password1=$password&rules=1&submit_reg=submit_reg&do=register"

        val res: Connection.Response = BaseModel.getJsoup(SettingsData.provider + REGISTER_AJAX)
            .data(data)
            .method(Connection.Method.POST)
            .execute()

        val doc = res.parse()

        val scriptTag = doc.select("script")
        if (scriptTag.size > 0) {
            val scriptValue = scriptTag[0].html()

            if ((scriptValue.contains("location") || scriptValue.isEmpty()) && res.hasCookie("dle_user_id") && res.hasCookie("dle_password")) {
                UserData.setCookies(res.cookie("dle_user_id"), res.cookie("dle_password"), null, context, true)
            } else {
                val toParse = scriptValue.replace("\$('#register-popup-errors').html('", "").replace("').show();", "")

                val parsedDoc = Jsoup.parse(toParse)
                val errorsEls = parsedDoc.select("li")
                val errorText = StringBuilder()
                for ((i, errorEl) in errorsEls.withIndex()) {
                    errorText.append(errorEl.text())
                    if (i != errorsEls.size - 1) {
                        errorText.append("\n\n")
                    }
                }
                throw Exception(errorText.toString())
            }
        }
    }
}