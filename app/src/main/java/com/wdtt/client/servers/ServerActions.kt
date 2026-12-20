package com.wdtt.client.servers

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.wdtt.client.ConnectionProfile
import com.wdtt.client.ProfilesStore
import com.wdtt.client.SettingsStore
import com.wdtt.client.lite.RawLog
import com.wdtt.client.vkauth.VkCallHashGenerator
import com.wdtt.client.vkauth.VkSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** Key status shown next to every client. */
enum class KeyStatus(val text: String) {
    Online("В сети"),
    Active("Активен"),
    NotUsed("Не подключался"),
    Expiring("Истекает"),
    Expired("Истёк"),
    Disabled("Отключён"),
}

object ObsLinks {
    /** Calls for a key: its own list, or the server list when the key has none. */
    fun hashes(server: OwnServer, key: ObsKey): String =
        key.vkHash.ifBlank { server.calls.joinToString(",") }

    /** Classic WDTT link: wdtt://<ip>:<dtls>:<wg>:<local>:<password>:<hash1,hash2,…>. */
    fun wdtt(server: OwnServer, key: ObsKey): String =
        "wdtt://${server.publicHost}:${server.dtlsPort}:${server.wgPort}:9000:${key.password}:${hashes(server, key)}"

    /** qWDTT link with type=obs, so this app opens it as an OBS key with its name. */
    fun qwdtt(server: OwnServer, key: ObsKey, diagKey: String = ""): String {
        fun e(v: String) = URLEncoder.encode(v, "UTF-8")
        // The profile on the user's phone is named exactly as the client in this app.
        val name = key.label.trim().ifBlank { "OBS" }
        val b = StringBuilder("qwdtt://config?name=${e(name)}&peer=${e("${server.publicHost}:${server.dtlsPort}")}")
        b.append("&hashes=${e(hashes(server, key))}&workers=9&port=9000&pass=${e(key.password)}&type=obs")
        if (diagKey.isNotBlank()) b.append("&dk=${e(diagKey)}")
        if (server.rawPort > 0) b.append("&raw=${server.rawPort}")
        return b.toString()
    }

    fun status(key: ObsKey, nowSec: Long = System.currentTimeMillis() / 1000): KeyStatus = when {
        key.isDeactivated -> KeyStatus.Disabled
        key.expiresAt in 1..nowSec -> KeyStatus.Expired
        key.activeDevices > 0 -> KeyStatus.Online
        key.expiresAt > 0 && key.expiresAt - nowSec < 3 * 86400 -> KeyStatus.Expiring
        key.deviceIds.isEmpty() -> KeyStatus.NotUsed
        else -> KeyStatus.Active
    }
}

object ServerActions {
    const val OWN_KEY_LABEL = "Мой ключ"

    /**
     * Long operations (install, VK calls, restore) run here, not in a screen scope:
     * a screen that leaves composition must not cancel them half way (the server
     * got installed but was never saved in the app).
     */
    val appScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main.immediate)

    /** Last install error, shown by the form even after it was recreated. */
    val deployError = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /**
     * Creates a VK call through the signed-in account. Temporary failures are retried;
     * the log gets the exact reason (stage, HTTP code, VK answer).
     */
    suspend fun newCallHash(context: Context): kotlin.Result<String> {
        val signed = withContext(Dispatchers.Main) { VkSession.hasSessionCookie() }
        if (!signed) return kotlin.Result.failure(IllegalStateException("Вход в аккаунт VK не выполнен."))
        var last: com.wdtt.client.vkauth.CallHashFailure? = null

        // 1. The way the VK website does it: web token from the session cookies,
        //    then calls.start on web.api.vk.ru. A «not a robot» check is solved
        //    automatically, and shown to the user when the automatic one fails.
        for (round in 1..2) {
            val token = cachedToken(context) ?: run {
                var (t, why) = com.wdtt.client.vkauth.VkWebCalls.token(context)
                RawLog.add("[VK] web token: " + (if (t != null) "ok ($why)" else why))
                if (t == null) {
                    val w = com.wdtt.client.vkauth.VkWebCalls.tokenInWebView(context)
                    RawLog.add("[VK] web token in WebView: " + (if (w.first != null) "ok (${w.second})" else w.second))
                    t = w.first
                }
                t?.also { saveToken(context, it) }
            } ?: break
            var answer: com.wdtt.client.vkauth.VkWebCalls.CaptchaAnswer? = null
            var retryToken = false
            for (step in 1..3) {
                when (val r = com.wdtt.client.vkauth.VkWebCalls.start(token, answer)) {
                    is com.wdtt.client.vkauth.VkWebCalls.Start.Ok -> {
                        RawLog.add("[VK] call created (web token)")
                        return kotlin.Result.success(r.hash)
                    }
                    is com.wdtt.client.vkauth.VkWebCalls.Start.Captcha -> {
                        RawLog.add("[VK] calls.start asks for the captcha, attempt $step")
                        val solved = solveCaptcha(context, r.redirectUri)
                            ?: return kotlin.Result.failure(IllegalStateException("Проверка «Я не робот» не пройдена. Попробуйте ещё раз."))
                        answer = com.wdtt.client.vkauth.VkWebCalls.CaptchaAnswer(r.sid, solved, r.ts, r.attempt)
                    }
                    is com.wdtt.client.vkauth.VkWebCalls.Start.Fail -> {
                        last = r.failure
                        RawLog.add("[VK] calls.start failed: kind=${r.failure.kind} ${r.detail.take(200)}")
                        if (r.failure.kind == com.wdtt.client.vkauth.CallHashErrorKind.AuthRequired) {
                            clearToken(context); retryToken = true
                        } else if (r.failure.kind == com.wdtt.client.vkauth.CallHashErrorKind.TransientNetwork && step < 3) {
                            kotlinx.coroutines.delay(2000L * step); continue
                        }
                        break
                    }
                }
            }
            if (!retryToken) break
        }

        // 2. The OAuth flow over HTTP.
        for (attempt in 1..2) {
            when (val o = VkCallHashGenerator.generateOutcome(context)) {
                is com.wdtt.client.vkauth.CallHashOutcome.Success -> {
                    RawLog.add("[VK] call created (oauth, attempt $attempt)")
                    return kotlin.Result.success(o.hash)
                }
                is com.wdtt.client.vkauth.CallHashOutcome.Failure -> {
                    val e = o.error
                    last = e
                    RawLog.add("[VK] oauth call not created, attempt $attempt: kind=${e.kind} phase=${e.phase} http=${e.httpCode ?: "-"} api=${e.apiCode ?: "-"} detail=${e.message.take(300)}")
                    if (e.kind != com.wdtt.client.vkauth.CallHashErrorKind.TransientNetwork) break
                    kotlinx.coroutines.delay((e.retryAfterMs ?: 0L).coerceAtLeast(2000L * attempt))
                }
            }
        }
        val e = last ?: return kotlin.Result.failure(IllegalStateException("ВКонтакте не создал звонок."))
        val stage = when (e.phase.name) {
            "OAuth", "Session" -> "получение доступа"
            else -> "создание звонка"
        }
        val code = e.httpCode?.let { ", код $it" } ?: ""
        return kotlin.Result.failure(IllegalStateException(
            "${e.userMessage} ($stage$code).\nСоздайте звонок в приложении VK и вставьте ссылку вручную."
        ))
    }

    // VK access token (web_token), kept encrypted for 20 hours.
    private fun tokenPrefs(context: Context) = context.getSharedPreferences("obs_vk_token", Context.MODE_PRIVATE)

    private fun cachedToken(context: Context): com.wdtt.client.vkauth.VkWebCalls.Token? {
        val p = tokenPrefs(context)
        val until = p.getLong("until", 0L)
        // A minute of reserve: the token must not expire between the check and calls.start.
        if (System.currentTimeMillis() > until - 60_000L) return null
        val value = com.wdtt.client.SecureStringStore(context).decrypt(p.getString("token", null))?.takeIf { it.isNotBlank() } ?: return null
        return com.wdtt.client.vkauth.VkWebCalls.Token(value, p.getString("domain", "vk.ru") ?: "vk.ru", until)
    }

    private fun saveToken(context: Context, token: com.wdtt.client.vkauth.VkWebCalls.Token) {
        tokenPrefs(context).edit()
            .putString("token", com.wdtt.client.SecureStringStore(context).encrypt(token.value))
            .putString("domain", token.domain)
            .putLong("until", token.expiresAtMs)
            .apply()
    }

    /** VK «not a robot» check: automatic first, then the check window for the user. */
    private suspend fun solveCaptcha(context: Context, redirectUri: String): String? {
        runCatching {
            com.wdtt.client.CaptchaWebViewManager.solveOutsideTunnel(context, redirectUri) { RawLog.add("[VK] captcha: $it") }
        }.onSuccess { RawLog.add("[VK] captcha solved automatically"); return it }
            .onFailure { if (it is kotlinx.coroutines.CancellationException && it !is kotlinx.coroutines.TimeoutCancellationException) throw it; RawLog.add("[VK] automatic captcha failed: ${it.message}") }
        return runCatching {
            com.wdtt.client.ManlCaptchaWebViewManager.solveCaptchaAsync(context, redirectUri, "")
        }.onSuccess { RawLog.add("[VK] captcha solved by the user") }
            .onFailure { RawLog.add("[VK] captcha not solved: ${it.message}") }
            .getOrNull()
    }

    private fun clearToken(context: Context) = tokenPrefs(context).edit().clear().apply()

    /** Adds a call link copied from the VK app (vk.com/call/join/…). */
    /**
     * Adds calls typed by hand: one or several links or hashes separated by commas,
     * spaces or new lines. Repeats are skipped, the total stays within [OwnServer.MAX_CALLS].
     */
    suspend fun addManualCall(context: Context, server: OwnServer, input: String): kotlin.Result<OwnServer> {
        val parsed = input.split(Regex("[,;\\s]+"))
            .map { com.wdtt.client.stripVkUrlStatic(it).trim().trimEnd('/') }
            .filter { it.isNotEmpty() }
        if (parsed.isEmpty()) return kotlin.Result.failure(IllegalStateException("Ссылки на звонки не найдены."))
        val bad = parsed.filter { h -> h.length < 8 || h.any { it == '/' || it == '?' || it == '=' } }
        if (bad.isNotEmpty()) {
            return kotlin.Result.failure(IllegalStateException("Не похоже на ссылку на звонок VK: ${bad.first().take(40)}"))
        }
        val fresh = parsed.distinct().filter { it !in server.calls }
        if (fresh.isEmpty()) return kotlin.Result.failure(IllegalStateException("Эти звонки уже добавлены."))
        val room = OwnServer.MAX_CALLS - server.calls.size
        if (room <= 0) {
            return kotlin.Result.failure(IllegalStateException("Добавлено максимальное число звонков: ${OwnServer.MAX_CALLS}."))
        }
        val added = fresh.take(room)
        RawLog.add("[VK] call links added by hand: ${added.size}")
        val r = syncCalls(context, server.copy(vkHash = (server.calls + added).joinToString(",")))
        if (r.isSuccess && fresh.size > room) {
            RawLog.add("[VK] ${fresh.size - room} call links skipped: limit ${OwnServer.MAX_CALLS}")
        }
        return r
    }

    /**
     * Server install over SSH. VK is not needed here: calls are added after the
     * install, when the VK account is signed in. Returns the saved server.
     */
    suspend fun deploy(context: Context, input: OwnServer): kotlin.Result<OwnServer> {
        val store = OwnServerStore(context)
        val r = SshDeployer.deploy(context, input)
        if (!r.ok) return kotlin.Result.failure(IllegalStateException(r.message))
        var server = input.copy(
            adminToken = r.adminToken, adminCertPin = r.certPin, mainPassword = r.mainPassword,
            deployedAt = System.currentTimeMillis(),
        )
        store.save(server)
        updateDomain(server).onFailure { RawLog.add("[DNS] ${it.message}") }
        kotlinx.coroutines.delay(1500)
        if (server.calls.isEmpty() && withContext(Dispatchers.Main) { VkSession.hasSessionCookie() }) {
            server = addCall(context, server).getOrElse { server }
        } else if (server.calls.isNotEmpty()) {
            server = syncCalls(context, server).getOrElse { server }
        }
        return kotlin.Result.success(server)
    }

    /**
     * Updates the server program with the saved SSH data: same admin token, clients,
     * calls and WARP stay. Returns the saved server.
     */
    suspend fun update(context: Context, server: OwnServer): kotlin.Result<OwnServer> {
        if (server.sshPassword.isBlank() && server.sshPrivateKey.isBlank()) {
            return kotlin.Result.failure(IllegalStateException("Данные для входа по SSH не сохранены. Используйте «Переустановить»."))
        }
        deployError.value = null
        return deploy(context, server).onFailure { deployError.value = it.message }
    }

    /**
     * Points a DuckDNS domain to the server IP. Done after install, update and restore,
     * so keys with the domain keep working on a new server.
     */
    suspend fun updateDomain(server: OwnServer): kotlin.Result<String> = withContext(Dispatchers.IO) {
        val d = server.domain.trim().lowercase()
        if (d.isBlank()) return@withContext kotlin.Result.success("")
        if (!d.endsWith(".duckdns.org") || server.duckToken.isBlank()) {
            return@withContext kotlin.Result.success("Домен $d: направьте его на ${server.host} у своего регистратора.")
        }
        runCatching {
            val sub = d.removeSuffix(".duckdns.org")
            val url = java.net.URL("https://www.duckdns.org/update?domains=" + java.net.URLEncoder.encode(sub, "UTF-8") +
                "&token=" + java.net.URLEncoder.encode(server.duckToken.trim(), "UTF-8") +
                "&ip=" + java.net.URLEncoder.encode(server.host.trim(), "UTF-8"))
            val c = (url.openConnection() as java.net.HttpURLConnection).apply { connectTimeout = 10000; readTimeout = 10000 }
            try {
                val text = c.inputStream.bufferedReader().use { it.readText() }.trim()
                if (!text.startsWith("OK")) error("DuckDNS отклонил обновление. Проверьте домен и токен.")
                RawLog.add("[DNS] $d -> ${server.host}")
                "Домен $d указывает на ${server.host}."
            } finally {
                c.disconnect()
            }
        }
    }

    /** Creates the owner's key (if missing) and the OBS profile on this device. */
    suspend fun ensureOwnKey(context: Context, server: OwnServer): kotlin.Result<OwnServer> {
        if (server.calls.isEmpty()) return kotlin.Result.success(server)
        val keys = AdminApi.listKeys(server).getOrElse { return kotlin.Result.failure(it) }
        val key = keys.firstOrNull { it.label == OWN_KEY_LABEL }
            ?: AdminApi.createKey(server, OWN_KEY_LABEL, server.calls.joinToString(","), 365, 3)
                .getOrElse { return kotlin.Result.failure(it) }
        val profiles = ProfilesStore(context)
        val existing = server.ownProfileId.takeIf { it.isNotBlank() }?.let { profiles.getProfileOnce(it) }
        val profile = (existing ?: ConnectionProfile(
            id = UUID.randomUUID().toString(), name = "", peer = "", vkHashes = "",
            workersPerHash = 9, listenPort = 9000, password = "",
        )).copy(
            name = "OBS · ${server.title}",
            peer = "${server.publicHost}:${server.dtlsPort}",
            vkHashes = ObsLinks.hashes(server, key),
            useGlobalHashes = false,
            password = key.password,
            kind = ConnectionProfile.KIND_OBS,
            rawPort = server.rawPort,
        )
        profiles.saveProfile(profile)
        val settings = SettingsStore(context)
        val current = settings.currentProfileId.first()
        if (current.isBlank() || existing == null || current == profile.id) {
            profiles.applyProfile(context, profile.id)
        }
        val updated = server.copy(ownProfileId = profile.id)
        OwnServerStore(context).save(updated)
        return kotlin.Result.success(updated)
    }

    /** Writes the server call list into every client and the own profile. */
    suspend fun syncCalls(context: Context, server: OwnServer): kotlin.Result<OwnServer> {
        OwnServerStore(context).save(server)
        val joined = server.calls.joinToString(",")
        if (joined.isNotBlank()) {
            val keys = AdminApi.listKeys(server).getOrElse { return kotlin.Result.failure(it) }
            for (k in keys) if (k.vkHash != joined) AdminApi.updateKey(server, k.password, vkHash = joined)
            if (server.ownProfileId.isNotBlank()) {
                com.wdtt.client.lite.TunnelActions.saveCallLink(context, server.ownProfileId, joined)
            }
        }
        return ensureOwnKey(context, server)
    }

    /** Adds one more VK call (up to 4): the first is the main one, the rest are backups. */
    suspend fun addCall(context: Context, server: OwnServer): kotlin.Result<OwnServer> {
        if (server.calls.size >= OwnServer.MAX_CALLS) {
            return kotlin.Result.failure(IllegalStateException("Добавлено максимальное число звонков: ${OwnServer.MAX_CALLS}."))
        }
        val hash = newCallHash(context).getOrElse { return kotlin.Result.failure(it) }
        return syncCalls(context, server.copy(vkHash = (server.calls + hash).joinToString(",")))
    }

    /** Replaces one call with a new one (when VK closed it). */
    suspend fun replaceCall(context: Context, server: OwnServer, old: String): kotlin.Result<OwnServer> {
        val hash = newCallHash(context).getOrElse { return kotlin.Result.failure(it) }
        return syncCalls(context, server.copy(vkHash = server.calls.map { if (it == old) hash else it }.joinToString(",")))
    }

    suspend fun removeCall(context: Context, server: OwnServer, hash: String): kotlin.Result<OwnServer> {
        val rest = server.calls.filterNot { it == hash }
        if (rest.isEmpty()) return kotlin.Result.failure(IllegalStateException("Нужен хотя бы один звонок."))
        return syncCalls(context, server.copy(vkHash = rest.joinToString(",")))
    }

    /**
     * A client: friend or relative. Gets every server call. In VK Teams mode a call
     * is not needed (the engine makes its own), so a client is created without one:
     * the server stores the "vkteams" placeholder as the hash.
     */
    suspend fun createClient(
        server: OwnServer, label: String, days: Int, devices: Int, password: String, warp: Boolean,
    ): kotlin.Result<ObsKey> {
        val hashes = server.calls.joinToString(",")
        return AdminApi.createKey(server, label.trim(), hashes, days, devices, password, warp)
    }

    /** Adds a client key as a profile on this device too (for checking it). */
    suspend fun addKeyAsProfile(context: Context, server: OwnServer, key: ObsKey) {
        ProfilesStore(context).saveProfile(
            ConnectionProfile(
                id = UUID.randomUUID().toString(),
                name = key.label.trim().ifBlank { "OBS · ${server.title}" },
                peer = "${server.publicHost}:${server.dtlsPort}",
                vkHashes = ObsLinks.hashes(server, key),
                workersPerHash = 9, listenPort = 9000, password = key.password,
                useGlobalHashes = false, kind = ConnectionProfile.KIND_OBS,
                rawPort = server.rawPort,
            )
        )
    }

    // ==================== Backup ====================

    /** A backup kept inside the app (one per server, the latest). */
    data class LocalBackup(val file: File, val serverTitle: String, val host: String, val createdAt: Long, val keys: Int)

    private fun backupDir(context: Context) = File(context.filesDir, "backups").apply { mkdirs() }

    private fun wrap(server: OwnServer, raw: String): String =
        JSONObject(raw).apply {
            put("obs_server_name", server.title)
            put("obs_server_host", server.host)
            put("obs_calls", server.calls.joinToString(","))
            put("obs_domain", server.domain)
            put("obs_duck_token", server.duckToken)
        }.toString()

    /** Fetches the backup from the server and keeps it inside the app. */
    suspend fun backupToApp(context: Context, server: OwnServer): kotlin.Result<LocalBackup> = withContext(Dispatchers.IO) {
        val raw = AdminApi.backup(server).getOrElse { return@withContext kotlin.Result.failure(it) }
        val f = File(backupDir(context), "${server.id}.json")
        f.writeText(wrap(server, raw))
        kotlin.Result.success(describe(f) ?: LocalBackup(f, server.title, server.host, System.currentTimeMillis() / 1000, 0))
    }

    /** Saves a fresh backup to Downloads; returns the file place for the message. */
    suspend fun backupToDownloads(context: Context, server: OwnServer): kotlin.Result<String> = withContext(Dispatchers.IO) {
        val local = backupToApp(context, server).getOrElse { return@withContext kotlin.Result.failure(it) }
        runCatching {
            val safe = server.title.replace(Regex("[^A-Za-z0-9А-Яа-я._-]"), "_")
            val name = "OBS-backup-$safe-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".json"
            val bytes = local.file.readBytes()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: error("Не удалось создать файл.")
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("Не удалось записать файл.")
                "Загрузки/$name"
            } else {
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
                File(dir, name).apply { writeBytes(bytes) }.absolutePath
            }
        }
    }

    private fun describe(f: File): LocalBackup? = runCatching {
        val o = JSONObject(f.readText())
        val keys = o.optJSONObject("database")?.optJSONObject("passwords")?.length() ?: 0
        LocalBackup(f, o.optString("obs_server_name"), o.optString("obs_server_host"), o.optLong("created_at"), keys)
    }.getOrNull()

    fun localBackups(context: Context): List<LocalBackup> =
        backupDir(context).listFiles { f -> f.extension == "json" }.orEmpty()
            .mapNotNull { describe(it) }.sortedByDescending { it.createdAt }

    /** Automatic backup into the app at most once in 6 hours per server. */
    suspend fun autoBackup(context: Context, server: OwnServer) {
        val f = File(backupDir(context), "${server.id}.json")
        if (f.exists() && System.currentTimeMillis() - f.lastModified() < 6 * 3600_000L) return
        backupToApp(context, server)
    }

    suspend fun readBackupUri(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
        context.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
            ?: error("Не удалось прочитать файл.")
    }

    /**
     * Uploads a backup to [server]: the clients keep their passwords and devices.
     * The server restarts; then the calls and the own profile are written again.
     */
    suspend fun restore(context: Context, server: OwnServer, backupJson: String): kotlin.Result<Pair<OwnServer, Int>> {
        val o = runCatching { JSONObject(backupJson) }.getOrNull()
        if (o == null || o.optString("format") != "obs-wdtt-backup-1") {
            return kotlin.Result.failure(IllegalStateException("Файл не является резервной копией OBS."))
        }
        // Only what the server reads.
        val payload = JSONObject().apply {
            put("format", o.optString("format"))
            put("created_at", o.optLong("created_at"))
            put("database", o.opt("database"))
            o.optString("wg_keys").takeIf { it.isNotBlank() }?.let { put("wg_keys", it) }
            o.opt("warp")?.let { put("warp", it) }
        }.toString()
        val count = AdminApi.restore(server, payload).getOrElse { return kotlin.Result.failure(it) }
        var updated = server
        val backupCalls = o.optString("obs_calls")
        if (updated.calls.isEmpty() && backupCalls.isNotBlank()) updated = updated.copy(vkHash = backupCalls)
        // The domain moves with the clients: their keys point to it, now it points here.
        val backupDomain = o.optString("obs_domain")
        if (updated.domain.isBlank() && backupDomain.isNotBlank()) {
            updated = updated.copy(domain = backupDomain, duckToken = o.optString("obs_duck_token"))
        }
        OwnServerStore(context).save(updated)
        updateDomain(updated).onFailure { RawLog.add("[DNS] ${it.message}") }
        // The service restarts: wait until the admin API answers again.
        for (i in 0 until 20) {
            kotlinx.coroutines.delay(1500)
            if (AdminApi.listKeys(updated).isSuccess) break
        }
        updated = syncCalls(context, updated).getOrElse { updated }
        return kotlin.Result.success(updated to count)
    }

    /**
     * Edits the server in place. The same IP: only the SSH access is saved. A new IP
     * (a move to another VPS): a fresh backup of the clients is taken from the old
     * server (or the last one saved in the app), the server is installed on the new
     * IP with the same settings, the clients, the server's WireGuard keys and WARP
     * are loaded into it, and the domain is pointed at it. Clients keep their keys:
     * with a domain in the keys they need to change nothing.
     */
    suspend fun editInPlace(
        context: Context, server: OwnServer,
        host: String, login: String, sshPort: Int, password: String,
        onStep: (String) -> Unit = {},
    ): kotlin.Result<OwnServer> {
        val newHost = host.trim()
        val edited = server.copy(
            host = newHost, sshLogin = login.ifBlank { "root" }, sshPort = sshPort,
            sshPassword = password.ifBlank { server.sshPassword },
        )
        if (newHost == server.host.trim()) {
            OwnServerStore(context).save(edited)
            return kotlin.Result.success(edited)
        }
        onStep("Сохраняю клиентов со старого сервера…")
        val fresh = backupToApp(context, server)
        val backupFile = File(backupDir(context), "${server.id}.json")
        if (fresh.isFailure && !backupFile.exists()) {
            return kotlin.Result.failure(IllegalStateException(
                "Старый сервер недоступен, а резервной копии клиентов в приложении нет. Перенос остановлен, чтобы не потерять клиентов.",
            ))
        }
        if (fresh.isFailure) RawLog.add("[MOVE] old server unreachable, using the backup saved in the app")
        val backupJson = backupFile.readText()
        onStep("Устанавливаю сервер на $newHost…")
        deployError.value = null
        val deployed = deploy(context, edited).getOrElse {
            deployError.value = it.message
            return kotlin.Result.failure(it)
        }
        onStep("Переношу клиентов…")
        val (restored, count) = restore(context, deployed, backupJson).getOrElse {
            return kotlin.Result.failure(IllegalStateException("Сервер установлен, но клиенты не перенесены: ${it.message}. Восстановите их из резервной копии вручную."))
        }
        RawLog.add("[MOVE] server moved to $newHost, clients: $count")
        return kotlin.Result.success(restored)
    }
}
