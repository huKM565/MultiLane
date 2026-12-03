package org.olcbox.app.vpn

import android.content.Context
import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.olcbox.app.data.model.LocationConfig
import org.olcbox.app.net.LocationKind
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class AndroidVkAuthState(
    val token: String = "",
    val label: String = ""
) {
    val isAuthorized: Boolean get() = token.isNotBlank()
}

internal object AndroidVkAuthStore {
    private const val PREFS_NAME = "vk_calls_auth"
    private const val KEY_TOKEN = "vk_call_token"
    private const val KEY_LABEL = "vk_user_label"
    private const val VK_API_VERSION = "5.276"
    private const val VK_USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(context: Context): AndroidVkAuthState {
        val p = prefs(context)
        return AndroidVkAuthState(
            token = p.getString(KEY_TOKEN, "").orEmpty().trim(),
            label = p.getString(KEY_LABEL, "").orEmpty().trim()
        )
    }

    fun token(context: Context): String = load(context).token

    fun requiresVkAuth(config: LocationConfig): Boolean {
        val normalized = config.normalized()
        if (normalized.kind != LocationKind.Olcrtc) return false
        if (LocationConfig.normalizeProvider(normalized.bypassProvider) == LocationConfig.PROVIDER_VKCALLS) {
            return true
        }
        return normalized.bondedPaths().any {
            LocationConfig.normalizeProvider(it.provider) == LocationConfig.PROVIDER_VKCALLS
        }
    }

    fun save(context: Context, token: String, label: String) {
        prefs(context).edit()
            .putString(KEY_TOKEN, token.trim())
            .putString(KEY_LABEL, label.trim())
            .apply()
    }

    fun clear(context: Context) {
        prefs(context).edit()
            .remove(KEY_TOKEN)
            .remove(KEY_LABEL)
            .apply()
        runCatching {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        }
    }

    suspend fun exchangeAndSave(context: Context, rawInput: String): Result<AndroidVkAuthState> =
        withContext(Dispatchers.IO) {
            runCatching {
                val raw = rawInput.trim()
                if (raw.isEmpty()) {
                    throw IllegalArgumentException("Введите токен")
                }
                if (raw.startsWith("$") || raw.startsWith("An_") || raw.startsWith("cuid:")) {
                    val state = AndroidVkAuthState(token = raw, label = "VK Calls token")
                    save(context, state.token, state.label)
                    return@runCatching state
                }
                if (raw.startsWith("group:")) {
                    val parts = raw.split(":", limit = 3)
                    if (parts.size != 3 || parts[1].isBlank() || parts[2].isBlank()) {
                        throw IllegalArgumentException("Формат группы: group:<id>:<access_token>")
                    }
                    val absId = parts[1].trim().removePrefix("-")
                    val accessToken = parts[2].trim()
                    val userId = fetchUserId(accessToken)
                    val callToken = fetchCallToken(accessToken, "-$absId")
                    val stored = "cuid:$userId:$callToken"
                    val state = AndroidVkAuthState(token = stored, label = "Группа $absId (id$userId)")
                    save(context, state.token, state.label)
                    return@runCatching state
                }
                val callToken = fetchCallToken(raw, null)
                val label = fetchUserLabel(raw)
                val state = AndroidVkAuthState(token = callToken, label = label)
                save(context, state.token, state.label)
                state
            }
        }

    private fun fetchCallToken(accessToken: String, groupId: String?): String {
        val params = linkedMapOf(
            "access_token" to accessToken,
            "env" to "production",
            "v" to VK_API_VERSION
        )
        if (!groupId.isNullOrBlank()) {
            params["group_id"] = groupId
        }
        val json = postVkMethod("messages.getCallToken", params)
        val err = json.optJSONObject("error")
        if (err != null) {
            val code = err.optInt("error_code", 0)
            val msg = err.optString("error_msg", "VK API error")
            throw IllegalStateException("VK error $code: $msg")
        }
        val token = json.optJSONObject("response")?.optString("token", "").orEmpty().trim()
        if (token.isEmpty()) {
            throw IllegalStateException("VK не вернул call token")
        }
        return token
    }

    private fun fetchUserId(accessToken: String): Long {
        val json = postVkMethod(
            "users.get",
            mapOf("access_token" to accessToken, "v" to VK_API_VERSION)
        )
        val err = json.optJSONObject("error")
        if (err != null) {
            val code = err.optInt("error_code", 0)
            val msg = err.optString("error_msg", "VK API error")
            throw IllegalStateException("VK error $code: $msg")
        }
        val uid = json.optJSONArray("response")?.optJSONObject(0)?.optLong("id", 0L) ?: 0L
        if (uid <= 0L) {
            throw IllegalStateException("Не удалось получить ID пользователя VK")
        }
        return uid
    }

    private fun fetchUserLabel(accessToken: String): String {
        return runCatching {
            val json = postVkMethod(
                "users.get",
                mapOf("access_token" to accessToken, "v" to VK_API_VERSION)
            )
            val user = json.optJSONArray("response")?.optJSONObject(0) ?: return@runCatching "VK ID"
            val id = user.optLong("id", 0L)
            val firstName = user.optString("first_name", "").trim()
            val lastName = user.optString("last_name", "").trim()
            val fullName = listOf(firstName, lastName).filter { it.isNotEmpty() }.joinToString(" ")
            when {
                fullName.isNotEmpty() && id > 0L -> "$fullName (id$id)"
                id > 0L -> "id$id"
                else -> "VK ID"
            }
        }.getOrDefault("VK ID")
    }

    private fun postVkMethod(method: String, params: Map<String, String>): JSONObject {
        val body = params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        val conn = (URL("https://api.vk.ru/method/$method").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 15_000
            doOutput = true
            setRequestProperty("User-Agent", VK_USER_AGENT)
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        }
        return try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode}: ${text.take(200)}")
            }
            JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }
}
