package com.wdtt.client.servers

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** One access key (server password) as the admin API returns it. */
data class ObsKey(
    val password: String,
    val label: String,
    val vkHash: String,
    val maxDevices: Int,
    val deviceIds: List<String>,
    val expiresAt: Long,
    val isDeactivated: Boolean,
    val downBytes: Long,
    val upBytes: Long,
    val activeDevices: Int,
    /** Outgoing traffic of this client goes through Cloudflare WARP. */
    val warp: Boolean = false,
    /** 3.0.8: лимиты клиента; серверы до 3.0.8 их не присылают. */
    val limitsSupported: Boolean = false,
    val quotaBytes: Long = 0L,
    val quotaUsed: Long = 0L,
    val speedMbit: Int = 0,
    /** Each device bound to the key (servers before 1.6 send none). */
    val devices: List<ObsDevice> = emptyList(),
)

/** A device bound to a key: the phone model the app reported, online state, traffic. */
data class ObsDevice(
    val id: String,
    val name: String,
    val app: String,
    val online: Boolean,
    /** Unix seconds; 0 — never seen by this server version. */
    val lastSeen: Long,
    val downBytes: Long,
    val upBytes: Long,
    /** Model the device reported; empty for other apps. */
    val model: String = "",
    /** Name the owner gave the device; empty — not renamed. */
    val custom: String = "",
    /** 2.2.71: streams the device has on the server right now (server 2.2.71+). */
    val streams: Int = 0,
    /** 2.2.71: the phone's last summary line: drops, failures, VPN hours (server 2.2.71+). */
    val report: String = "",
    /** Unix seconds of [report]; 0 — none. */
    val reportAt: Long = 0L,
    /** 2.2.71: "raw" — идёт RAW-туннелем, "wg" — через WireGuard, пусто — не в сети или старый сервер. */
    val mode: String = "",
    /** 2.2.71: последние сбои связи и ошибки из отчёта телефона — причины обрывов. */
    val issues: List<String> = emptyList(),
    /** 2.2.71: живые данные телефона (раз в минуту): потоки и потери к серверу; liveAt=0 — нет. */
    val liveTcp: Int = 0,
    val liveUdp: Int = 0,
    val lossPct: Double? = null,
    val liveAt: Long = 0L,
    /** 3.0.1: прямые потоки, сеть («cell»/«wifi»/«other»), оператор и белые списки («yes»/«no»). */
    val liveDirect: Int = 0,
    val liveNet: String = "",
    val operator: String = "",
    val whitelist: String = "",
)

/** WARP on the server (`/admin/warp`). */
data class WarpStatus(
    val enabled: Boolean,
    val running: Boolean,
    val address: String,
    val handshakeOk: Boolean,
    val clients: Int,
    val error: String,
)

/** Server data shown on the server tab (`/admin/server`). */
data class ServerInfo(
    val version: String,
    val hostname: String,
    val os: String,
    val kernel: String,
    val cpuModel: String,
    val cpuCores: Int,
    val cpuPercent: Double,
    val load: String,
    val memTotal: Long,
    val memAvailable: Long,
    val diskTotal: Long,
    val diskFree: Long,
    val systemUptime: Long,
    val serviceUptime: Long,
    val nat: String,
    val activeConns: Int,
    val totalConns: Long,
    val onlineDevices: Int,
    val bytesUp: Long,
    val bytesDown: Long,
    val keysTotal: Int,
    val keysActive: Int,
    val dtlsPort: Int,
    val rawPort: Int,
    val diagKey: String,
    /** Tunnel traffic this calendar month and all time; 0 on servers before 1.6.5. */
    val monthUp: Long = 0,
    val monthDown: Long = 0,
    val totalUp: Long = 0,
    val totalDown: Long = 0,
    /** When the all-time count started (unix s); 0 — the server does not count it. */
    val trafficSince: Long = 0,
)

/** HTTPS admin API of the WDTT server, pinned to the certificate fingerprint read at deploy. */
object AdminApi {
    private val clients = ConcurrentHashMap<String, OkHttpClient>()

    private fun client(pin: String): OkHttpClient {
        require(pin.startsWith("sha256/")) { "Сертификат сервера не сохранён." }
        return clients.getOrPut(pin) {
            val expected = Base64.decode(pin.removePrefix("sha256/"), Base64.DEFAULT)
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
                    throw CertificateException("client certificates are not accepted")
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                    val cert = chain?.firstOrNull() ?: throw CertificateException("no certificate")
                    val actual = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
                    if (!MessageDigest.isEqual(expected, actual)) throw CertificateException("certificate mismatch")
                }
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
            OkHttpClient.Builder()
                .sslSocketFactory(ssl.socketFactory, tm)
                .hostnameVerifier { _, _ -> true }
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
        }
    }

    private fun base(s: OwnServer): String {
        val h = s.host.trim()
        return "https://${if (h.contains(':') && !h.startsWith('[')) "[$h]" else h}:${s.adminPort}"
    }

    private suspend fun call(s: OwnServer, path: String, body: RequestBody? = null): kotlin.Result<JSONObject> =
        withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder().url(base(s) + path)
                    .header("Authorization", "Bearer ${s.adminToken}")
                    .apply { if (body != null) post(body) else get() }
                    .build()
                client(s.adminCertPin).newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val err = runCatching { JSONObject(text).optString("error") }.getOrNull().orEmpty()
                        throw IllegalStateException(
                            when (resp.code) {
                                401 -> "Сервер отклонил токен управления."
                                // A missing key comes with a JSON error; a missing route (old server) without one.
                                404 -> if (path.startsWith("/admin/passwords") && err.isNotBlank()) "Ключ не найден." else "Версия сервера не поддерживает эту функцию. Переустановите сервер."
                                else -> err.ifBlank { "HTTP ${resp.code}" }
                            }
                        )
                    }
                    if (text.isBlank()) JSONObject() else JSONObject(text)
                }
            }.recoverCatching { e ->
                throw if (e is IllegalStateException) e
                else IllegalStateException("Сервер недоступен: ${e.message ?: e.javaClass.simpleName}")
            }
        }

    private fun parseKey(o: JSONObject): ObsKey {
        val ids = o.optJSONArray("device_ids")
        return ObsKey(
            password = o.optString("password"),
            label = o.optString("label"),
            vkHash = o.optString("vk_hash"),
            maxDevices = o.optInt("max_devices", 1),
            deviceIds = if (ids == null) emptyList() else (0 until ids.length()).map { ids.optString(it) },
            expiresAt = o.optLong("expires_at", 0L),
            isDeactivated = o.optBoolean("is_deactivated", false),
            downBytes = o.optLong("down_bytes", 0L),
            upBytes = o.optLong("up_bytes", 0L),
            activeDevices = o.optInt("active_devices", 0),
            warp = o.optBoolean("warp", false),
            limitsSupported = o.has("quota_bytes"),
            quotaBytes = o.optLong("quota_bytes", 0L),
            quotaUsed = o.optLong("quota_used", 0L),
            speedMbit = o.optInt("speed_mbit", 0),
            devices = o.optJSONArray("devices")?.let { a ->
                (0 until a.length()).mapNotNull { i -> a.optJSONObject(i) }.map { d ->
                    ObsDevice(
                        id = d.optString("id"), name = d.optString("name"), app = d.optString("app"),
                        online = d.optBoolean("online"), lastSeen = d.optLong("last_seen"),
                        downBytes = d.optLong("down_bytes"), upBytes = d.optLong("up_bytes"),
                        model = d.optString("model"), custom = d.optString("custom"),
                        streams = d.optInt("streams", 0), report = d.optString("report"), reportAt = d.optLong("report_at", 0L), mode = d.optString("mode"),
                        liveTcp = d.optInt("live_tcp", 0), liveUdp = d.optInt("live_udp", 0),
                        lossPct = if (d.optBoolean("loss_known", false)) d.optDouble("loss_pct", 0.0) else null,
                        liveAt = d.optLong("live_at", 0L),
                        liveDirect = d.optInt("live_direct", 0), liveNet = d.optString("live_net"),
                        operator = d.optString("operator"), whitelist = d.optString("whitelist"),
                        issues = d.optJSONArray("issues")?.let { a -> (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() } }.orEmpty(),
                    )
                }
            } ?: emptyList(),
        )
    }

    suspend fun serverInfo(s: OwnServer): kotlin.Result<ServerInfo> = call(s, "/admin/server").map { o ->
        ServerInfo(
            version = o.optString("version"),
            hostname = o.optString("hostname"),
            os = o.optString("os"),
            kernel = o.optString("kernel"),
            cpuModel = o.optString("cpu_model"),
            cpuCores = o.optInt("cpu_cores"),
            cpuPercent = o.optDouble("cpu_percent", 0.0),
            load = listOf(o.optString("load1"), o.optString("load5"), o.optString("load15")).joinToString(" · "),
            memTotal = o.optLong("mem_total"),
            memAvailable = o.optLong("mem_available"),
            diskTotal = o.optLong("disk_total"),
            diskFree = o.optLong("disk_free"),
            systemUptime = o.optLong("system_uptime"),
            serviceUptime = o.optLong("service_uptime"),
            nat = o.optString("nat"),
            activeConns = o.optInt("active_conns"),
            totalConns = o.optLong("total_conns"),
            onlineDevices = o.optInt("online_devices"),
            bytesUp = o.optLong("bytes_up"),
            bytesDown = o.optLong("bytes_down"),
            keysTotal = o.optInt("keys_total"),
            keysActive = o.optInt("keys_active"),
            dtlsPort = o.optInt("dtls_port"),
            rawPort = o.optInt("raw_port"),
            diagKey = o.optString("diag_key"),
            monthUp = o.optLong("traffic_month_up"),
            monthDown = o.optLong("traffic_month_down"),
            totalUp = o.optLong("traffic_total_up"),
            totalDown = o.optLong("traffic_total_down"),
            trafficSince = o.optLong("traffic_since"),
        )
    }

    /** Restarts the WDTT service through the panel; systemd starts it again in ~5 s. */
    suspend fun restart(s: OwnServer) = call(s, "/admin/restart", FormBody.Builder().build()).map { }

    suspend fun listKeys(s: OwnServer): kotlin.Result<List<ObsKey>> = call(s, "/admin/passwords").map { o ->
        val arr = o.optJSONArray("passwords")
        if (arr == null) emptyList() else (0 until arr.length()).map { parseKey(arr.getJSONObject(it)) }
            .sortedWith(compareBy<ObsKey> { it.isDeactivated }.thenBy { it.label.lowercase() })
    }

    /** days: 1..365, counted from now. */
    suspend fun createKey(
        s: OwnServer, label: String, vkHash: String, days: Int, maxDevices: Int,
        password: String = "", warp: Boolean = false,
    ): kotlin.Result<ObsKey> =
        // В режиме VK Teams звонок не нужен; пустой хеш заменяем плейсхолдером
        // "vkteams", чтобы и старый сервер (где vk_hash обязателен) принял ключ.
        call(
            s, "/admin/passwords",
            FormBody.Builder().add("vk_hash", vkHash.ifBlank { "vkteams" }).add("days", days.toString())
                .add("max_devices", maxDevices.toString()).add("label", label)
                .add("warp", if (warp) "1" else "0")
                .apply { if (password.isNotBlank()) add("password", password.trim()) }
                .build(),
        ).map(::parseKey)

    suspend fun renameKey(s: OwnServer, password: String, newPassword: String): kotlin.Result<ObsKey> =
        call(s, "/admin/passwords/rename",
            FormBody.Builder().add("password", password).add("new_password", newPassword.trim()).build(),
        ).map(::parseKey)

    private fun parseWarp(o: JSONObject) = WarpStatus(
        enabled = o.optBoolean("enabled"),
        running = o.optBoolean("running"),
        address = o.optString("address"),
        handshakeOk = o.optBoolean("handshake_ok"),
        clients = o.optInt("clients"),
        error = o.optString("error"),
    )

    suspend fun warpStatus(s: OwnServer): kotlin.Result<WarpStatus> = call(s, "/admin/warp").map(::parseWarp)

    suspend fun setWarp(s: OwnServer, enabled: Boolean): kotlin.Result<WarpStatus> =
        call(s, "/admin/warp", FormBody.Builder().add("enabled", if (enabled) "1" else "0").build()).map(::parseWarp)

    /** Check of WARP from the server itself, with the client addresses routed through it. */
    data class WarpTest(val ok: Boolean, val ip: String, val location: String, val error: String, val routed: Int, val wanted: Int)

    suspend fun warpTest(s: OwnServer): kotlin.Result<WarpTest> = call(s, "/admin/warp/test").map { o ->
        WarpTest(
            ok = o.optBoolean("ok"),
            ip = o.optString("ip"),
            location = listOf(o.optString("loc"), o.optString("colo")).filter { it.isNotBlank() }.joinToString(" · "),
            error = o.optString("error"),
            routed = o.optJSONArray("routed")?.length() ?: 0,
            wanted = o.optJSONArray("wanted")?.length() ?: 0,
        )
    }

    /** Raw backup JSON: keys, devices and server WireGuard keys. */
    /** 2.2.41: отчёты об ошибках с телефонов пользователей, новые первыми. */
    suspend fun reports(s: OwnServer): kotlin.Result<String> = call(s, "/admin/reports").map { it.optString("reports") }

    suspend fun backup(s: OwnServer): kotlin.Result<String> = call(s, "/admin/backup").map { it.toString() }

    /** Uploads a backup; the server restarts with the restored keys. Returns the number of keys. */
    suspend fun restore(s: OwnServer, backupJson: String): kotlin.Result<Int> =
        call(s, "/admin/restore", backupJson.toRequestBody("application/json".toMediaType())).map { it.optInt("keys") }

    suspend fun updateKey(
        s: OwnServer, password: String,
        label: String? = null, vkHash: String? = null, maxDevices: Int? = null, days: Int? = null, warp: Boolean? = null,
        quotaGb: Int? = null, speedMbit: Int? = null, resetQuota: Boolean = false,
    ): kotlin.Result<ObsKey> {
        val b = FormBody.Builder().add("password", password)
        warp?.let { b.add("warp", if (it) "1" else "0") }
        label?.let { b.add("label", it) }
        vkHash?.let { b.add("vk_hash", it) }
        maxDevices?.let { b.add("max_devices", it.toString()) }
        days?.let { b.add("days", it.toString()) }
        quotaGb?.let { b.add("quota_gb", it.toString()) }
        speedMbit?.let { b.add("speed_mbit", it.toString()) }
        if (resetQuota) b.add("reset_quota", "1")
        return call(s, "/admin/passwords/update", b.build()).map(::parseKey)
    }

    private suspend fun action(s: OwnServer, path: String, password: String, extra: Pair<String, String>? = null) =
        call(s, path, FormBody.Builder().add("password", password).apply { extra?.let { add(it.first, it.second) } }.build())

    suspend fun setActive(s: OwnServer, password: String, active: Boolean) =
        action(s, if (active) "/admin/passwords/activate" else "/admin/passwords/deactivate", password).map(::parseKey)

    suspend fun unbindDevice(s: OwnServer, password: String, deviceId: String) =
        action(s, "/admin/passwords/unbind-device", password, "device_id" to deviceId).map(::parseKey)

    /** Owner's name for a device of the key; empty [name] returns to the model. */
    suspend fun setDeviceName(s: OwnServer, password: String, deviceId: String, name: String) =
        call(s, "/admin/passwords/device-name",
            FormBody.Builder().add("password", password).add("device_id", deviceId).add("name", name.trim()).build(),
        ).map(::parseKey)

    suspend fun deleteKey(s: OwnServer, password: String) =
        action(s, "/admin/passwords/delete", password).map { }
}
