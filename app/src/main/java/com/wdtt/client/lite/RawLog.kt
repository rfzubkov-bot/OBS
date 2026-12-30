package com.wdtt.client.lite

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Unprocessed tunnel client output: every line exactly as the Go client printed it,
 * plus start and exit markers and app events. The screen shows the last [CAPACITY]
 * lines from memory. Every line is also written to a file on disk, so the log shared
 * by the user covers about a day, survives an app restart and the night is not lost.
 */
object RawLog {
    private const val CAPACITY = 3000
    /** One log file; with the previous one the log on disk is up to twice this. */
    private const val FILE_LIMIT = 3L * 1024 * 1024
    private const val DIR = "rawlog"

    private val lines = ArrayDeque<String>(CAPACITY)
    private val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val stamp = SimpleDateFormat("yyyy/MM/dd HH:mm:ss.SSS", Locale.US)

    private var dir: File? = null
    private var writer: Writer? = null
    private var written = 0L

    /** Changes on every append, so the screen can refresh. */
    val version = MutableStateFlow(0L)

    /**
     * Secrets never reach the log the user shares: the WireGuard private and
     * pre-shared keys and the credentials inside vless://, trojan:// and ss:// keys.
     * The app reads the real config from the client output, not from this log.
     */
    private val secretKey = Regex("""((?:PrivateKey|PresharedKey)\s*=\s*)[A-Za-z0-9+/=]{20,}""")
    private val linkUser = Regex("""\b(vless|trojan|ss)://[^@\s]+@""")

    internal fun sanitize(line: String): String {
        if (!line.contains("Key") && !line.contains("://")) return line
        return line.replace(secretKey, "$1***").replace(linkUser, "$1://***@")
    }

    /**
     * App events get the same time stamp as the Go client lines, so the shared log
     * can be read in order. Client lines already start with the date.
     */
    internal fun withTime(line: String, now: Date): String {
        if (line.isEmpty() || line[0].isDigit() || line.startsWith("=====")) return line
        return stamp.format(now) + " " + line
    }

    /** Opens the log file; the last lines go back on the screen after an app restart. */
    fun init(context: Context) = synchronized(lines) {
        if (dir != null) return@synchronized
        val d = File(context.filesDir, DIR).apply { mkdirs() }
        dir = d
        runCatching {
            val tail = ArrayDeque<String>(CAPACITY)
            for (f in listOf(previous(d), current(d))) {
                if (!f.isFile) continue
                f.forEachLine { if (tail.size >= CAPACITY) tail.removeFirst(); tail.addLast(it) }
            }
            if (lines.isEmpty()) lines.addAll(tail)
        }
        openWriter(d)
        version.value = version.value + 1
    }

    private fun current(d: File) = File(d, "current.log")
    private fun previous(d: File) = File(d, "previous.log")

    private fun openWriter(d: File) {
        runCatching {
            val f = current(d)
            written = if (f.isFile) f.length() else 0L
            writer = OutputStreamWriter(FileOutputStream(f, true), Charsets.UTF_8)
        }
    }

    private fun writeToFile(line: String) {
        val d = dir ?: return
        val w = writer ?: return
        runCatching {
            w.write(line)
            w.write("\n")
            w.flush()
            written += line.length + 1
            if (written > FILE_LIMIT) {
                w.close()
                writer = null
                previous(d).delete()
                current(d).renameTo(previous(d))
                openWriter(d)
            }
        }
    }

    private val repeats = LogRepeats()

    fun add(line: String) = synchronized(lines) {
        val now = Date()
        val out = repeats.accept(sanitize(line), now.time)
        if (out.isEmpty()) return@synchronized
        for (entry in out) {
            val clean = withTime(entry, now)
            if (lines.size >= CAPACITY) lines.removeFirst()
            lines.addLast(clean)
            writeToFile(clean)
        }
        version.value = version.value + 1
    }

    fun marker(text: String) = add("===== ${time.format(Date())} $text =====")

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }

    /** The whole log on disk (about a day), oldest first; memory only if there is no file. */
    fun fullText(): String = synchronized(lines) {
        val d = dir ?: return@synchronized lines.joinToString("\n")
        runCatching { writer?.flush() }
        buildString {
            for (f in listOf(previous(d), current(d))) {
                if (f.isFile) append(runCatching { f.readText() }.getOrElse { "[ЖУРНАЛ] ${f.name} не прочитан: ${it.javaClass.simpleName}\n" })
            }
        }.ifEmpty { lines.joinToString("\n") }
    }

    fun clear() = synchronized(lines) {
        lines.clear()
        dir?.let { d ->
            runCatching { writer?.close() }
            writer = null
            previous(d).delete()
            current(d).delete()
            openWriter(d)
        }
        version.value = version.value + 1
    }
}
