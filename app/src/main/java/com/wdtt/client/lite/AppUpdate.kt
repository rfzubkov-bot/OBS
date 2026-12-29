package com.wdtt.client.lite

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import kotlinx.coroutines.flow.first
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.security.MessageDigest

/**
 * Updates from GitHub releases of this repository, as in the original qWDTT:
 * a `v1.2.3` tag builds signed APKs per ABI plus SHA256SUMS.txt, the app reads the
 * latest release, downloads the APK for this device, checks the sum and opens the installer.
 * Android itself refuses an APK signed with another key, so only our builds install.
 */
object AppUpdate {
    const val REPO = "rfzubkov-bot/OBS"
    private const val LATEST_URL = "https://api.github.com/repos/$REPO/releases/latest"
    const val RELEASES_PAGE = "https://github.com/$REPO/releases"

    /**
     * Local entrance the Go client opens into the RAW tunnel for GitHub releases only
     * (go_client/release_proxy.go). The app is left out of its own VPN, so without it
     * the check goes directly and fails on networks with whitelists.
     */
    const val TUNNEL_PROXY = "127.0.0.1:9124"

    /** The client reported that the entrance is open. */
    @Volatile var tunnelReady: Boolean = false

    data class Release(
        val version: String,
        val notes: String,
        val apkName: String,
        val apkUrl: String,
        val sumsUrl: String?,
        val pageUrl: String,
    )

    sealed interface Check {
        data class Available(val release: Release) : Check
        data object UpToDate : Check
        data object Failed : Check
    }

    sealed interface Download {
        data class Progress(val fraction: Float) : Download
        data class Done(val file: File) : Download
        data class Error(val message: String) : Download
    }

    /** Newer release found by the last check; the home screen marks the gear with a dot. */
    val available = kotlinx.coroutines.flow.MutableStateFlow<Release?>(null)

    @Volatile private var lastAutoCheckMs = 0L

    /**
     * 2.2.17: обновления проверяются при открытии приложения (и кнопкой «Проверить»), системная
     * фоновая задача отключена; при включённом VPN — [whileConnected]. Повтор чаще раза в минуту не идёт в сеть (время — на диске).
     */
    suspend fun checkIfDue(context: Context) {
        lastAutoCheckMs = System.currentTimeMillis()
        check(context, "открытие приложения")
    }

    /** Последний результат проверки без запроса в сеть (экран настроек). */
    fun lastResult(): Check? = lastCheck

    /**
     * 2.2.12 sometimes ran hundreds of overlapping checks for minutes (phones heated up, GitHub answered 403):
     * now one check runs at a time, callers that come while it runs get its result, and a result is reused
     * for [CHECK_REUSE_MS] unless the user presses «Проверить».
     */
    // 2.2.47: было 10 минут — релиз, вышедший сразу после проверки, при открытии не находился (журнал 25.12).
    internal const val CHECK_REUSE_MS = 60_000L
    private const val CHECK_TIMEOUT_MS = 90_000L
    private val checkLock = kotlinx.coroutines.sync.Mutex()
    @Volatile private var lastCheck: Check? = null
    @Volatile private var lastCheckMs = 0L

    internal fun reusable(lastMs: Long, nowMs: Long, force: Boolean): Boolean =
        !force && lastMs > 0 && nowMs - lastMs in 0 until CHECK_REUSE_MS

    /** 2.2.16: фоновая задача проверяет не чаще раза в столько (время — на диске). */
    internal const val BACKGROUND_GAP_MS = 6 * 3600_000L

    /**
     * 2.2.16: пропустить проверку по времени прошлой, сохранённому на диске. В 2.2.15 защита была
     * только в памяти, а фоновая задача на vivo запускалась сотни раз в минуту — 1204 проверки за сутки.
     */
    internal fun skipByDisk(source: String, lastMs: Long, nowMs: Long, force: Boolean): Boolean {
        if (force || lastMs <= 0 || nowMs < lastMs) return false
        val gap = if (source == SOURCE_BACKGROUND) BACKGROUND_GAP_MS else CHECK_REUSE_MS
        return nowMs - lastMs < gap
    }
    const val SOURCE_BACKGROUND = "фоновая задача"
    private const val PREFS_CHECK = "obs_update_check"

    private fun recent(force: Boolean): Check? =
        lastCheck?.takeIf { reusable(lastCheckMs, System.currentTimeMillis(), force) }

    fun installedVersion(context: Context): String =
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()

    /** The latest GitHub release of [REPO]; null if GitHub did not answer or has no APK for this device. */
    private fun checkGitHub(): Release? = runCatching { parse(JSONObject(get(LATEST_URL))) }
        .onFailure { RawLog.add("[UPDATE] GitHub: ${it.javaClass.simpleName}: ${it.message}") }
        .getOrNull()

    /**
     * OBS updates come from GitHub releases (2.2.11) and, as a fallback, from the user's own servers: every server the app manages and
     * the servers of its profiles. The owner places the APK there with «Обновить сервер».
     */
    private suspend fun obsServerHosts(context: Context): List<String> {
        val own = runCatching { com.wdtt.client.servers.OwnServerStore(context).all().map { "${it.host.trim()}:${it.dtlsPort}" } }.getOrDefault(emptyList())
        val profiles = runCatching {
            com.wdtt.client.ProfilesStore(context).profiles.first().map { it.peer.trim() }
        }.getOrDefault(emptyList())
        return (own + profiles).filter { it.isNotBlank() }.distinct()
    }

    private fun checkServer(peer: String): Release? = runCatching {
        val host = com.wdtt.client.PeerAddress.host(peer)
        val h = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        val base = "http://$h:${ProfileStatusClient.apiPortFor(peer)}/obs"
        val conn = (URL("$base/version").openConnection() as HttpURLConnection).apply {
            connectTimeout = 4000; readTimeout = 4000; useCaches = false
        }
        try {
            if (conn.responseCode != 200) return@runCatching null
            val version = JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optString("version").ifBlank { return@runCatching null }
            Release(version, "", "obs.apk", "$base/obs.apk", "$base/SHA256SUMS.txt", "")
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    suspend fun check(context: Context, source: String = "приложение", force: Boolean = false): Check {
        recent(force)?.let { return it }
        val disk = context.applicationContext.getSharedPreferences(PREFS_CHECK, Context.MODE_PRIVATE)
        if (skipByDisk(source, disk.getLong("last_ms", 0L), System.currentTimeMillis(), force)) {
            return lastCheck ?: restoreFound(context) ?: Check.UpToDate
        }
        val startedWaiting = System.currentTimeMillis()
        return checkLock.withLock {
            // Someone else finished a check while this caller waited for the lock: use it.
            lastCheck?.takeIf { lastCheckMs >= startedWaiting }?.let { return@withLock it }
            recent(force)?.let { return@withLock it }
            if (skipByDisk(source, disk.getLong("last_ms", 0L), System.currentTimeMillis(), force)) {
                return@withLock lastCheck ?: restoreFound(context) ?: Check.UpToDate
            }
            // Время — на диск до проверки: параллельные и повторные запуски её не повторят.
            disk.edit().putLong("last_ms", System.currentTimeMillis()).commit()
            RawLog.add("[UPDATE] проверка обновлений: $source (pid ${android.os.Process.myPid()})")
            val checked = kotlinx.coroutines.withTimeoutOrNull(CHECK_TIMEOUT_MS) { checkNow(context) } ?: Check.Failed.also {
                RawLog.add("[UPDATE] проверка не уложилась в ${CHECK_TIMEOUT_MS / 1000} с")
            }
            if (checked != Check.Failed) saveFound(context, (checked as? Check.Available)?.release)
            val result = if (checked == Check.Failed) restoreFound(context) ?: checked else checked
            lastCheck = result
            lastCheckMs = System.currentTimeMillis()
            result
        }
    }

    private suspend fun checkNow(context: Context): Check = withContext(Dispatchers.IO) {
        try {
            val installed = installedVersion(context)
            val github = checkGitHub()?.also { RawLog.add("[UPDATE] GitHub offers ${it.version}") }
            val servers = obsServerHosts(context).mapNotNull { host ->
                checkServer(host)?.also { RawLog.add("[UPDATE] $host offers ${it.version}") }
            }
            // GitHub first: on equal versions its release (notes, page) wins.
            val found = listOfNotNull(github) + servers
            // Без ответа GitHub старая версия на своём сервере ещё не значит, что новой нет.
            if (github == null && found.none { isNewer(installed, it.version) }) return@withContext Check.Failed
            val release = found.filter { isNewer(installed, it.version) }.maxWithOrNull { a, b ->
                if (isNewer(a.version, b.version)) 1 else if (isNewer(b.version, a.version)) -1 else 0
            } ?: found.firstOrNull() ?: return@withContext Check.UpToDate.also { available.value = null }
            RawLog.add("[UPDATE] latest ${release.version}, installed $installed")
            if (isNewer(installedVersion(context), release.version)) {
                available.value = release
                Check.Available(release)
            } else {
                available.value = null
                Check.UpToDate
            }
        } catch (e: Exception) {
            RawLog.add("[UPDATE] check failed: ${e.javaClass.simpleName}: ${e.message}")
            Check.Failed
        }
    }

    private const val KEY_FOUND = "found"

    /** Найденная версия на диске: переживает закрытие приложения до установки. */
    internal fun saveFound(context: Context, r: Release?) {
        val json = r?.let {
            JSONObject().put("version", it.version).put("notes", it.notes).put("apkName", it.apkName)
                .put("apkUrl", it.apkUrl).put("sumsUrl", it.sumsUrl ?: "").put("pageUrl", it.pageUrl).toString()
        }
        context.getSharedPreferences(PREFS_CHECK, Context.MODE_PRIVATE).edit().putString(KEY_FOUND, json).apply()
    }

    /** Сохранённая версия, если она новее установленной. */
    internal fun restoreFound(context: Context): Check.Available? {
        val j = context.getSharedPreferences(PREFS_CHECK, Context.MODE_PRIVATE).getString(KEY_FOUND, null)
            ?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        val r = Release(
            j.optString("version"), j.optString("notes"), j.optString("apkName"), j.optString("apkUrl"),
            j.optString("sumsUrl").ifBlank { null }, j.optString("pageUrl"),
        )
        if (!isNewer(installedVersion(context), r.version)) return null
        available.value = r
        return Check.Available(r).also { lastCheck = it }
    }

    /** Доля загрузки; null — загрузки нет. Общая для карточки и настроек. */
    val progress = kotlinx.coroutines.flow.MutableStateFlow<Float?>(null)
    val error = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    private val installScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    /** 2.2.47: загрузка живёт вместе с приложением: уход с экрана её обрывал, и она начиналась с нуля. */
    fun downloadAndInstall(context: Context, release: Release, background: Boolean = false, byUser: Boolean = true) {
        if (!progress.compareAndSet(null, 0f)) return
        error.value = null
        val app = context.applicationContext
        installScope.launch {
            try {
                download(app, release).collect { d ->
                    when (d) {
                        is Download.Progress -> progress.value = d.fraction
                        is Download.Done -> {
                            // Установка закрывает приложение и оборвала бы установку сервера.
                            com.wdtt.client.servers.SshDeployer.progress.first { !it.running }
                            if (background && !awaitQuiet(app)) {
                                RawLog.add("[UPDATE] фоновая установка отложена: телефоном пользуются")
                                return@collect
                            }
                            markAuto(app, release.version)
                            // Through the system installer session: OBS becomes the installer of the
                            // app, so the next updates install by themselves (Android 12+).
                            // 2.2.63: окно установки — только по нажатию «Обновить».
                            runCatching { AppUpdateWorker.installSilently(app, d.file, release.version, byUser) }
                                .recoverCatching { if (byUser) install(app, d.file) else throw it }
                                .onFailure {
                                    RawLog.add("[UPDATE] install failed: ${it.message}")
                                    error.value = "Не удалось установить обновление."
                                }
                        }
                        is Download.Error -> error.value = d.message
                    }
                }
            } finally {
                progress.value = null
            }
        }
    }

    /** Фоновая проверка при включённом VPN — не чаще. */
    internal const val VPN_CHECK_GAP_MS = 3 * 3600_000L
    /** За 5 минут прошло больше — через VPN что-то качают, не прерываем. */
    internal const val BUSY_BYTES = 20L * 1024 * 1024
    private const val QUIET_WAIT_MS = 30 * 60_000L
    private const val QUIET_STEP_MS = 30_000L

    internal fun backgroundDue(lastMs: Long, nowMs: Long, bytes: Long): Boolean =
        bytes < BUSY_BYTES && nowMs - lastMs !in 0 until VPN_CHECK_GAP_MS

    /** Экран выключен, нет звонка и музыки: перерыв связи на несколько секунд не помешает. */
    private fun quiet(context: Context): Boolean {
        val audio = context.getSystemService(android.media.AudioManager::class.java)
        return context.getSystemService(android.os.PowerManager::class.java)?.isInteractive == false &&
            (audio == null || (audio.mode == android.media.AudioManager.MODE_NORMAL && !audio.isMusicActive))
    }

    /** Файл уже скачан: ждём выключенного экрана или открытого OBS (тогда ставим, как при открытии). */
    private suspend fun awaitQuiet(context: Context): Boolean = kotlinx.coroutines.withTimeoutOrNull(QUIET_WAIT_MS) {
        while (!quiet(context) && !com.wdtt.client.MainActivity.isForeground) kotlinx.coroutines.delay(QUIET_STEP_MS)
        true
    } ?: false

    /**
     * 2.2.53: обновление без открытия приложения, пока включён VPN. Вызывается замером батареи раз
     * в 5 минут: своих будильников и системных задач нет (в 2.2.12–2.2.16 они грели vivo).
     * Версию, от которой отказалась система, фон второй раз не ставит: её предложит открытое приложение.
     */
    fun whileConnected(context: Context, bytes: Long) {
        val app = context.applicationContext
        if (!com.wdtt.client.TunnelManager.running.value || com.wdtt.client.MainActivity.isForeground || !quiet(app)) return
        val disk = app.getSharedPreferences(PREFS_CHECK, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!backgroundDue(disk.getLong("vpn_ms", 0L), now, bytes)) return
        disk.edit().putLong("vpn_ms", now).apply()
        installScope.launch {
            val found = (check(app, "VPN включён", force = true) as? Check.Available)?.release ?: return@launch
            if (disk.getString("auto_version", null) == found.version) return@launch
            autoInstall(app, background = true)
        }
    }

    /** 2.2.45: найденная версия скачивается и ставится сама; после неудачной загрузки — снова при следующем открытии. */
    suspend fun autoInstall(context: Context, background: Boolean = false) {
        val rel = available.value ?: return
        val later = LiteSettings(context).updatePostponed.first()
        if (later != null && later.first == rel.version && System.currentTimeMillis() < later.second) return
        if (progress.value != null || !autoDue(context, rel.version)) return
        if (!canInstall(context)) {
            UpdateBlock.set(context, UpdateBlock.Kind.PERMISSION, rel.version)
            return
        }
        RawLog.add("[UPDATE] автоматическая загрузка ${rel.version} · ${UpdateBlock.installerInfo(context)}")
        downloadAndInstall(context, rel, background, byUser = false)
    }

    internal fun parse(json: JSONObject): Release? {
        if (json.optBoolean("draft") || json.optBoolean("prerelease")) return null
        val version = json.optString("tag_name").removePrefix("v").ifBlank { return null }
        val assets = json.optJSONArray("assets") ?: return null
        val apks = mutableListOf<Pair<String, String>>()
        var sums: String? = null
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            val name = a.optString("name")
            val url = a.optString("browser_download_url")
            if (name.endsWith(".apk")) apks += name to url
            if (name == "SHA256SUMS.txt") sums = url
        }
        val apk = pickApk(apks.map { it.first }, Build.SUPPORTED_ABIS.toList())
            ?.let { n -> apks.first { it.first == n } } ?: return null
        return Release(
            version = version,
            notes = json.optString("body").trim(),
            apkName = apk.first,
            apkUrl = apk.second,
            sumsUrl = sums,
            pageUrl = json.optString("html_url").ifBlank { RELEASES_PAGE },
        )
    }

    /** The APK built for the device's preferred ABI, else the universal one. */
    internal fun pickApk(names: List<String>, deviceAbis: List<String>): String? {
        for (abi in deviceAbis) names.firstOrNull { it.contains("-$abi.") || it.contains("-$abi-") }?.let { return it }
        return names.firstOrNull { it.contains("universal") }
    }

    /** Semantic version compare: 1.2.10 > 1.2.9; a release beats its own -beta. */
    internal fun isNewer(local: String, remote: String): Boolean {
        fun parts(v: String): Pair<List<Int>, String?> {
            val core = v.substringBefore('-')
            val pre = v.substringAfter('-', "").ifBlank { null }
            return core.split('.').map { it.toIntOrNull() ?: 0 } to pre
        }
        val (l, lp) = parts(local.trim().removePrefix("v"))
        val (r, rp) = parts(remote.trim().removePrefix("v"))
        for (i in 0 until maxOf(l.size, r.size)) {
            val a = l.getOrElse(i) { 0 }
            val b = r.getOrElse(i) { 0 }
            if (a != b) return b > a
        }
        return lp != null && rp == null
    }

    fun download(context: Context, release: Release): Flow<Download> = flow {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, release.apkName)
        var conn: HttpURLConnection? = null
        try {
            conn = connect(release.apkUrl)
            val total = conn.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            conn.inputStream.use { input ->
                file.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastEmit = 0f
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val f = done.toFloat() / total
                            if (f - lastEmit >= 0.01f) { lastEmit = f; emit(Download.Progress(f)) }
                        }
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            val expected = release.sumsUrl?.let { url ->
                get(url).lines().firstNotNullOfOrNull { line ->
                    val parts = line.trim().split(Regex("\\s+"), limit = 2)
                    if (parts.size == 2 && parts[1].trimStart('*', '.', '/') == release.apkName) parts[0].lowercase() else null
                }
            }
            if (expected != null && expected != actual) {
                file.delete()
                RawLog.add("[UPDATE] checksum mismatch: $actual != $expected")
                emit(Download.Error("Файл обновления повреждён."))
                return@flow
            }
            emit(Download.Done(file))
        } catch (e: Exception) {
            file.delete()
            RawLog.add("[UPDATE] download failed: ${e.javaClass.simpleName}: ${e.message}")
            emit(Download.Error("Не удалось скачать обновление."))
        } finally {
            conn?.disconnect()
        }
    }.flowOn(Dispatchers.IO)

    private const val AUTO_RETRY_MS = 24 * 3600_000L

    /** Одна и та же версия сама ставится не чаще раза в сутки: отказ в системном окне не повторяется при каждом открытии. */
    internal fun autoDue(triedVersion: String?, triedMs: Long, version: String, nowMs: Long): Boolean =
        triedVersion != version || nowMs - triedMs !in 0 until AUTO_RETRY_MS

    fun autoDue(context: Context, version: String): Boolean {
        val p = context.getSharedPreferences(PREFS_CHECK, Context.MODE_PRIVATE)
        return autoDue(p.getString("auto_version", null), p.getLong("auto_ms", 0L), version, System.currentTimeMillis())
    }

    fun markAuto(context: Context, version: String) =
        context.getSharedPreferences(PREFS_CHECK, Context.MODE_PRIVATE).edit()
            .putString("auto_version", version).putLong("auto_ms", System.currentTimeMillis()).apply()

    /** False until the user allows this app to install apps (Android 8+). */
    fun canInstall(context: Context): Boolean = context.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(context: Context) {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    fun install(context: Context, file: File) = context.startActivity(installIntent(context, file))

    /** Обычное окно установки Android. */
    fun installIntent(context: Context, file: File): Intent =
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(
                FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file),
                "application/vnd.android.package-archive",
            )
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)

    /** Through the running tunnel first, then directly; without the tunnel — directly. */
    internal fun routes(tunnelUp: Boolean = tunnelReady && com.wdtt.client.TunnelManager.running.value): List<Proxy> {
        if (!tunnelUp) return listOf(Proxy.NO_PROXY)
        val (host, port) = TUNNEL_PROXY.split(':').let { it[0] to it[1].toInt() }
        return listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress(host, port)), Proxy.NO_PROXY)
    }

    /** [url] opened by the first route that answers with 2xx. */
    private fun connect(url: String): HttpURLConnection {
        var last: Exception? = null
        for (route in routes()) {
            val way = if (route == Proxy.NO_PROXY) "directly" else "through the tunnel"
            val conn = open(url, route)
            try {
                val code = conn.responseCode
                if (code in 200..299) {
                    if (route != Proxy.NO_PROXY) RawLog.add("[UPDATE] ${URL(url).host} $way")
                    return conn
                }
                last = IllegalStateException("HTTP $code")
            } catch (e: Exception) {
                last = e
            }
            conn.disconnect()
            RawLog.add("[UPDATE] ${URL(url).host} $way: ${last?.javaClass?.simpleName}: ${last?.message}")
        }
        throw last ?: IllegalStateException("no route")
    }

    private fun open(url: String, route: Proxy): HttpURLConnection =
        (URL(url).openConnection(route) as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "OBS-Client")
        }

    private fun get(url: String): String {
        val conn = connect(url)
        try {
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
