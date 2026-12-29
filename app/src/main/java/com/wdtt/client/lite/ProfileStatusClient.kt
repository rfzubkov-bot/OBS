package com.wdtt.client.lite

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import com.wdtt.client.PeerAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Asks the qWDTT server about a profile: expiry date and bound devices
 * (`/api/profile/challenge` + `/api/profile/status`, HMAC proof with the profile password).
 */
object ProfileStatusClient {
    /** Port of the server HTTP API (the same TCP port as the server's main listener). */
    const val API_PORT = 56000

    /**
     * The API listens on the server's main (DTLS) port. A profile link carries it in
     * the peer (56000, or 57000 for a separate OBS install); raw/direct ports are not the API.
     */
    fun apiPortFor(peer: String): Int {
        val p = PeerAddress.port(peer) ?: return API_PORT
        // RAW connects to the raw port (main + 3): a separate install on 57000 has its
        // API on 57000, not 56000 (the old mapping sent API calls to a closed port).
        return when (p) {
            56001, 56002, 56003 -> 56000
            57001, 57002, 57003 -> 57000
            else -> p
        }
    }
    /** Local entrance the Go client opens while the RAW tunnel is up. */
    const val TUNNEL_PROXY = "127.0.0.1:9123"

    /**
     * 2.2.63: ключ входа в API-прокси клиента, новый при каждом запуске. Порт 127.0.0.1 открыт
     * любому приложению телефона; без ключа прокси отвечает 403 (go_client/api_tunnel.go).
     */
    val tunnelKey: String = java.util.UUID.randomUUID().toString().replace("-", "")
    const val KEY_HEADER = "X-Obs-Key"

    /** Ключ — только в запросы к локальному прокси, не на сервер напрямую. */
    fun withTunnelKey(conn: java.net.HttpURLConnection): java.net.HttpURLConnection {
        if (conn.url.host == "127.0.0.1") conn.setRequestProperty(KEY_HEADER, tunnelKey)
        return conn
    }

    /** Server host of the running tunnel, set when the client starts. */
    @Volatile var tunnelHost: String = ""

    /** The client reported that its local entrance into the tunnel is open. */
    @Volatile var tunnelReady: Boolean = false

    /**
     * Where to send API requests for [peer]: through the running tunnel when it leads to
     * the same server (works on networks with whitelists), otherwise directly.
     */
    private fun endpoints(peer: String): List<String> {
        // The API listens on the server's main port; a profile link may carry another
        // port (direct or raw), which must not be used for the API.
        val direct = "http://${PeerAddress.httpEndpoint(PeerAddress.host(peer), apiPortFor(peer))}"
        val viaTunnel = tunnelReady && com.wdtt.client.TunnelManager.running.value &&
            tunnelHost.isNotBlank() && PeerAddress.host(peer) == tunnelHost
        return if (viaTunnel) listOf("http://$TUNNEL_PROXY", direct) else listOf(direct)
    }

    /** First endpoint that answers the challenge, with its nonce. */
    private fun open(peer: String): Pair<String, String>? {
        for (e in endpoints(peer)) {
            val nonce = challenge(e)
            if (nonce != null) return e to nonce
        }
        return null
    }

    /** API requests go to the connection log, so a failure can be read there. */
    private fun log(text: String) = RawLog.add("[API] $text")
    private fun Throwable.describe() = "${javaClass.simpleName}: ${message ?: "без описания"}"
    private const val DEFAULT_DTLS_PORT = 56000
    private const val TIMEOUT_MS = 5000

    /** «Samsung SM-S918B», «Xiaomi 23049PCD8G»: what the owner sees for this device. */
    fun deviceName(): String {
        val maker = android.os.Build.MANUFACTURER.orEmpty().trim().replaceFirstChar { it.uppercase() }
        val model = android.os.Build.MODEL.orEmpty().trim()
        return if (model.startsWith(maker, ignoreCase = true)) model else "$maker $model".trim()
    }

    @SuppressLint("HardwareIds")
    fun deviceId(context: Context): String =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "unknown"

    /** Result of asking the server about a profile before it is added or connected. */
    sealed interface Check {
        data class Ok(
            val info: SubscriptionInfo,
            val thisDeviceBound: Boolean,
            /** Сервер принимает Raw; null — сервер старой версии и не сообщает. */
            val raw: Boolean? = null,
        ) : Check
        /** The server answered but did not accept the profile: wrong password or expired. */
        data object Rejected : Check
        data object Unreachable : Check
        /** vless:// vmess:// trojan:// ss:// key: not a WDTT server, nothing to ask. */
        data class Proxy(val title: String) : Check
    }

    suspend fun check(context: Context, peer: String, password: String): Check = withContext(Dispatchers.IO) {
        if (ProxyLinks.isProxyLink(password)) return@withContext Check.Proxy(ProxyLinks.info(password)?.title ?: "Прокси")
        if (peer.isBlank() || password.isBlank()) return@withContext Check.Rejected
        val (endpoint, nonce) = open(peer) ?: return@withContext Check.Unreachable
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$endpoint/api/profile/status").openConnection() as HttpURLConnection).let(::withTunnelKey).apply {
                requestMethod = "POST"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                useCaches = false
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("Accept", "application/json")
            }
            conn.outputStream.use { it.write(proofBody("status", password, deviceId(context), nonce).toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            log("status → HTTP $code")
            when (code) {
                200 -> {
                    val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                    Check.Ok(
                        SubscriptionInfo(
                            expiresAt = json.optLong("expires_at", 0L),
                            maxDevices = json.optInt("max_devices", 1),
                            boundDevices = json.optInt("bound_devices", 0),
                            checkedAt = System.currentTimeMillis(),
                        ),
                        thisDeviceBound = json.optBoolean("is_current_bound", false),
                        raw = if (json.has("raw")) json.optBoolean("raw") else null,
                    )
                }
                401, 403 -> Check.Rejected
                else -> Check.Unreachable
            }
        } catch (e: Exception) {
            log("status: ${e.describe()}")
            Check.Unreachable
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Subscription status of a key. A 401 is retried once with a fresh nonce (a nonce
     * used up by a parallel request); a second 401 means the server does not accept
     * the key — [onRejected] is called (wrong/changed password, deleted or expired).
     */
    suspend fun fetch(context: Context, peer: String, password: String, onRejected: (suspend () -> Unit)? = null): SubscriptionInfo? =
        withContext(Dispatchers.IO) {
            for (attempt in 1..2) {
                when (val r = fetchOnce(context, peer, password)) {
                    is FetchResult.Ok -> return@withContext r.info
                    FetchResult.Rejected -> if (attempt == 2) {
                        log("status: ${PeerAddress.host(peer)} не принимает ключ (пароль сменён, ключ удалён или срок истёк)")
                        onRejected?.invoke()
                        return@withContext null
                    }
                    FetchResult.Failed -> return@withContext null
                }
            }
            null
        }

    private sealed interface FetchResult {
        data class Ok(val info: SubscriptionInfo) : FetchResult
        data object Rejected : FetchResult
        data object Failed : FetchResult
    }

    private suspend fun fetchOnce(context: Context, peer: String, password: String): FetchResult =
        withContext(Dispatchers.IO) {
            if (peer.isBlank() || password.isBlank()) return@withContext FetchResult.Failed
            val (endpoint, nonce) = open(peer) ?: return@withContext FetchResult.Failed
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("$endpoint/api/profile/status").openConnection() as HttpURLConnection).let(::withTunnelKey).apply {
                    requestMethod = "POST"
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    useCaches = false
                    doOutput = true
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                    setRequestProperty("Accept", "application/json")
                }
                val body = proofBody("status", password, deviceId(context), nonce)
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                log("status ${PeerAddress.host(peer)} → HTTP $code")
                if (code == 401 || code == 403) return@withContext FetchResult.Rejected
                if (code != 200) return@withContext FetchResult.Failed
                val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                FetchResult.Ok(SubscriptionInfo(
                    expiresAt = json.optLong("expires_at", 0L),
                    maxDevices = json.optInt("max_devices", 1),
                    boundDevices = json.optInt("bound_devices", 0),
                    checkedAt = System.currentTimeMillis(),
                    vkHash = json.optString("vk_hash", "").trim(),
                    label = json.optString("label", "").trim(),
                ))
            } catch (e: Exception) {
                log("status: ${e.describe()}")
                FetchResult.Failed
            } finally {
                conn?.disconnect()
            }
        }

    /** Unbinds this device from the profile password, freeing its place for another device. */
    suspend fun unbindThisDevice(context: Context, peer: String, password: String): Boolean = withContext(Dispatchers.IO) {
        if (peer.isBlank() || password.isBlank()) return@withContext false
        val (endpoint, nonce) = open(peer) ?: return@withContext false
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$endpoint/api/profile/unbind").openConnection() as HttpURLConnection).let(::withTunnelKey).apply {
                requestMethod = "POST"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            val body = proofBody("unbind", password, deviceId(context), nonce)
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            log("unbind → HTTP $code")
            code == 200
        } catch (e: Exception) {
            log("unbind: ${e.describe()}")
            false
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Отвечает ли сервер напрямую, мимо туннеля и VK (приложение само не идёт
     * через свой VPN). Нужен, чтобы понять, кто молчит, когда стоит весь туннель.
     */
    suspend fun reachableDirect(peer: String): Boolean = directReach(peer) == DirectReach.OK

    /** Итог проверки сервера напрямую. */
    enum class DirectReach {
        /** Сервер ответил. */
        OK,
        /** Адрес известен, но сервер не ответил. */
        NO_ANSWER,
        /**
         * Имя сервера не нашлось через DNS. Это сбой DNS или сети, а не сервера:
         * по нему профиль не переключают (журнал 11.12, 17:34 — «Авто» сменил
         * профиль дважды, пока у телефона пропал мобильный интернет).
         */
        NO_DNS,
    }

    suspend fun directReach(peer: String): DirectReach = withContext(Dispatchers.IO) {
        if (peer.isBlank()) return@withContext DirectReach.NO_ANSWER
        val host = PeerAddress.host(peer)
        if (!looksLikeIp(host)) {
            try {
                java.net.InetAddress.getAllByName(host)
            } catch (_: java.net.UnknownHostException) {
                log("DNS: имя $host не находится")
                return@withContext DirectReach.NO_DNS
            } catch (_: Exception) {
                // Другие ошибки разрешения имени проверит сам запрос.
            }
        }
        if (challenge("http://${PeerAddress.httpEndpoint(host, apiPortFor(peer))}") != null) DirectReach.OK
        else DirectReach.NO_ANSWER
    }

    internal fun looksLikeIp(host: String): Boolean =
        host.isNotEmpty() && (host.contains(':') || host.all { it.isDigit() || it == '.' })

    /** 2.2.41: отчёт об ошибках; true — сервер принял. */
    suspend fun sendReport(context: Context, peer: String, password: String, report: String): Boolean = withContext(Dispatchers.IO) {
        if (peer.isBlank() || password.isBlank() || ProxyLinks.isProxyLink(password)) return@withContext false
        val (endpoint, nonce) = open(peer) ?: return@withContext false
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("$endpoint/api/report").openConnection() as HttpURLConnection).let(::withTunnelKey).apply {
                requestMethod = "POST"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            }
            val body = proofBody("report", password, deviceId(context), nonce) + "&report=" + URLEncoder.encode(report, "UTF-8")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            log("report → HTTP $code")
            code == 200
        } catch (e: Exception) {
            log("report: ${e.describe()}")
            false
        } finally {
            conn?.disconnect()
        }
    }

    /** 2.2.3: one challenge at a time per server, and none for 10 s after a failure (no bursts). */
    private val challengeLocks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private val challengeFailedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    internal const val CHALLENGE_FAIL_HOLD_MS = 10_000L

    internal fun challengeOnHold(failedAt: Long?, now: Long): Boolean =
        failedAt != null && now - failedAt in 0 until CHALLENGE_FAIL_HOLD_MS

    private fun challenge(endpoint: String): String? =
        synchronized(challengeLocks.getOrPut(endpoint) { Any() }) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (challengeOnHold(challengeFailedAt[endpoint], now)) {
                log("challenge $endpoint: недавно не ответил — пропускаю")
                return@synchronized null
            }
            challengeOnce(endpoint).also {
                if (it == null) challengeFailedAt[endpoint] = android.os.SystemClock.elapsedRealtime()
                else challengeFailedAt.remove(endpoint)
            }
        }

    private fun challengeOnce(endpoint: String): String? {
        log("challenge $endpoint")
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("$endpoint/api/profile/challenge").openConnection() as HttpURLConnection).let(::withTunnelKey).apply {
                requestMethod = "POST"
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                doOutput = true
            }
            conn.outputStream.use { it.write(ByteArray(0)) }
            val code = conn.responseCode
            log("challenge → HTTP $code")
            if (code != 200) null
            else JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                .optString("nonce").takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            log("challenge: ${e.describe()}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun proofBody(action: String, password: String, deviceId: String, nonce: String): String {
        val keyId = MessageDigest.getInstance("SHA-256")
            .digest(("WDTT-PROFILE-ID-v1\u0000" + password).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val proof = mac.doFinal("$action\n$deviceId\n$nonce".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return "device_id=${URLEncoder.encode(deviceId, "UTF-8")}" +
            "&nonce=${URLEncoder.encode(nonce, "UTF-8")}" +
            "&key_id=$keyId&proof=$proof" +
            // Shown to the key owner next to this device (not part of the proof).
            "&device_name=${URLEncoder.encode(deviceName(), "UTF-8")}" +
            "&app_version=${URLEncoder.encode(com.wdtt.client.BuildConfig.VERSION_NAME, "UTF-8")}"
    }
}
