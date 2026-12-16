package com.wdtt.client.vkauth

import com.wdtt.client.lite.RawLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

/**
 * Жив ли вход в аккаунт VK (2.2.13, по образцу «Лаборатории аккаунтов» RawlineMobile):
 * проверка по странице VK с куками сессии и по ошибкам туннеля. Слетел — в настройках
 * сразу видно, и вход заново одной кнопкой.
 */
object VkAccountHealth {

    enum class State { UNKNOWN, OK, BROKEN }

    data class Health(val state: State, val checkedAtMs: Long, val note: String = "")

    private val _health = MutableStateFlow(Health(State.UNKNOWN, 0L))
    val health: StateFlow<Health> = _health

    fun ok() {
        if (_health.value.state != State.OK) RawLog.add("[VK] Вход в аккаунт VK действует")
        _health.value = Health(State.OK, System.currentTimeMillis())
    }

    fun broken(note: String) {
        if (_health.value.state != State.BROKEN) RawLog.add("[VK] Вход в аккаунт VK слетел: ${note.take(100)}")
        _health.value = Health(State.BROKEN, System.currentTimeMillis(), note.take(120))
    }

    /** Ответ m.vk.com/feed без перехода по редиректу → состояние входа. */
    internal fun verdict(code: Int, location: String?): State = when {
        code in 200..299 -> State.OK
        code in 300..399 && location.orEmpty().lowercase().let { "login" in it || "act=auth" in it || "id.vk" in it } -> State.BROKEN
        code == 401 || code == 403 -> State.BROKEN
        else -> State.UNKNOWN
    }

    /** Проверить вход сейчас (сеть). Без куки сессии — UNKNOWN: аккаунт просто не подключён. */
    suspend fun check(): Health {
        val signed = withContext(Dispatchers.Main) { VkSession.hasSessionCookie() }
        if (!signed) {
            _health.value = Health(State.UNKNOWN, 0L)
            return _health.value
        }
        val cookie = withContext(Dispatchers.Main) { VkSession.cookieHeader() }
        val state = withContext(Dispatchers.IO) {
            runCatching {
                val conn = (URL("https://m.vk.com/feed").openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = 5_000
                    readTimeout = 5_000
                    setRequestProperty("Cookie", cookie)
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0 Mobile Safari/537.36")
                }
                try { verdict(conn.responseCode, conn.getHeaderField("Location")) } finally { conn.disconnect() }
            }.getOrDefault(State.UNKNOWN)
        }
        when (state) {
            State.OK -> ok()
            // 2.2.17: страница VK с куками телефона — ненадёжный признак: VK отправляет на вход
            // запрос с чужого IP или с куками vk.ru для vk.com, хотя туннель тем же входом работает
            // (журнал 15.12: 8 раз «слетел», через минуту «действует»). «Слетел» — только по ошибке входа
            // в звонок у туннеля (TunnelManager.handleVkAuthRequired) или когда сессии нет вовсе.
            State.BROKEN -> _health.value = _health.value.copy(note = "VK не подтвердил вход со страницы — проверится при подключении")
            State.UNKNOWN -> _health.value = _health.value.copy(note = "VK не ответил — проверьте позже")
        }
        return _health.value
    }
}
