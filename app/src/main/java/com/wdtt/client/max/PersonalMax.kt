// SPDX-License-Identifier: GPL-3.0-only
// По MRTT (github.com/ttrroyy/MRTT, app/.../settings/PersonalMax.kt, GPL-3.0), 2.2.13.
package com.wdtt.client.max

import android.content.Context
import com.wdtt.client.SecureStringStore
import com.wdtt.client.VkTurnCreds
import com.wdtt.client.lite.RawLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Запасной канал через MAX (2.2.13): TURN звонков MAX — та же платформа звонков OK,
 * что у VK, но доступ выдаётся по аккаунту MAX. Пользователь входит на web.max.ru
 * в [MaxLoginActivity]; сессия (токен, deviceId, группа для звонка) хранится
 * зашифрованной и никуда не выводится.
 */
class PersonalMax(context: Context) {
    private val app = context.applicationContext
    private val values = app.getSharedPreferences("personal_max", Context.MODE_PRIVATE)
    private val secrets = SecureStringStore(app)

    fun bound(): Boolean = runCatching { load() != null }.getOrDefault(false)

    /**
     * 2.2.65: MAX отклонил сессию (вход истёк) — канал не пробовать, пока пользователь не
     * войдёт заново (журналы «Нидерланды» 29.12: каждое подключение — лишняя неудача MAX).
     */
    fun needsLogin(): Boolean = values.getBoolean("needs_login", false)

    fun markNeedsLogin() { values.edit().putBoolean("needs_login", true).apply() }

    fun group(): String? = runCatching { load()?.optString("group_id")?.takeIf(String::isNotBlank) }.getOrNull()

    suspend fun bind(account: JSONObject) = mutex.withLock {
        require(account.getString("group_id").matches(Regex("-?[0-9]{1,63}")))
        save(account)
        values.edit().remove("needs_login").apply()
        RawLog.add("[MAX] Аккаунт MAX привязан (группа для звонка выбрана)")
    }

    fun unbind() {
        values.edit().remove("session").remove("needs_login").apply()
        RawLog.add("[MAX] Аккаунт MAX отвязан")
    }

    private fun load(): JSONObject? = values.getString("session", null)?.let {
        JSONObject(checkNotNull(secrets.decrypt(it)) { "Привяжите MAX повторно" })
    }

    private fun save(account: JSONObject) {
        check(values.edit().putString("session", secrets.encrypt(account.toString())).commit()) { "Не удалось сохранить MAX" }
    }

    suspend fun credentials(): VkTurnCreds = mutex.withLock {
        withContext(Dispatchers.IO) {
            val account = checkNotNull(load()) { "Войдите в MAX в настройках" }
            val authorization = authorize(account)
            val device = account.getString("device_id")
            val data = JSONObject().put("auth_token", authorization).put("client_type", "SDK_JS")
                .put("client_version", "1.1").put("device_id", device).put("version", 3)
            val key = retry { calls("auth.anonymLogin", "session_data" to data.toString()) }.getString("session_key")
            var conversation = account.optString("conversation_id")
            fun createCall(): String {
                val id = UUID.randomUUID().toString()
                val payload = JSONObject().put("chat_id", account.getString("group_id")).put("is_video", false)
                // MAX часто отвечает на startConversation ошибкой (1114), но TURN по своему id выдаёт.
                val started = runCatching {
                    calls("vchat.startConversation", "session_key" to key, "conversationId" to id,
                        "isVideo" to "false", "protocolVersion" to "5", "payload" to payload.toString())
                }.getOrNull() ?: return id
                return started.optString("id").takeIf { it.length == 36 }
                    ?: started.optString("conversationId").takeIf { it.length == 36 } ?: id
            }
            if (conversation.isBlank()) conversation = createCall()
            val response = try {
                calls("vchat.getConversationParams", "session_key" to key, "conversationId" to conversation)
            } catch (_: CallGone) {
                conversation = createCall()
                calls("vchat.getConversationParams", "session_key" to key, "conversationId" to conversation)
            }
            val candidates = buildList {
                response.optJSONObject("turn_server")?.let(::add)
                for (field in listOf("turn_servers", "iceServers")) {
                    val array = response.optJSONArray(field) ?: continue
                    for (i in 0 until array.length()) array.optJSONObject(i)?.let(::add)
                }
            }
            val result = checkNotNull(candidates.firstNotNullOfOrNull { turn -> turnCreds(turn) }) { "MAX не выдал TURN" }
            if (account.optString("conversation_id") != conversation) save(account.put("conversation_id", conversation))
            RawLog.add("[MAX] TURN MAX получен: серверов ${result.urls.size}")
            result
        }
    }

    /**
     * Вход в MAX, как у web.max.ru: двоичные кадры с msgpack (см. [MaxFrames]),
     * INIT (6) с профилем веб-клиента, LOGIN (19) сохранённым токеном, затем
     * токен звонков (158). Сессия привязана к deviceId из окна входа.
     */
    private suspend fun authorize(account: JSONObject): String = session(account) { exchange ->
        val token = exchange(158, emptyMap())["token"] as? String
        check(!token.isNullOrBlank() && token != account.getString("token")) { "MAX не выдал токен звонка" }
        token
    }

    /**
     * 2.2.14: группа для звонка создаётся сама — как web.max.ru создаёт групповой чат
     * (MSG_SEND 64 с вложением CONTROL «new», по PyMax). Возвращает номер нового чата.
     */
    suspend fun createGroup(token: String, device: String): String = withContext(Dispatchers.IO) {
        val account = JSONObject().put("token", token).put("device_id", device)
        session(account, persist = false) { exchange ->
            val reply = exchange(64, mapOf(
                "message" to mapOf(
                    "cid" to System.currentTimeMillis(),
                    "attaches" to listOf(mapOf("_type" to "CONTROL", "event" to "new", "chatType" to "CHAT",
                        "title" to GROUP_TITLE, "userIds" to emptyList<Long>())),
                ),
                "notify" to false,
            ))
            @Suppress("UNCHECKED_CAST")
            val id = (reply["chat"] as? Map<String, Any?>)?.get("id")?.toString()
                ?: ((reply["message"] as? Map<String, Any?>)?.get("chatId"))?.toString()
                ?: reply["chatId"]?.toString()
            checkNotNull(id?.takeIf { Regex("-?[0-9]{1,63}").matches(it) }) { "MAX не создал группу для звонка" }
                .also { RawLog.add("[MAX] Группа «$GROUP_TITLE» для звонка создана") }
        }
    }

    private suspend fun <T> session(
        account: JSONObject,
        persist: Boolean = true,
        block: suspend (suspend (Int, Map<String, Any?>) -> Map<String, Any?>) -> T,
    ): T = withTimeoutOrNull(15_000) {
        val messages = Channel<ByteArray>(32)
        val socket = http.newWebSocket(Request.Builder().url("wss://api.oneme.ru/websocket")
            .header("Origin", "https://web.max.ru").header("User-Agent", DESKTOP_AGENT).build(), object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (bytes.size > 4 shl 20 || messages.trySend(bytes.toByteArray()).isFailure) {
                        messages.close(IllegalStateException("Некорректный ответ MAX"))
                        webSocket.cancel()
                    }
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    messages.close(IllegalStateException("MAX недоступен"))
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { messages.close() }
            })
        try {
            var seq = 0
            suspend fun exchange(op: Int, payload: Map<String, Any?>): Map<String, Any?> {
                val id = ++seq
                check(socket.send(MaxFrames.encode(id, op, payload).toByteString())) { "MAX разорвал соединение" }
                repeat(64) {
                    val answer = MaxFrames.decode(messages.receive())
                    if (answer.seq == id && answer.opcode == op) {
                        if (answer.cmd == 3) {
                            val name = answer.payload["error"]?.toString().orEmpty()
                            check(name.isNotBlank() && !name.startsWith("login.")) { "MAX отклонил сессию. Войдите в MAX заново." }
                            error("MAX отказал: $name")
                        }
                        if (answer.cmd == 1) return answer.payload
                    }
                }
                error("MAX не ответил на запрос")
            }
            exchange(6, mapOf("userAgent" to WEB_AGENT, "deviceId" to account.getString("device_id"),
                "clientSessionId" to System.currentTimeMillis()))
            val reply = exchange(19, mapOf("token" to account.getString("token"), "interactive" to true, "chatsCount" to 0,
                "chatsSync" to 0, "contactsSync" to 0, "presenceSync" to 0, "draftsSync" to 0))
            @Suppress("UNCHECKED_CAST")
            val updated = ((reply["tokenAttrs"] as? Map<String, Any?>)?.get("LOGIN") as? Map<String, Any?>)?.get("token") as? String
                ?: reply["token"] as? String
            if (!updated.isNullOrBlank() && updated != account.getString("token")) {
                account.put("token", updated)
                if (persist) save(account)
            }
            block { op, payload -> exchange(op, payload) }
        } finally { socket.cancel(); messages.cancel() }
    } ?: error("MAX не ответил вовремя")

    private fun calls(method: String, vararg fields: Pair<String, String>): JSONObject {
        val body = FormBody.Builder().add("method", method).add("format", "JSON").add("application_key", APPLICATION_KEY)
        fields.forEach { (key, value) -> body.add(key, value) }
        val request = Request.Builder().url("https://calls.okcdn.ru/fb.do").header("Origin", "https://web.max.ru")
            .post(body.build()).build()
        return http.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Сервис звонков MAX недоступен" }
            val source = checkNotNull(response.body).source()
            check(!source.request(1_048_577)) { "Слишком большой ответ MAX" }
            val json = JSONObject(source.readUtf8())
            // Ошибка Calls приходит плоской или вложенной: {"error":{"error_code":300,"error_msg":"...not.found..."}}.
            val nested = json.optJSONObject("error")
            val code = nested?.optString("error_code") ?: json.optString("error_code")
            val message = nested?.optString("error_msg") ?: json.optString("error_msg")
            if (method == "vchat.getConversationParams" && (code == "951" || code == "300" && "not.found" in message)) throw CallGone()
            check(nested == null && listOf("error", "error_code", "error_msg").all { json.optString(it) in listOf("", "null", "false", "0") }) {
                "MAX отклонил операцию звонка. Проверьте группу и вход в MAX."
            }
            json
        }
    }

    private fun <T> retry(block: () -> T): T {
        repeat(2) { attempt -> runCatching(block).onSuccess { return it }; Thread.sleep(250L * (attempt + 1)) }
        return block()
    }

    private class CallGone : Exception()

    companion object {
        /** Ключ звонка для Go-клиента (вместо хеша VK). */
        const val TURN_KEY = "personal-max"
        const val GROUP_TITLE = "ОБС"
        private const val APPLICATION_KEY = "CNHIJPLGDIHBABABA"
        private const val DESKTOP_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/144.0.0.0 Safari/537.36"
        /** Профиль веб-клиента в INIT, как его шлёт web.max.ru; сессия привязана только к deviceId. */
        private val WEB_AGENT = mapOf("deviceType" to "WEB", "pushDeviceType" to "WEBPUSH", "locale" to "ru",
            "deviceLocale" to "ru", "osVersion" to "Windows", "deviceName" to "Chrome", "headerUserAgent" to DESKTOP_AGENT,
            "isPwa" to false, "appVersion" to "26.12.1", "screen" to "1080x1920 1.0x", "timezone" to "Europe/Moscow")
        private val mutex = Mutex()
        private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .connectTimeout(8, TimeUnit.SECONDS).callTimeout(10, TimeUnit.SECONDS).build()

        /** TURN из ответа vchat.getConversationParams; null — запись без логина, пароля или turn:-адресов. */
        internal fun turnCreds(turn: JSONObject): VkTurnCreds? {
            val user = turn.optString("username")
            val password = turn.optString("credential").ifBlank { turn.optString("password") }
            val urls = when (val value = turn.opt("urls")) {
                is JSONArray -> (0 until value.length()).map { value.optString(it) }
                is String -> listOf(value)
                else -> listOf(turn.optString("url"))
            }.map(String::trim).filter { it.startsWith("turn:") || it.startsWith("turns:") }.take(8)
            return VkTurnCreds(user, password, urls).takeIf { user.isNotBlank() && password.isNotBlank() && urls.isNotEmpty() }
        }

        /** Номер группового чата из адреса web.max.ru (/chat/<id>, /c/<id>, ?chat_id=…). */
        fun groupFromUrl(url: String): String? {
            val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
            if (uri.host != "web.max.ru") return null
            val segments = uri.path.orEmpty().split('/').filter { it.isNotEmpty() }
            val path = if (segments.firstOrNull() in listOf("chat", "chats", "c")) segments.getOrNull(1) else segments.firstOrNull()
            val query = uri.query.orEmpty().split('&').mapNotNull { p ->
                val (k, v) = p.split('=', limit = 2).let { it[0] to it.getOrNull(1) }
                v?.takeIf { k in listOf("chat_id", "chatId", "chat", "chat_id_str") }
            }
            return (listOf(path) + query).firstOrNull { it != null && Regex("-?[0-9]{1,63}").matches(it) }
        }
    }
}
