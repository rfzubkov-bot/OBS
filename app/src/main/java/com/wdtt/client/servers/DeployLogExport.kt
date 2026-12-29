package com.wdtt.client.servers

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.wdtt.client.lite.RawLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Журналы файлами: журнал подключения (журнал установки, журнал приложения за сутки
 * с диска и сводка энергопотребления) — .txt, точки энергопотребления — .csv.
 * Сохраняются в «Загрузки» или уходят в другое приложение одним «Поделиться».
 */
object DeployLogExport {

    /** Install log kept on disk, so it survives an app restart. */
    fun persistentFile(context: Context) = File(context.filesDir, "deploy.log")

    private val secretRe = Regex("(?i)\\b(password|pass|token|pin)[=:]\\s*\\S+")

    internal suspend fun build(context: Context, hide: HideAddresses? = null): String {
        val addresses = hide ?: addresses(context)
        val version = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull().orEmpty()
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val deploy = SshDeployer.progress.value.log.ifEmpty {
            persistentFile(context).takeIf { it.exists() }?.readLines().orEmpty()
        }
        val text = buildString {
            appendLine("OBS $version · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Журнал сохранён: $now")
            appendLine()
            appendLine("===== Журнал установки =====")
            if (deploy.isEmpty()) appendLine("(пусто)") else deploy.forEach { appendLine(it) }
            appendLine()
            appendLine("===== Журнал приложения =====")
            val app = RawLog.fullText().trimEnd()
            if (app.isEmpty()) appendLine("(пусто)") else appendLine(app)
            appendLine()
            appendLine("===== Энергопотребление (сводка; точки — в файле OBS-energy) =====")
            appendLine(com.wdtt.client.lite.EnergyStats.summary(context))
        }.replace(secretRe) { m -> m.groupValues[1] + "=***" }
        return addresses.apply(text)
    }

    /** Адреса своих серверов и профилей: в файлах вместо них метки. */
    private suspend fun addresses(context: Context): HideAddresses {
        val own = runCatching { OwnServerStore(context).all().map { it.host } }.getOrDefault(emptyList())
        val peers = runCatching {
            com.wdtt.client.ProfilesStore(context).profiles.first().map { it.peer.substringBeforeLast(':') }
        }.getOrDefault(emptyList())
        return HideAddresses(own + peers)
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    /** Имя, MIME и содержимое каждого файла для отправки. */
    private suspend fun files(context: Context): List<Triple<String, String, String>> {
        val s = stamp()
        // 2.2.26: одни метки адресов во всех файлах выгрузки.
        val hide = addresses(context)
        // 2.2.68: сбой одной части не срывает всю выгрузку — вместо неё файл с причиной.
        fun failed(what: String, e: Throwable) = "Не удалось собрать $what: ${e.javaClass.simpleName}: ${e.message.orEmpty()}"
        val log = runCatching { build(context, hide) }.getOrElse { e ->
            failed("журнал приложения", e) + "\n\n" + hide.apply(RawLog.fullText().takeLast(2_000_000))
        }
        val energy = runCatching { com.wdtt.client.lite.EnergyStats.csvReadable(context) }.getOrElse { failed("энергопотребление", it) }
        val servers = runCatching { serverJournals(context, s, hide) }
            .getOrElse { listOf(Triple("OBS-server-$s.txt", "text/plain", failed("журнал сервера", it))) }
        val users = runCatching { userReports(context, s, hide) }
            .getOrElse { listOf(Triple("OBS-users-$s.txt", "text/plain", failed("отчёты пользователей", it))) }
        return listOf(
            Triple("OBS-log-$s.txt", "text/plain", log),
            Triple("OBS-energy-$s.csv", "text/csv", energy),
        ) + servers + users
    }

    /**
     * Журналы своих серверов за 2 ч, по SSH (OBS-server-<имя>-….txt). Сервер,
     * который не ответил за 50 с, даёт файл с ошибкой, а не задерживает отправку.
     */
    /**
     * Журнал сервера — за всё время журнала приложения (от его первой строки),
     * не меньше 2 и не больше 12 часов. Раньше брались последние 2 часа, и
     * обрыв из начала журнала (09.12, 13:47) в файл сервера не попадал.
     */
    private fun journalMinutes(): Int {
        val fmt = java.text.SimpleDateFormat("yyyy/MM/dd HH:mm:ss", java.util.Locale.US)
        val first = Regex("""(?m)^(\d{4}/\d\d/\d\d \d\d:\d\d:\d\d)""").find(RawLog.fullText())?.groupValues?.get(1)
        val startMs = first?.let { runCatching { fmt.parse(it)?.time }.getOrNull() } ?: return 120
        val mins = ((System.currentTimeMillis() - startMs) / 60_000L).toInt() + 10
        return mins.coerceIn(120, 720)
    }

    private suspend fun serverJournals(context: Context, stamp: String, hide: HideAddresses): List<Triple<String, String, String>> {
        val servers = runCatching { OwnServerStore(context).all() }.getOrDefault(emptyList())
            .filter { it.host.isNotBlank() }
        val minutes = journalMinutes()
        val hoursLabel = if (minutes % 60 == 0) "${minutes / 60} ч" else "${minutes / 60} ч ${minutes % 60} мин"
        return coroutineScope {
            servers.map { server ->
                async {
                    val text = withTimeoutOrNull(50_000) { SshDeployer.journal(server, minutes) }
                        ?.fold({ it }, { "Не удалось получить журнал: ${it.message ?: it.javaClass.simpleName}" })
                        ?: "Сервер не ответил за 50 с."
                    val label = hide.apply(server.name.ifBlank { server.host }).replace(Regex("[^A-Za-z0-9А-Яа-яЁё._-]+"), "_").take(40)
                    Triple(
                        "OBS-server-$label-$stamp.txt", "text/plain",
                        hide.apply("Сервер ${server.name.ifBlank { server.host }} · служба ${server.serviceName} · последние $hoursLabel (за всё время журнала приложения; строки «WRAP OK» убраны, [СТАТ] — раз в минуту)\n\n" + text)
                            .replace(secretRe) { m -> m.groupValues[1] + "=***" },
                    )
                }
            }.awaitAll()
        }
    }

    /** 2.2.41: отчёты пользователей со своих серверов; отчётов нет — файл с причиной. */
    private suspend fun userReports(context: Context, stamp: String, hide: HideAddresses): List<Triple<String, String, String>> =
        runCatching { OwnServerStore(context).all() }.getOrDefault(emptyList())
            .filter { it.host.isNotBlank() }
            .map { server ->
                val text = withTimeoutOrNull(30_000) { AdminApi.reports(server) }?.fold(
                    { it.ifBlank { "Отчётов на сервере нет." } },
                    { "Не удалось получить отчёты: ${it.message ?: it.javaClass.simpleName}" },
                ) ?: "Сервер не ответил за 30 с."
                val label = hide.apply(server.name.ifBlank { server.host }).replace(Regex("[^A-Za-z0-9А-Яа-яЁё._-]+"), "_").take(40)
                Triple("OBS-users-$label-$stamp.txt", "text/plain", hide.apply(text).replace(secretRe) { m -> m.groupValues[1] + "=***" })
            }

    /** Сохраняет оба файла в «Загрузки»; возвращает, где они, для сообщения. */
    suspend fun saveToDownloads(context: Context): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val saved = files(context).map { (name, mime, text) ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE, mime)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: error("Не удалось создать файл.")
                    context.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
                        ?: error("Не удалось записать файл.")
                    name
                } else {
                    val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
                    File(dir, name).writeText(text)
                    File(dir, name).absolutePath
                }
            }
            "Загрузки: " + saved.joinToString(", ")
        }
    }

    /**
     * 2.2.68: выгрузка в области приложения, а не экрана — закрытое окно журналов её
     * больше не прерывает («Не удалось» после ухода с экрана). Ошибка — с причиной и в журнал.
     */
    private val exportScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Main)

    fun launchShare(context: Context) {
        val app = context.applicationContext
        exportScope.launch {
            runCatching { share(app) }.onFailure { e ->
                RawLog.add("[ЖУРНАЛ] Выгрузка не удалась: ${e.javaClass.simpleName}: ${e.message.orEmpty()}")
                android.widget.Toast.makeText(app, "Не удалось собрать журнал: ${e.message ?: e.javaClass.simpleName}", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    fun launchSaveToDownloads(context: Context) {
        val app = context.applicationContext
        exportScope.launch {
            val msg = saveToDownloads(app).fold({ "Сохранено. $it" }, { e ->
                RawLog.add("[ЖУРНАЛ] Сохранение не удалось: ${e.javaClass.simpleName}: ${e.message.orEmpty()}")
                "Ошибка: ${e.message ?: e.javaClass.simpleName}"
            })
            android.widget.Toast.makeText(app, msg, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /** «Поделиться» файлами: журнал подключения .txt, энергопотребление .csv и журналы своих серверов. */
    suspend fun share(context: Context) {
        val uris = withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "logs").apply { mkdirs() }
            dir.listFiles()?.forEach { it.delete() } // старые выгрузки не копятся
            files(context).map { (name, _, text) ->
                val f = File(dir, name).apply { writeText(text) }
                FileProvider.getUriForFile(context, context.packageName + ".fileprovider", f)
            }
        }
        val send = Intent(Intent.ACTION_SEND_MULTIPLE)
            .setType("text/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send, "Отправить журналы").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
