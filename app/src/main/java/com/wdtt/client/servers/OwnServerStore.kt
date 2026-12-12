package com.wdtt.client.servers

import com.wdtt.client.SettingsStore
import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.wdtt.client.SecureStringStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A VPS the user deploys the WDTT server to and manages from the app. */
data class OwnServer(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "",
    val host: String = "",
    val sshPort: Int = 22,
    val sshLogin: String = "root",
    val sshPassword: String = "",
    val sshPrivateKey: String = "",
    val sshKeyPassphrase: String = "",
    /** Owner password of the server (main.password). */
    val mainPassword: String = "",
    val adminToken: String = "",
    val adminCertPin: String = "",
    val adminPort: Int = 56002,
    val dtlsPort: Int = 56000,
    val wgPort: Int = 56001,
    val rawPort: Int = 56003,
    /** VK call hash created through the VK account at deploy; used for new keys. */
    val vkHash: String = "",
    /** Profile id of the owner's own key on this device. */
    val ownProfileId: String = "",
    val deployedAt: Long = 0L,
    /** Domain the client keys point to (e.g. name.duckdns.org); empty — the IP. */
    val domain: String = "",
    /** DuckDNS token: the app points the domain to the server after install, update and restore. */
    val duckToken: String = "",
    /**
     * "obs" — separate install next to another WDTT on the same VPS (own service,
     * folder, interfaces, subnets, ports 57000+). Empty — the original WDTT names.
     */
    val instance: String = "",
    /** DNS the server gives its clients, IPv4 through commas. */
    val dns: String = SettingsStore.DEFAULT_SERVER_DNS,
) {
    val separate: Boolean get() = instance.isNotBlank()
    val serviceName: String get() = if (separate) "obs-wdtt" else "wdtt"
    val configDir: String get() = "/etc/$serviceName"

    /** Address written into client keys: the domain survives a move to another server. */
    val publicHost: String get() = domain.trim().ifBlank { host.trim() }

    val deployed: Boolean get() = adminToken.isNotBlank() && adminCertPin.isNotBlank()
    val usesKey: Boolean get() = sshPrivateKey.isNotBlank()
    val title: String get() = name.ifBlank { host }

    /** VK calls of the server (up to [MAX_CALLS]); the first is the main one, the rest are backups. */
    val calls: List<String> get() = vkHash.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    companion object {
        const val MAX_CALLS = 4
    }
}

/** Servers are kept as one encrypted JSON list: they hold SSH passwords and admin tokens. */
class OwnServerStore(context: Context) {
    private val appContext = context.applicationContext
    private val secure = SecureStringStore(appContext)

    companion object {
        private val Context.serversData by preferencesDataStore("own_servers")
        private val LIST = stringPreferencesKey("servers_enc")
    }

    private fun toJson(s: OwnServer) = JSONObject().apply {
        put("id", s.id); put("name", s.name); put("host", s.host); put("sshPort", s.sshPort)
        put("sshLogin", s.sshLogin); put("sshPassword", s.sshPassword); put("sshPrivateKey", s.sshPrivateKey)
        put("sshKeyPassphrase", s.sshKeyPassphrase); put("mainPassword", s.mainPassword)
        put("adminToken", s.adminToken); put("adminCertPin", s.adminCertPin); put("adminPort", s.adminPort)
        put("dtlsPort", s.dtlsPort); put("wgPort", s.wgPort); put("rawPort", s.rawPort)
        put("vkHash", s.vkHash); put("ownProfileId", s.ownProfileId); put("deployedAt", s.deployedAt)
        put("domain", s.domain); put("duckToken", s.duckToken); put("instance", s.instance)
        put("dns", s.dns)
    }

    private fun fromJson(o: JSONObject) = OwnServer(
        id = o.optString("id"), name = o.optString("name"), host = o.optString("host"),
        sshPort = o.optInt("sshPort", 22), sshLogin = o.optString("sshLogin", "root"),
        sshPassword = o.optString("sshPassword"), sshPrivateKey = o.optString("sshPrivateKey"),
        sshKeyPassphrase = o.optString("sshKeyPassphrase"), mainPassword = o.optString("mainPassword"),
        adminToken = o.optString("adminToken"), adminCertPin = o.optString("adminCertPin"),
        adminPort = o.optInt("adminPort", 56002), dtlsPort = o.optInt("dtlsPort", 56000),
        wgPort = o.optInt("wgPort", 56001), rawPort = o.optInt("rawPort", 56003),
        vkHash = o.optString("vkHash"), ownProfileId = o.optString("ownProfileId"),
        deployedAt = o.optLong("deployedAt", 0L),
        domain = o.optString("domain"), duckToken = o.optString("duckToken"), instance = o.optString("instance"),
        dns = o.optString("dns").takeIf { SettingsStore.parseIpv4List(it).isNotEmpty() } ?: SettingsStore.DEFAULT_SERVER_DNS,
    )

    private fun decode(enc: String?): List<OwnServer> {
        val raw = secure.decrypt(enc ?: return emptyList()) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { fromJson(arr.getJSONObject(it)) }
        }.getOrDefault(emptyList())
    }

    val servers: Flow<List<OwnServer>> = appContext.serversData.data
        .catch { emit(emptyPreferences()) }
        .map { decode(it[LIST]) }

    suspend fun all(): List<OwnServer> = servers.first()
    suspend fun get(id: String): OwnServer? = all().firstOrNull { it.id == id }

    suspend fun save(server: OwnServer) {
        appContext.serversData.edit { p ->
            val list = decode(p[LIST]).toMutableList()
            val i = list.indexOfFirst { it.id == server.id }
            if (i >= 0) list[i] = server else list.add(server)
            p[LIST] = secure.encrypt(JSONArray(list.map { toJson(it) }).toString())
        }
    }

    suspend fun delete(id: String) {
        appContext.serversData.edit { p ->
            val list = decode(p[LIST]).filterNot { it.id == id }
            p[LIST] = secure.encrypt(JSONArray(list.map { toJson(it) }).toString())
        }
    }
}
