package com.wdtt.client.servers

import com.wdtt.client.SettingsStore
import android.content.Context
import com.jcraft.jsch.ChannelExec
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.wdtt.client.lite.RawLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.security.SecureRandom
import java.util.Properties

/**
 * Installs the WDTT server on a VPS over SSH: uploads deploy.sh and the server
 * binary from the assets, runs the script as root, reads the admin TLS pin back.
 * Ported from qWDTT (DeployTab.kt).
 */
object SshDeployer {

    data class Progress(val running: Boolean = false, val fraction: Float = 0f, val step: String = "", val log: List<String> = emptyList())

    private val _progress = MutableStateFlow(Progress())
    val progress: StateFlow<Progress> = _progress.asStateFlow()

    data class Result(val ok: Boolean, val message: String, val adminToken: String = "", val certPin: String = "", val mainPassword: String = "")

    private const val CMD_TIMEOUT = 15 * 60 * 1000L

    /** Install log on disk (see DeployLogExport); set by [attach]. */
    @Volatile private var logFile: File? = null
    @Volatile private var appContext: Context? = null

    const val KEY_CHANGED = "Ключ сервера изменился. Подключение отменено."

    fun attach(context: Context) {
        appContext = context.applicationContext
        if (logFile == null) logFile = DeployLogExport.persistentFile(context.applicationContext)
    }

    private fun log(line: String) {
        RawLog.add("[DEPLOY] $line")
        runCatching { logFile?.appendText(line + "\n") }
        _progress.value = _progress.value.copy(log = (_progress.value.log + line).takeLast(200))
    }

    private fun step(fraction: Float, text: String) {
        _progress.value = _progress.value.copy(fraction = fraction, step = text)
        log(text)
    }

    fun randomSecret(len: Int = 32): String {
        val abc = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        val rnd = SecureRandom()
        return (1..len).map { abc[rnd.nextInt(abc.length)] }.joinToString("")
    }

    private fun shellQuote(v: String) = "'" + v.replace("'", "'\"'\"'") + "'"

    private fun rootCommand(command: String): String {
        val q = shellQuote(command)
        return "if [ \"\$(id -u)\" = \"0\" ]; then bash -c $q; " +
            "elif command -v sudo >/dev/null 2>&1; then sudo -S -p '' bash -c $q; " +
            "else echo 'error: root privileges required and sudo not found'; exit 1; fi"
    }

    private fun open(server: OwnServer): Session {
        val jsch = JSch()
        // 2.2.26: ключ сервера запоминается; изменившийся отклоняется (см. HostKeys).
        HostKeys.added.value = null
        jsch.hostKeyRepository = HostKeys.of(requireNotNull(appContext))
        if (server.usesKey) {
            jsch.addIdentity(
                "deploy-key",
                server.sshPrivateKey.trim().toByteArray(Charsets.UTF_8),
                null,
                server.sshKeyPassphrase.takeIf { it.isNotBlank() }?.toByteArray(Charsets.UTF_8),
            )
        }
        val session = jsch.getSession(server.sshLogin.ifBlank { "root" }, server.host.trim(), server.sshPort)
        if (!server.usesKey) session.setPassword(server.sshPassword)
        session.setConfig(Properties().apply {
            put("StrictHostKeyChecking", "yes")
            put("ServerAliveInterval", "10")
            put("ServerAliveCountMax", "6")
            put("PreferredAuthentications", if (server.usesKey) "publickey" else "password,keyboard-interactive")
        })
        try {
            session.connect(20000)
        } catch (e: com.jcraft.jsch.JSchException) {
            if (e.message?.contains("HostKey", true) == true) throw java.io.IOException(KEY_CHANGED, e)
            throw e
        }
        HostKeys.added.value?.let { log("Ключ сервера запомнен: ${it.second}") }
        return session
    }

    /** Runs a command, feeding the sudo password on stdin; WDTT_PROGRESS lines move the bar. */
    private fun exec(session: Session, sudoPass: String, command: String, timeout: Long = CMD_TIMEOUT, quiet: Boolean = false): String {
        val ch = session.openChannel("exec") as ChannelExec
        val out = StringBuilder()
        try {
            ch.setCommand(command)
            val stdin = ch.outputStream
            val stdout = ch.inputStream.bufferedReader()
            val stderr = ch.errStream.bufferedReader()
            ch.connect(15000)
            runCatching { stdin.write("$sudoPass\n".toByteArray()); stdin.flush() }
            val progressRe = Regex("^WDTT_PROGRESS\\|(\\d+\\.?\\d*)\\|(.+)$")
            val ansi = Regex("\u001B\\[[;\\d]*m")
            val start = System.currentTimeMillis()
            while (!ch.isClosed || stdout.ready() || stderr.ready()) {
                if (System.currentTimeMillis() - start > timeout) {
                    out.appendLine("error: timeout")
                    break
                }
                var any = false
                if (stdout.ready()) {
                    stdout.readLine()?.let { raw ->
                        any = true
                        val line = raw.replace(ansi, "")
                        val m = progressRe.find(line.trim())
                        if (m != null) {
                            val p = (m.groupValues[1].toFloatOrNull() ?: 0f).let { if (it > 1f) it / 100f else it }
                            step(0.1f + p.coerceIn(0f, 1f) * 0.85f, m.groupValues[2])
                        } else {
                            out.appendLine(line)
                            if (!quiet && line.isNotBlank()) log(line)
                        }
                    }
                }
                if (stderr.ready()) {
                    stderr.readLine()?.let { raw ->
                        any = true
                        val line = raw.replace(ansi, "")
                        out.appendLine(line)
                        if (!quiet && line.isNotBlank() && !line.contains("password for")) log(line)
                    }
                }
                if (!any) Thread.sleep(80)
            }
        } finally {
            runCatching { ch.disconnect() }
        }
        return out.toString()
    }

    private fun upload(session: Session, local: File, remote: String) {
        val sftp = session.openChannel("sftp") as ChannelSftp
        try {
            sftp.connect(15000)
            sftp.put(local.absolutePath, remote)
        } finally {
            runCatching { sftp.disconnect() }
        }
    }

    private fun copyAsset(context: Context, name: String, to: File) {
        context.assets.open(name).use { i -> to.outputStream().use { o -> i.copyTo(o) } }
    }

    suspend fun deploy(context: Context, server: OwnServer): Result = withContext(Dispatchers.IO) {
        if (_progress.value.running) return@withContext Result(false, "Установка уже выполняется.")
        attach(context)
        runCatching { logFile?.writeText("") }
        _progress.value = Progress(running = true)
        log("Установка на ${server.host}:${server.sshPort}, пользователь ${server.sshLogin}, вход по " + if (server.usesKey) "SSH-ключу" else "паролю")
        val adminToken = server.adminToken.ifBlank { randomSecret(40) }
        val mainPassword = server.mainPassword.ifBlank { randomSecret(16) }
        val tmp = File(context.cacheDir, "deploy-${System.nanoTime()}").apply { mkdirs() }
        var session: Session? = null
        try {
            step(0.02f, "Подключение к ${server.host}…")
            session = open(server)
            step(0.05f, "Подключение установлено.")

            // Unix line endings only: a CRLF script breaks bash on the server.
            val script = File(tmp, "deploy.sh")
            script.writeText(context.assets.open("deploy.sh").bufferedReader().use { it.readText() }.replace("\r", ""))
            val binary = File(tmp, "server"); copyAsset(context, "server", binary)
            val tokenFile = File(tmp, "admin.token").apply { writeText(adminToken) }
            val passFile = File(tmp, "main.password").apply { writeText(mainPassword) }
            val botFile = File(tmp, "bot.token").apply { writeText("") }

            val arch = exec(session, server.sshPassword, "uname -m", 15000, quiet = true).trim()
            if (arch.isNotBlank() && arch != "x86_64" && arch != "amd64") {
                return@withContext Result(false, "Архитектура сервера $arch не поддерживается. Нужен сервер x86_64.").also { finish(it) }
            }

            step(0.07f, "Загрузка файлов на сервер…")
            upload(session, script, "/tmp/deploy.sh")
            upload(session, binary, "/tmp/wdtt-server")
            upload(session, tokenFile, "/tmp/wdtt-admin.token")
            upload(session, passFile, "/tmp/wdtt-main.password")
            upload(session, botFile, "/tmp/wdtt-bot.token")

            step(0.1f, "Установка сервера…")
            val appVersion = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull().orEmpty()
                .filter { it.isLetterOrDigit() || it == '.' || it == '-' }
            val env = "WDTT_DNS_SERVERS=${shellQuote(SettingsStore.parseIpv4List(server.dns).ifEmpty { SettingsStore.parseIpv4List(SettingsStore.DEFAULT_SERVER_DNS) }.joinToString(","))} WDTT_DTLS_PORT=${server.dtlsPort} " +
                "WDTT_WG_PORT=${server.wgPort} WDTT_SSH_PORT=${server.sshPort} WDTT_ADMIN_PORT=${server.adminPort} " +
                "WDTT_RAW_PORT=${server.rawPort}" +
                (if (server.separate) " WDTT_INSTANCE=${server.instance}" else "")
            // The installer runs on the server by itself (setsid + nohup) and writes its
            // output to a file: a dropped SSH session (bad network, the phone pausing the
            // app) no longer kills it half way. The app reads the file and reconnects.
            val runner = File(tmp, "run.sh").apply {
                writeText(
                    "#!/bin/bash\n" +
                        "rm -f $REMOTE_STATUS /tmp/.wdtt-sudo\n" +
                        "sed -i 's/\\r$//' /tmp/deploy.sh\n" +
                        "chmod 600 /tmp/wdtt-admin.token /tmp/wdtt-main.password /tmp/wdtt-bot.token\n" +
                        // deploy.sh wipes /etc/wdtt except passwords.json: keep the WARP account and state.
                        "cp -a ${server.configDir}/warp.json /tmp/wdtt-warp.json 2>/dev/null\n" +
                        "env $env bash /tmp/deploy.sh > $REMOTE_LOG 2>&1 < /dev/null\n" +
                        "code=$?\n" +
                        "if [ -f /tmp/wdtt-warp.json ] && [ ! -f ${server.configDir}/warp.json ]; then install -m 600 /tmp/wdtt-warp.json ${server.configDir}/warp.json; systemctl restart ${server.serviceName}; echo 'WARP: настройки сохранены' >> $REMOTE_LOG; fi\n" +
                        "rm -f /tmp/wdtt-warp.json\n" +
                        "if [ \$code = 0 ] && [ -s /tmp/obs.apk ]; then mkdir -p ${server.configDir}/app && mv -f /tmp/obs.apk ${server.configDir}/app/obs.apk && " +
                        "(cd ${server.configDir}/app && sha256sum obs.apk > SHA256SUMS.txt) && " +
                        "printf '{\"version\":\"%s\"}' '$appVersion' > ${server.configDir}/app/obs.json && echo 'Обновление приложения $appVersion размещено на сервере' >> $REMOTE_LOG; fi\n" +
                        "echo \$code > $REMOTE_STATUS\n"
                )
            }
            upload(session, runner, "/tmp/wdtt-run.sh")
            // The app's own APK: the server hands it out as an update to the clients' apps.
            // In its own SSH session with retries: a failed upload used to break the
            // main session ("session is down") and the whole install. The server works
            // without the APK; only the clients' app updates need it.
            step(0.09f, "Загрузка приложения для обновлений…")
            val apk = File(context.applicationInfo.sourceDir)
            var apkOk = false
            for (attempt in 1..3) {
                val r = runCatching {
                    val s2 = open(server)
                    try { upload(s2, apk, "/tmp/obs.apk") } finally { runCatching { s2.disconnect() } }
                }
                if (r.isSuccess) { apkOk = true; break }
                log("APK для обновлений не загружен (попытка $attempt из 3): ${r.exceptionOrNull()?.message}")
            }
            if (!apkOk) log("Сервер будет установлен без обновления приложения. Его можно разместить позже кнопкой «Обновить сервер».")
            if (!session.isConnected) {
                log("SSH-соединение прервалось — подключаюсь заново")
                runCatching { session?.disconnect() }
                session = open(server)
            }
            val detached = "setsid nohup bash /tmp/wdtt-run.sh > /dev/null 2>&1 < /dev/null &"
            val start = if (server.sshLogin.ifBlank { "root" } == "root") {
                "rm -f $REMOTE_STATUS $REMOTE_LOG; $detached echo WDTT_STARTED"
            } else {
                val sudoFile = File(tmp, "sudo").apply { writeText(server.sshPassword + "\n") }
                upload(session, sudoFile, "/tmp/.wdtt-sudo")
                "chmod 600 /tmp/.wdtt-sudo; rm -f $REMOTE_STATUS $REMOTE_LOG; " +
                    "sudo -S -p '' bash -c ${shellQuote(detached)} < /tmp/.wdtt-sudo; echo WDTT_STARTED"
            }
            val started = exec(session, "", start, 30000, quiet = true)
            if (!started.contains("WDTT_STARTED")) {
                return@withContext Result(false, "Не удалось запустить установку на сервере.").also { log(started.take(400)); finish(it) }
            }
            runCatching { session?.disconnect() }
            session = null
            val output = followRemoteLog(server)
            val pin = Regex("WDTT_ADMIN_PIN\\|(sha256/[A-Za-z0-9+/=]+)").find(output)?.groupValues?.getOrNull(1).orEmpty()
            val result = when {
                output.contains("WDTT_ROLLBACK_OK") -> Result(false, "Установка не удалась. Прежняя версия сервера восстановлена и работает.")
                output.contains("WDTT_ROLLBACK_FAILED") -> Result(false, "Установка не удалась, прежнюю версию запустить не получилось. Подробности в журнале установки.")
                output.contains("Порты заняты другой программой") -> Result(false, output.lineSequence().first { "Порты заняты" in it }.substringAfter("] ").trim())
                output.contains("WDTT_DEPLOY_OK") && pin.isNotBlank() ->
                    Result(true, "Сервер установлен.", adminToken, pin, mainPassword)
                output.contains("CreateTUN") && output.contains("operation not permitted") ->
                    Result(false, "Сервер не может создать TUN-интерфейс. Включите TUN/TAP в панели хостинга.")
                output.contains("error: timeout") -> Result(false, "Превышено время установки.")
                output.contains("error: lost") -> Result(false, "Связь с сервером потеряна. Установка на сервере могла завершиться: обновите данные или повторите установку.")
                pin.isBlank() && output.contains("WDTT_DEPLOY_OK") -> Result(false, "Не получен сертификат админ-панели.")
                else -> Result(false, "Установка завершилась с ошибкой. Подробности в журнале установки.")
            }
            if (result.ok) step(1f, "Готово.")
            finish(result)
            result
        } catch (e: Exception) {
            val msg = when {
                e.message?.contains("Auth fail", true) == true -> "Неверный логин, пароль или SSH-ключ."
                e.message?.contains("timeout", true) == true -> "Сервер не отвечает по SSH."
                else -> "Ошибка: ${e.message ?: e.javaClass.simpleName}"
            }
            Result(false, msg).also { finish(it) }
        } finally {
            runCatching { session?.disconnect() }
            tmp.deleteRecursively()
        }
    }

    private const val REMOTE_LOG = "/tmp/wdtt-deploy.log"
    private const val REMOTE_STATUS = "/tmp/wdtt-deploy.status"

    /**
     * Reads the installer log on the server every 2 s until the status file appears.
     * Reconnects when the session drops; returns the whole output.
     */
    private suspend fun followRemoteLog(server: OwnServer): String {
        val all = StringBuilder()
        var offset = 0L
        var session: Session? = null
        var failures = 0
        val deadline = System.currentTimeMillis() + CMD_TIMEOUT
        try {
            while (System.currentTimeMillis() < deadline) {
                try {
                    if (session == null || !session.isConnected) {
                        session = open(server)
                        if (failures > 0) log("Связь с сервером восстановлена.")
                    }
                    val chunk = exec(
                        session, "",
                        // Every log line gets a "|" prefix so exec() passes it through as is
                        // (it would swallow WDTT_PROGRESS lines and break the byte count).
                        "tail -c +${offset + 1} $REMOTE_LOG 2>/dev/null | tr '\\r' ' ' | sed 's/^/|/'; printf '\\n__WDTT_STATUS__%s\\n' \"$(cat $REMOTE_STATUS 2>/dev/null)\"",
                        30000, quiet = true,
                    )
                    val rows = chunk.split('\n')
                    val statusAt = rows.indexOfLast { it.startsWith("__WDTT_STATUS__") }
                    if (statusAt < 0) throw java.io.IOException("no answer")
                    val status = rows[statusAt].removePrefix("__WDTT_STATUS__").trim()
                    val logRows = rows.subList(0, statusAt).filter { it.startsWith("|") }.map { it.substring(1) }
                    // An empty row right before the status means the log ended with a newline:
                    // all rows are complete. Otherwise the last row is still being written.
                    val lastComplete = statusAt > 0 && rows[statusAt - 1].isEmpty()
                    val take = if (status.isNotEmpty() || lastComplete) logRows else logRows.dropLast(1)
                    for (row in take) {
                        handleLine(row, all)
                        offset += row.toByteArray(Charsets.UTF_8).size + 1
                    }
                    failures = 0
                    if (status.isNotEmpty()) {
                        if (status != "0") log("Скрипт установки завершился с кодом $status.")
                        return all.toString()
                    }
                } catch (e: Exception) {
                    failures++
                    runCatching { session?.disconnect() }
                    session = null
                    if (failures == 1) log("Связь с сервером прервалась, переподключение… Установка на сервере продолжается.")
                    if (failures > 40) return all.append("error: lost\n").toString()
                }
                kotlinx.coroutines.delay(2000)
            }
            return all.append("error: timeout\n").toString()
        } finally {
            runCatching { session?.disconnect() }
        }
    }

    private val progressRe = Regex("^WDTT_PROGRESS\\|(\\d+\\.?\\d*)\\|(.+)$")
    private val ansiRe = Regex("\u001B\\[[;\\d]*m")

    private fun handleLine(raw: String, out: StringBuilder) {
        val line = raw.replace(ansiRe, "").trimEnd('\r')
        val m = progressRe.find(line.trim())
        if (m != null) {
            val p = (m.groupValues[1].toFloatOrNull() ?: 0f).let { if (it > 1f) it / 100f else it }
            step(0.1f + p.coerceIn(0f, 1f) * 0.85f, m.groupValues[2])
        } else {
            out.appendLine(line)
            if (line.isNotBlank()) log(line)
        }
    }

    private fun finish(r: Result) {
        log(r.message)
        _progress.value = _progress.value.copy(running = false)
    }

    /** Stops and removes the service, interface and firewall rules; keeps passwords.json. */
    suspend fun uninstall(server: OwnServer): Result = withContext(Dispatchers.IO) {
        if (_progress.value.running) return@withContext Result(false, "Операция уже выполняется.")
        _progress.value = Progress(running = true)
        var session: Session? = null
        try {
            step(0.1f, "Подключение к ${server.host}…")
            session = open(server)
            step(0.4f, "Удаление сервиса…")
            // Names of this install only: another WDTT on the server stays untouched.
            val svc = server.serviceName
            val tag = if (server.separate) "OBS_MANAGED" else "WDTT_MANAGED"
            val nft = if (server.separate) "obs" else "wdtt"
            val ifaces = if (server.separate) "obs0 obsraw0 obswarp" else "wdtt0 wdttraw0 wdttwarp"
            exec(session, server.sshPassword, rootCommand(
                "systemctl stop $svc 2>/dev/null; systemctl disable $svc 2>/dev/null; rm -f /etc/systemd/system/$svc.service; " +
                    "systemctl daemon-reload; pkill -x $svc-server 2>/dev/null; rm -f /usr/local/bin/$svc-server; " +
                    "for i in $ifaces; do ip link del \$i 2>/dev/null; done; " +
                    "if command -v iptables >/dev/null; then for t in filter nat mangle; do iptables -t \$t -S 2>/dev/null | grep -E '$tag|${tag.removeSuffix("_MANAGED")}_RAW_MANAGED' | sed 's/^-A/-D/' | while read -r r; do eval iptables -t \$t \$r; done; done; " +
                    "for p in ${server.wgPort}; do iptables -D INPUT -i lo -p udp --dport \$p -m comment --comment WDTT_WG_INTERNAL -j ACCEPT 2>/dev/null; iptables -D INPUT ! -i lo -p udp --dport \$p -m comment --comment WDTT_WG_INTERNAL -j DROP 2>/dev/null; done; fi; " +
                    "for t in 'inet $nft' 'ip $nft' 'inet ${nft}_mangle' 'ip ${nft}raw' 'inet ${nft}raw_mangle' 'ip ${nft}warp'; do nft delete table \$t 2>/dev/null; done; " +
                    "rm -f /etc/sysctl.d/99-$svc.conf; true"
            ), 60000)
            Result(true, "Сервер удалён.").also { step(1f, it.message); finish(it) }
        } catch (e: Exception) {
            Result(false, "Ошибка: ${e.message ?: e.javaClass.simpleName}").also { finish(it) }
        } finally {
            runCatching { session?.disconnect() }
        }
    }

    /** 3.0.8: что на сервере сейчас. Только читает, ничего не меняет. */
    suspend fun check(context: Context, server: OwnServer): Result = withContext(Dispatchers.IO) {
        var session: Session? = null
        val script = File(context.cacheDir, "check.sh")
        try {
            script.writeText(context.assets.open("deploy.sh").bufferedReader().use { it.readText() }.replace("\r", ""))
            session = open(server)
            upload(session, script, "/tmp/obs-check.sh")
            val env = "WDTT_DTLS_PORT=${server.dtlsPort} WDTT_WG_PORT=${server.wgPort} WDTT_SSH_PORT=${server.sshPort} " +
                "WDTT_ADMIN_PORT=${server.adminPort} WDTT_RAW_PORT=${server.rawPort}" +
                (if (server.separate) " WDTT_INSTANCE=${server.instance}" else "")
            val out = exec(
                session, server.sshPassword,
                rootCommand("env $env bash /tmp/obs-check.sh check; rm -f /tmp/obs-check.sh"),
                60000, quiet = true,
            )
            checkReport(out)
        } catch (e: Exception) {
            Result(false, "Ошибка: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { session?.disconnect() }
            script.delete()
        }
    }

    /** Разбор строк OBS_CHECK|ключ|значение; ok — можно устанавливать. */
    internal fun checkReport(out: String): Result {
        val rows = out.lineSequence().filter { it.startsWith("OBS_CHECK|") }
            .map { it.trim().split('|', limit = 3) }.filter { it.size == 3 }.toList()
        if (rows.none { it[1] == "done" }) return Result(false, "Проверка не прошла: сервер не ответил. Нужны права root.")
        fun one(key: String) = rows.firstOrNull { it[1] == key }?.get(2).orEmpty()
        val problems = buildList {
            if (one("arch") !in listOf("x86_64", "amd64")) add("Архитектура ${one("arch")} не подходит, нужен x86_64.")
            if (one("systemd") != "yes") add("Нет systemd.")
            if (one("tun") != "yes") add("Нет TUN: включите TUN/TAP в панели хостинга.")
            one("disk_mb").toIntOrNull()?.let { if (it < 200) add("Мало места на диске: $it МБ.") }
            rows.filter { it[1] == "busy" }.forEach { add("Занят порт ${it[2]}.") }
        }
        val installed = when (val v = one("installed")) {
            "no", "" -> "Сервер не установлен."
            "active" -> "Сервер установлен и работает."
            else -> "Сервер установлен, но не работает ($v)."
        }
        val vpns = rows.filter { it[1] == "vpn" }.map { it[2] }
        val text = buildString {
            appendLine("${one("os")}, ${one("arch")}.")
            appendLine(installed)
            if (vpns.isNotEmpty()) appendLine("Другие VPN (не меняются): ${vpns.joinToString(", ")}.")
            problems.forEach { appendLine(it) }
            append(if (problems.isEmpty()) "Можно устанавливать." else "Сначала устраните замечания.")
        }
        return Result(problems.isEmpty(), text)
    }

    /** Restarts the service over SSH. */
    suspend fun restart(server: OwnServer): Result = withContext(Dispatchers.IO) {
        var session: Session? = null
        try {
            session = open(server)
            val out = exec(session, server.sshPassword, rootCommand("systemctl restart ${server.serviceName} && sleep 2 && systemctl is-active ${server.serviceName}"), 40000, quiet = true)
            if (out.contains("active")) Result(true, "Сервис перезапущен.") else Result(false, "Сервис не запустился.")
        } catch (e: Exception) {
            Result(false, "Ошибка: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { session?.disconnect() }
        }
    }

    /**
     * Журнал службы сервера за последние [minutes] минут (journalctl, время с
     * часовым поясом), для отправки вместе с журналом приложения. Без него не
     * разобрать, кто молчал, когда стоял весь туннель.
     */
    suspend fun journal(server: OwnServer, minutes: Int = 120): kotlin.Result<String> = withContext(Dispatchers.IO) {
        var session: Session? = null
        try {
            session = open(server)
            // За много часов строк сотни тысяч: «[WRAP] OK: ключ выбран» (по строке
            // на каждое подключение) не берём, [СТАТ] — одна в минуту.
            val filter = "awk -v w='[WRAP] OK: ключ выбран' -v st='[СТАТ]' 'index(\$0,w){next} index(\$0,st){k=substr(\$0,1,16); if(k==s)next; s=k} {print}'"
            val cmd = "journalctl -u ${server.serviceName} --since '-$minutes min' --no-pager -o short-iso 2>&1 | $filter | tail -n 25000"
            kotlin.Result.success(exec(session, server.sshPassword, rootCommand(cmd), 45000, quiet = true))
        } catch (e: Exception) {
            kotlin.Result.failure(e)
        } finally {
            runCatching { session?.disconnect() }
        }
    }

    /** Reboots the whole VPS; the service starts with the system. */
    suspend fun reboot(server: OwnServer): Result = withContext(Dispatchers.IO) {
        var session: Session? = null
        try {
            session = open(server)
            exec(session, server.sshPassword, rootCommand("nohup sh -c 'sleep 1; systemctl reboot' >/dev/null 2>&1 &"), 15000, quiet = true)
            Result(true, "VPS перезагружается.\nСервер будет снова доступен примерно через минуту.")
        } catch (e: Exception) {
            Result(false, "Ошибка: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { session?.disconnect() }
        }
    }

    fun clearLog() {
        if (!_progress.value.running) _progress.value = Progress()
    }
}
