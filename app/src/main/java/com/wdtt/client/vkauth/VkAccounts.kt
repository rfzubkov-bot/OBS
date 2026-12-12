package com.wdtt.client.vkauth

import android.content.Context
import android.webkit.CookieManager
import com.wdtt.client.SecureStringStore
import com.wdtt.client.lite.RawLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Резервный аккаунт VK (2.1.8). Вход в VK — это куки WebView; основной аккаунт
 * живёт в них, резервный хранится отдельно, зашифрованный ключом Android
 * Keystore. Основной аккаунт VK перестал пускать (заморожен, сессия слетела) —
 * куки меняются местами, туннель переподключается через резервный.
 *
 * Автопереключение не чаще раза в час: если VK режет оба аккаунта, они не
 * будут сгорать по очереди в бесконечном цикле.
 */
object VkAccounts {
    private const val PREFS = "vk_accounts"
    private const val KEY_BACKUP = "backup"
    private const val KEY_BACKUP_NAME = "backup_name"
    private const val KEY_LAST_SWITCH = "last_switch_ms"
    private const val AUTO_SWITCH_MIN_GAP_MS = 60 * 60_000L

    private val DOMAINS = listOf(
        "https://vk.com", "https://vk.ru", "https://m.vk.com", "https://m.vk.ru",
        "https://login.vk.com", "https://login.vk.ru", "https://oauth.vk.com",
        "https://id.vk.com", "https://id.vk.ru",
    )

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun hasBackup(context: Context): Boolean = prefs(context).contains(KEY_BACKUP)

    fun backupName(context: Context): String = prefs(context).getString(KEY_BACKUP_NAME, null).orEmpty()

    /** Куки VK по доменам: {домен: "a=1; b=2"}. Вызывать на главном потоке. */
    private fun snapshot(): JSONObject {
        val cm = CookieManager.getInstance()
        val out = JSONObject()
        for (d in DOMAINS) cm.getCookie(d)?.takeIf { it.isNotBlank() }?.let { out.put(d, it) }
        return out
    }

    private suspend fun clearCookies() = suspendCancellableCoroutine { cont ->
        com.wdtt.client.VkAuthWebViewManager.forgetCachedCreds()
        val cm = CookieManager.getInstance()
        cm.removeAllCookies {
            cm.flush()
            if (cont.isActive) cont.resume(Unit)
        }
    }

    private suspend fun restore(json: JSONObject) {
        clearCookies()
        val cm = CookieManager.getInstance()
        for (d in json.keys()) {
            json.optString(d).split(";").map { it.trim() }.filter { it.contains('=') }.forEach { kv ->
                cm.setCookie(d, "$kv; Path=/; Max-Age=31536000; Secure")
            }
        }
        cm.flush()
    }

    private fun saveBackup(context: Context, json: JSONObject, name: String) {
        prefs(context).edit()
            .putString(KEY_BACKUP, SecureStringStore(context).encrypt(json.toString()))
            .putString(KEY_BACKUP_NAME, name)
            .apply()
    }

    private fun loadBackup(context: Context): JSONObject? =
        SecureStringStore(context).decrypt(prefs(context).getString(KEY_BACKUP, null))
            ?.let { runCatching { JSONObject(it) }.getOrNull() }

    /**
     * Вход во второй аккаунт: основной откладывается, открывается вход VK, новый
     * вход сохраняется как резервный, основной возвращается на место.
     */
    suspend fun addBackup(context: Context): Result<String> = withContext(Dispatchers.Main) {
        if (!VkSession.hasSessionCookie()) return@withContext Result.failure(IllegalStateException("Сначала войдите в основной аккаунт VK."))
        val main = snapshot()
        val mainName = VkProfiles.cached(context)?.name.orEmpty()
        clearCookies()
        val login = VkLoginActivity.login(context)
        val signed = VkSession.hasSessionCookie()
        val backup = if (signed) snapshot() else null
        val backupName = if (signed) VkSession.resolveDisplayName().orEmpty() else ""
        restore(main)
        VkSession.rememberDisplayName(mainName.ifBlank { null })
        if (backup == null || backup.toString() == main.toString()) {
            return@withContext Result.failure(login.exceptionOrNull() ?: IllegalStateException("Вход не выполнен."))
        }
        saveBackup(context, backup, backupName)
        RawLog.add("[VK] резервный аккаунт VK добавлен")
        Result.success(backupName)
    }

    /** Основной и резервный меняются местами. */
    suspend fun swap(context: Context, reason: String): Boolean = withContext(Dispatchers.Main) {
        val backup = loadBackup(context) ?: return@withContext false
        val mainSigned = VkSession.hasSessionCookie()
        val main = snapshot()
        val mainName = VkProfiles.cached(context)?.name.orEmpty()
        val newName = backupName(context)
        restore(backup)
        VkProfiles.clear(context)
        if (mainSigned) saveBackup(context, main, mainName) else removeBackup(context)
        VkSession.rememberDisplayName(newName.ifBlank { null })
        prefs(context).edit().putLong(KEY_LAST_SWITCH, System.currentTimeMillis()).apply()
        RawLog.add("[VK] аккаунты VK поменялись местами: $reason")
        true
    }

    fun removeBackup(context: Context) {
        prefs(context).edit().remove(KEY_BACKUP).remove(KEY_BACKUP_NAME).apply()
    }

    /** Похоже, что аккаунт заморожен или сессия слетела (по тексту ошибки VK). */
    fun looksLikeAccountProblem(message: String?): Boolean {
        val m = message?.lowercase() ?: return false
        return listOf(
            "заблок", "заморож", "blocked", "banned", "frozen", "deactivated", "user was deleted",
            "authorization failed", "нет сессии vk", "сначала войдите",
        ).any { it in m }
    }

    /** Автопереключение: есть резервный и с прошлого переключения прошёл час. */
    suspend fun autoSwitch(context: Context, reason: String): Boolean {
        if (!hasBackup(context)) return false
        val last = prefs(context).getLong(KEY_LAST_SWITCH, 0L)
        if (System.currentTimeMillis() - last < AUTO_SWITCH_MIN_GAP_MS) {
            RawLog.add("[VK] резервный аккаунт не включаю: переключались меньше часа назад")
            return false
        }
        return swap(context, reason)
    }
}
