package com.wdtt.client.servers

import android.content.Context
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.flow.MutableStateFlow
import java.security.MessageDigest
import java.util.Base64

/**
 * Ключи серверов SSH: запоминается ключ первого входа, другой ключ по тому же
 * адресу — отказ (кто-то перехватывает соединение или сервер переустановлен).
 */
internal class HostKeys(
    private val read: (String) -> String?,
    private val write: (String, String?) -> Unit,
) : HostKeyRepository {

    override fun check(host: String, key: ByteArray): Int {
        val seen = Base64.getEncoder().encodeToString(key)
        return when (read(host)) {
            null -> { write(host, seen); added.value = host to fingerprint(key); HostKeyRepository.OK }
            seen -> HostKeyRepository.OK
            else -> { changed.value = host to fingerprint(key); HostKeyRepository.CHANGED }
        }
    }

    fun forget(host: String) = write(host, null)

    override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit
    override fun remove(host: String, type: String?) = Unit
    override fun remove(host: String, type: String?, key: ByteArray?) = Unit
    override fun getKnownHostsRepositoryID(): String = "obs"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()

    companion object {
        /** Ключ изменился: адрес и отпечаток нового; экран спрашивает, доверять ли ему. */
        val changed = MutableStateFlow<Pair<String, String>?>(null)

        /** Ключ запомнен впервые: отпечаток показывается в журнале установки. */
        val added = MutableStateFlow<Pair<String, String>?>(null)

        fun fingerprint(key: ByteArray): String =
            "SHA256:" + Base64.getEncoder().withoutPadding()
                .encodeToString(MessageDigest.getInstance("SHA-256").digest(key))

        fun of(context: Context): HostKeys {
            val prefs = context.applicationContext.getSharedPreferences("ssh_host_keys", Context.MODE_PRIVATE)
            return HostKeys(
                read = { prefs.getString(it, null) },
                write = { host, value -> prefs.edit().putString(host, value).apply() },
            )
        }
    }
}
