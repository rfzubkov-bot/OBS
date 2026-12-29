package com.wdtt.client.lite

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.PowerManager
import android.os.Process
import android.system.Os
import android.system.OsConstants
import com.wdtt.client.TunnelManager
import com.wdtt.client.WhitelistProbe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Энергопотребление туннеля для последующей оптимизации. Пока туннель работает, раз в
 * 5 минут снимается одна точка: заряд, зарядка, экран, температура батареи, время CPU
 * приложения и Go-клиента, трафик приложения, число потоков, уровень мощности и белые
 * списки. Точка — это чтение пары системных счётчиков, без пробуждений сверх обычных:
 * на производительность не влияет. Точки копятся в файле (последние ~7 суток), строка
 * уходит в журнал, а сводка по ним открывается в журнале.
 */
object EnergyStats {
    /** Уведомлений Android об изменении сети с прошлой записи: проверка расхода при слабом сигнале. */
    val networkEvents = java.util.concurrent.atomic.AtomicInteger()

    private const val FILE = "energy_stats.csv"
    private const val INTERVAL_MS = 5 * 60_000L
    private const val MAX_LINES = 2016 // 7 суток по 5 минут
    const val HEADER = "time,battery_pct,charging,screen_on,temp_c,cpu_ms,rx_bytes,tx_bytes,workers,power,whitelist,interval_s,app_cpu_ms,go_cpu_ms,go_threads,reconnects"

    private data class Counters(
        val atMs: Long, val cpuMs: Long, val rx: Long, val tx: Long,
        val appCpuMs: Long = 0L, val goCpuMs: Long = 0L, val goThreads: Int = 0, val reconnects: Long = 0L,
    )

    data class Sample(
        val timeMs: Long,
        val batteryPct: Int,
        val charging: Boolean,
        val screenOn: Boolean,
        val tempC: Double,
        val cpuMs: Long,
        val rxBytes: Long,
        val txBytes: Long,
        val workers: Int,
        val power: String,
        val whitelist: Boolean,
        val intervalS: Long,
        // 2.1.6: CPU отдельно приложения и Go-клиента, потоки ОС клиента,
        // переподключения за отрезок. В старых строках файла их нет — там 0.
        val appCpuMs: Long = 0L,
        val goCpuMs: Long = 0L,
        val goThreads: Int = 0,
        val reconnects: Long = 0L,
    )

    private var job: Job? = null
    private var last: Counters? = null
    private var lastBattery: Int = -1
    // 2.2.24: ticks by thread, to see in the log what wakes the app with the screen off.
    private var lastThreads: Map<Int, Pair<String, Long>> = emptyMap()

    fun start(context: Context, scope: CoroutineScope) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        last = counters()
        lastThreads = threadTicks()
        lastBattery = battery(app).first
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(INTERVAL_MS)
                runCatching { sample(app) }
            }
        }
    }

    /** Остановка туннеля: последний неполный отрезок тоже записывается. */
    fun stop(context: Context) {
        val running = job?.isActive == true
        job?.cancel()
        job = null
        if (!running) return
        val app = context.applicationContext
        val prev = last ?: return
        if (System.currentTimeMillis() - prev.atMs >= 60_000L) {
            TunnelManager.scope.launch(Dispatchers.IO) { runCatching { sample(app) } }
        }
    }

    private suspend fun sample(context: Context) {
        val now = counters()
        val prev = last ?: now
        last = now
        val intervalMs = (now.atMs - prev.atMs).coerceAtLeast(1L)
        val (pct, charging, temp) = battery(context)
        val s = Sample(
            timeMs = now.atMs,
            batteryPct = pct,
            charging = charging,
            screenOn = context.getSystemService(PowerManager::class.java)?.isInteractive ?: true,
            tempC = temp,
            cpuMs = (now.cpuMs - prev.cpuMs).coerceAtLeast(0L),
            rxBytes = (now.rx - prev.rx).coerceAtLeast(0L),
            txBytes = (now.tx - prev.tx).coerceAtLeast(0L),
            workers = TunnelManager.activeWorkers.value,
            power = runCatching { LiteSettings(context).powerLevel.first().name }.getOrDefault("?"),
            whitelist = WhitelistProbe.status.value == WhitelistProbe.Status.WHITELIST,
            intervalS = intervalMs / 1000,
            appCpuMs = (now.appCpuMs - prev.appCpuMs).coerceAtLeast(0L),
            goCpuMs = (now.goCpuMs - prev.goCpuMs).coerceAtLeast(0L),
            goThreads = now.goThreads,
            reconnects = (now.reconnects - prev.reconnects).coerceAtLeast(0L),
        )
        append(context, s)
        val threads = threadTicks()
        val top = topThreads(lastThreads, threads, tickHz())
        lastThreads = threads
        val drop = if (lastBattery >= 0 && pct >= 0) lastBattery - pct else 0
        lastBattery = pct
        RawLog.add(
            "[ЭНЕРГИЯ] ${s.intervalS / 60} мин: батарея $pct%" +
                (if (charging) " (заряжается)" else batteryChange(drop)) +
                ", экран ${if (s.screenOn) "вкл" else "выкл"}" +
                ", CPU ${"%.1f".format(Locale.US, s.cpuMs * 100.0 / intervalMs)}%" +
                " (приложение ${"%.1f".format(Locale.US, s.appCpuMs * 100.0 / intervalMs)}%," +
                " клиент ${"%.1f".format(Locale.US, s.goCpuMs * 100.0 / intervalMs)}%," +
                " потоков ОС клиента ${s.goThreads}, переподключений ${s.reconnects})" +
                ", ↓${mb(s.rxBytes)} ↑${mb(s.txBytes)} МБ" +
                ", событий сети ${networkEvents.getAndSet(0)}" +
                ", потоков ${s.workers}, ${"%.0f".format(Locale.US, temp)}°C" +
                memory() +
                NetCallbackStats.line() +
                if (top.isEmpty()) "" else "; нити приложения: $top"
        )
        NetCallbackStats.check(s.screenOn, s.appCpuMs * 100.0 / intervalMs, s.rxBytes + s.txBytes, top.toString())
        AppUpdate.whileConnected(context, s.rxBytes + s.txBytes)
    }

    private fun counters(): Counters {
        val uid = Process.myUid()
        val cpu = cpuSplit()
        return Counters(
            atMs = System.currentTimeMillis(),
            cpuMs = cpu.first + cpu.second,
            rx = TrafficStats.getUidRxBytes(uid).coerceAtLeast(0L),
            tx = TrafficStats.getUidTxBytes(uid).coerceAtLeast(0L),
            appCpuMs = cpu.first,
            goCpuMs = cpu.second,
            goThreads = cpu.third,
            reconnects = TunnelManager.reconnectCount,
        )
    }

    /** CPU приложения и его Go-клиента (отдельный процесс libclient.so того же uid). */
    /** (CPU приложения мс, CPU Go-клиента мс, потоков ОС у Go-клиента). */
    private fun tickHz(): Long =
        runCatching { Os.sysconf(OsConstants._SC_CLK_TCK) }.getOrDefault(100L).coerceAtLeast(1L)

    private fun threadTicks(): Map<Int, Pair<String, Long>> =
        File("/proc/self/task").listFiles().orEmpty().mapNotNull { dir ->
            val tid = dir.name.toIntOrNull() ?: return@mapNotNull null
            val name = runCatching { File(dir, "comm").readText().trim() }.getOrNull() ?: return@mapNotNull null
            tid to (name to procTicks(File(dir, "stat")))
        }.toMap()

    /** The four thread names that used the most CPU between two readings, «name 1200 мс». */
    internal fun topThreads(
        before: Map<Int, Pair<String, Long>>, after: Map<Int, Pair<String, Long>>, hz: Long,
    ): String = after.entries
        .groupBy({ it.value.first }) { (it.value.second - (before[it.key]?.second ?: 0L)).coerceAtLeast(0L) }
        .map { (name, ticks) -> name to ticks.sum() * 1000L / hz }
        .filter { it.second > 0L }
        .sortedByDescending { it.second }
        .take(4)
        .joinToString(", ") { "${it.first} ${it.second} мс" }

    private fun cpuSplit(): Triple<Long, Long, Int> {
        val tick = tickHz()
        val appTicks = procTicks(File("/proc/self/stat"))
        var goTicks = 0L
        var goThreads = 0
        File("/proc").listFiles()?.forEach { dir ->
            val name = dir.name
            if (name.isEmpty() || !name[0].isDigit()) return@forEach
            val cmd = runCatching { File(dir, "cmdline").readText() }.getOrNull() ?: return@forEach
            if (cmd.contains("libclient.so")) {
                goTicks += procTicks(File(dir, "stat"))
                goThreads += runCatching {
                    File(dir, "status").readLines().firstOrNull { it.startsWith("Threads:") }
                        ?.substringAfter(':')?.trim()?.toInt()
                }.getOrNull() ?: 0
            }
        }
        return Triple(appTicks * 1000L / tick, goTicks * 1000L / tick, goThreads)
    }

    /** utime + stime из /proc/<pid>/stat (поля 14 и 15). */
    private fun procTicks(stat: File): Long = runCatching {
        val text = stat.readText()
        val rest = text.substring(text.lastIndexOf(')') + 2).split(' ')
        rest[11].toLong() + rest[12].toLong()
    }.getOrDefault(0L)

    private fun battery(context: Context): Triple<Int, Boolean, Double> {
        val i: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100f / scale).roundToInt() else -1
        val status = i?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val temp = (i?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        return Triple(pct, charging, temp)
    }

    /** «(−2%)» при расходе, «(+1%)», если заряд вырос, пусто без изменений. */
    internal fun batteryChange(drop: Int) = when {
        drop > 0 -> " (−$drop%)"
        drop < 0 -> " (+${-drop}%)"
        else -> ""
    }

    private fun mb(bytes: Long) = "%.1f".format(Locale.US, bytes / 1_048_576.0)

    private fun file(context: Context) = File(context.filesDir, FILE)

    @Synchronized
    private fun append(context: Context, s: Sample) {
        val f = file(context)
        val line = listOf(
            s.timeMs, s.batteryPct, if (s.charging) 1 else 0, if (s.screenOn) 1 else 0,
            "%.1f".format(Locale.US, s.tempC), s.cpuMs, s.rxBytes, s.txBytes, s.workers, s.power,
            if (s.whitelist) 1 else 0, s.intervalS, s.appCpuMs, s.goCpuMs, s.goThreads, s.reconnects,
        ).joinToString(",")
        f.appendText(line + "\n")
        // Старые точки уходят: файл не растёт больше ~7 суток.
        if (f.length() > MAX_LINES * 90L) {
            val lines = f.readLines().takeLast(MAX_LINES)
            f.writeText(lines.joinToString("\n", postfix = "\n"))
        }
    }

    fun samples(context: Context): List<Sample> = runCatching {
        file(context).takeIf { it.isFile }?.readLines().orEmpty().mapNotNull { parse(it) }
    }.getOrDefault(emptyList())

    private fun parse(line: String): Sample? = runCatching {
        val p = line.split(',')
        Sample(
            p[0].toLong(), p[1].toInt(), p[2] == "1", p[3] == "1", p[4].toDouble(), p[5].toLong(),
            p[6].toLong(), p[7].toLong(), p[8].toInt(), p[9], p[10] == "1", p[11].toLong(),
            p.getOrNull(12)?.toLongOrNull() ?: 0L, p.getOrNull(13)?.toLongOrNull() ?: 0L,
            p.getOrNull(14)?.toIntOrNull() ?: 0, p.getOrNull(15)?.toLongOrNull() ?: 0L,
        )
    }.getOrNull()

    fun csv(context: Context): String =
        HEADER + "\n" + runCatching { file(context).readText() }.getOrDefault("")

    /**
     * CSV для отправки файлом: первым столбцом местное время («2026-12-09 07:20:03»),
     * а не миллисекунды, чтобы файл читался и в таблице, и глазами.
     */
    fun csvReadable(context: Context): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val rows = runCatching { file(context).readLines() }.getOrDefault(emptyList())
        return buildString {
            append("local_time,").append(HEADER).append('\n')
            for (row in rows) {
                if (row.isBlank()) continue
                val ms = row.substringBefore(',').toLongOrNull() ?: continue
                append(fmt.format(Date(ms))).append(',').append(row).append('\n')
            }
        }
    }

    fun clear(context: Context) {
        file(context).delete()
    }

    /** Сводка для журнала: за сутки и за всё время, отдельно экран вкл/выкл и по мощности. */
    fun summary(context: Context): String {
        val all = samples(context)
        if (all.isEmpty()) {
            return "Данных пока нет. Статистика собирается, пока туннель работает: точка раз в 5 минут."
        }
        val fmt = SimpleDateFormat("dd.MM HH:mm", Locale("ru"))
        val dayAgo = System.currentTimeMillis() - 24 * 60 * 60_000L
        val sb = StringBuilder()
        sb.append("Точек: ${all.size}, с ${fmt.format(Date(all.first().timeMs))} по ${fmt.format(Date(all.last().timeMs))}\n")
        sb.append("Расход — только без зарядки; %/ч — заряд батареи за час работы туннеля.\n\n")
        sb.append(block("За сутки", all.filter { it.timeMs >= dayAgo }))
        sb.append(block("Всё время", all))
        sb.append(block("Экран выключен", all.filter { !it.screenOn }))
        sb.append(block("Экран включён", all.filter { it.screenOn }))
        all.map { it.power }.distinct().forEach { level ->
            sb.append(block("Мощность $level", all.filter { it.power == level }))
        }
        if (all.any { it.whitelist }) {
            sb.append(block("Белые списки", all.filter { it.whitelist }))
        }
        return sb.toString().trimEnd()
    }

    /** Расход за последние сутки — для отчёта; пусто, если данных нет. */
    /** Память приложения (с разбивкой) и клиента: Huawei закрывает OBS при её нехватке (план п. 44). */
    private fun memory(): String = runCatching {
        val info = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
        fun part(name: String) = (info.getMemoryStat("summary.$name")?.toLongOrNull() ?: 0L) / 1024
        val client = File("/proc").listFiles().orEmpty()
            .filter { it.name.toIntOrNull() != null }
            .filter { dir -> runCatching { File(dir, "cmdline").readText() }.getOrDefault("").contains("libclient.so") }
            .sumOf { dir -> rssKb(runCatching { File(dir, "status").readText() }.getOrDefault("")) } / 1024
        // 2.2.66: занятая куча Java отдельно от выделенной — растущая занятая между точками = утечка
        // (S931B: Java 166 МБ, журналы 29.12), выделенная без роста занятой — просто не сжата.
        val rt = Runtime.getRuntime()
        val usedHeap = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
        "; память: приложение ${info.totalPss / 1024} МБ (Java ${part("java-heap")}, занято в куче $usedHeap из ${rt.maxMemory() / (1024 * 1024)}, " +
            "native ${part("native-heap")}, код ${part("code")}, графика ${part("graphics")}, прочее ${part("private-other") + part("system")}), клиент $client МБ"
    }.getOrDefault("")

    /** VmRSS из /proc/<pid>/status, КБ. */
    internal fun rssKb(status: String): Long =
        Regex("""VmRSS:\s*(\d+)""").find(status)?.groupValues?.get(1)?.toLong() ?: 0L

    fun daySummary(context: Context): String {
        val dayAgo = System.currentTimeMillis() - 24 * 60 * 60_000L
        return block("За сутки", samples(context).filter { it.timeMs >= dayAgo })
    }

    private fun block(title: String, list: List<Sample>): String {
        if (list.isEmpty()) return ""
        val hours = list.sumOf { it.intervalS } / 3600.0
        if (hours <= 0) return ""
        // Расход считаем по соседним точкам без зарядки.
        var drop = 0
        var dropHours = 0.0
        list.zipWithNext().forEach { (a, b) ->
            if (!a.charging && !b.charging && a.batteryPct >= 0 && b.batteryPct >= 0 &&
                b.timeMs - a.timeMs < 20 * 60_000L
            ) {
                drop += (a.batteryPct - b.batteryPct).coerceAtLeast(0)
                dropHours += b.intervalS / 3600.0
            }
        }
        val cpu = list.sumOf { it.cpuMs } / 10.0 / list.sumOf { it.intervalS }.coerceAtLeast(1)
        val mbh = (list.sumOf { it.rxBytes + it.txBytes } / 1_048_576.0) / hours
        val workers = list.map { it.workers }.average()
        val temp = list.map { it.tempC }.average()
        val secs = list.sumOf { it.intervalS }.coerceAtLeast(1)
        val split = if (list.any { it.appCpuMs + it.goCpuMs > 0 }) {
            " (приложение ${"%.1f".format(Locale.US, list.sumOf { it.appCpuMs } / 10.0 / secs)}%," +
                " клиент ${"%.1f".format(Locale.US, list.sumOf { it.goCpuMs } / 10.0 / secs)}%)"
        } else ""
        val perHour = if (dropHours >= 0.25) "%.1f%%/ч".format(Locale.US, drop / dropHours) else "мало данных"
        return "$title — ${"%.1f".format(Locale.US, hours)} ч\n" +
            "  батарея: $perHour, CPU ${"%.1f".format(Locale.US, cpu)}%" + split + ", " +
            "трафик ${"%.0f".format(Locale.US, mbh)} МБ/ч\n" +
            "  потоков в среднем ${workers.roundToInt()}, ${"%.0f".format(Locale.US, temp)}°C\n\n"
    }
}
