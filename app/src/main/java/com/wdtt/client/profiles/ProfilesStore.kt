package com.wdtt.client

import android.content.Context
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID

/** Профили, сохранённые до переименования в «ОБС», называются «OBS · сервер». */
internal fun renameBrand(name: String): String =
    if (name == "OBS" || name.startsWith("OBS ")) "ОБС" + name.substring(3) else name

data class ConnectionProfile(
    val id: String,
    val name: String,
    val peer: String,
    val vkHashes: String,
    val workersPerHash: Int,
    val listenPort: Int,
    val password: String,
    val trafficMb: Double = 0.0,
    val groupId: String = "",
    val useGlobalHashes: Boolean = vkHashes.isBlank(),
    /** Ключ диагностики сервера (dk= из ссылки бота), пусто — нет. */
    val diagKey: String = "",
    /** Тип ключа: [KIND_RAW] (RAW-туннель) или [KIND_OBS] (классический WDTT через WireGuard). */
    val kind: String = KIND_RAW,
    /** Порт RAW сервера из ссылки (raw=), 0 — в ссылке не было. */
    val rawPort: Int = 0,
    /** Порт прямого пути сервера из ссылки (direct=), 0 — в ссылке не было. */
    val directPort: Int = 0,
) {
    val isObs: Boolean get() = kind == KIND_OBS
    /** vless:// vmess:// trojan:// ss:// key; [password] holds the whole link. */
    val isProxy: Boolean get() = kind == KIND_PROXY
    /** Cloudflare WARP: без сервера и ключа OBS. */
    val isWarp: Boolean get() = isProxy && password.startsWith("warp://")

    companion object {
        const val KIND_RAW = "raw"
        const val KIND_OBS = "obs"
        const val KIND_PROXY = "proxy"

        /** Порт из ссылки или файла: 1..65535, иначе 0. */
        fun linkPort(v: String?): Int = v?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 } ?: 0
    }
}

data class ProfileGroup(
    val id: String,
    val name: String
)

data class ProfileSubscription(
    val id: String,
    val name: String,
    val url: String,
    val description: String = "",
    val groupId: String = "",
    val trafficLimitMb: Double = 0.0,
    val remoteTrafficUsedMb: Double = 0.0,
    val remoteUpdatedAt: String = "",
    val lastSyncAt: Long = 0L,
    val lastSyncError: String = "",
    /** Как часто обновлять подписку, часы; 0 — только вручную. */
    val autoHours: Int = DEFAULT_AUTO_HOURS,
    /** Ключ не отвечает — брать самый быстрый рабочий из этой же подписки. */
    val pingSwitch: Boolean = true,
) {
    fun isDue(now: Long): Boolean = autoHours > 0 && now - lastSyncAt >= autoHours * 3_600_000L

    companion object {
        const val DEFAULT_AUTO_HOURS = 12
        val AUTO_HOURS = listOf(1, 3, 6, 12, 24)
    }
}

/** Что сделать с ключами подписки после обновления: [save] — записать, [removed] — удалить. */
internal data class SubscriptionMerge(val save: List<ConnectionProfile>, val removed: List<String>)

/**
 * Свежий список накладывается на старый: тот же ключ сохраняет id (а с ним выбор, порядок и трафик),
 * пропавшие из подписки удаляются.
 */
internal fun mergeSubscription(
    old: List<ConnectionProfile>,
    fresh: List<ConnectionProfile>,
    groupId: String,
): SubscriptionMerge {
    val free = old.toMutableList()
    val match = arrayOfNulls<ConnectionProfile>(fresh.size)
    // Сначала полные совпадения, потом по имени: панель могла сменить сам ключ.
    fun pass(same: (ConnectionProfile, ConnectionProfile) -> Boolean) = fresh.forEachIndexed { i, f ->
        if (match[i] == null) free.firstOrNull { same(it, f) }?.let { match[i] = it; free.remove(it) }
    }
    pass { a, b -> a.kind == b.kind && a.peer == b.peer && a.password == b.password }
    // Тот же ключ с другим названием (хвост ссылки после #).
    pass { a, b -> a.kind == b.kind && a.peer == b.peer && a.password.substringBefore('#') == b.password.substringBefore('#') }
    pass { a, b -> a.kind == b.kind && a.name == b.name }
    val save = fresh.mapIndexed { i, f ->
        val was = match[i]
        if (was == null) f.copy(groupId = groupId)
        else f.copy(id = was.id, groupId = groupId, trafficMb = was.trafficMb)
    }
    return SubscriptionMerge(save, free.map { it.id })
}

class ProfilesStore(context: Context) {
    private val appContext = context.applicationContext
    private val settings = SettingsStore(appContext)

    companion object {
        private val Context.dataStore by preferencesDataStore("profiles")
        private const val IDS_KEY = "profiles_ids"
        private fun idsKey() = stringPreferencesKey(IDS_KEY)

        /** Bridge: the WDTT profile a VLESS/VMess/Trojan/SS profile goes through; empty — direct. */
        private fun bridgeKey(id: String) = stringPreferencesKey("profile_bridge_via_$id")
        private fun nameKey(id: String) = stringPreferencesKey("profile_name_$id")
        private fun peerKey(id: String) = stringPreferencesKey("profile_peer_$id")
        private fun hashesKey(id: String) = stringPreferencesKey("profile_hashes_$id")
        private fun workersKey(id: String) = intPreferencesKey("profile_workers_$id")
        private fun portKey(id: String) = intPreferencesKey("profile_port_$id")
        private fun passKey(id: String) = stringPreferencesKey("profile_pass_enc_$id")
        private fun useGlobalHashesKey(id: String) = booleanPreferencesKey("profile_use_global_hashes_$id")
        private fun trafficKey(id: String) = androidx.datastore.preferences.core.doublePreferencesKey("profile_traffic_$id")
        private fun groupIdKey(id: String) = stringPreferencesKey("profile_group_id_$id")
        private fun diagKeyKey(id: String) = stringPreferencesKey("profile_diag_key_enc_$id")
        private fun kindKey(id: String) = stringPreferencesKey("profile_kind_$id")
        private fun rawPortKey(id: String) = intPreferencesKey("profile_raw_port_$id")
        private fun directPortKey(id: String) = intPreferencesKey("profile_direct_port_$id")

        private const val GROUPS_IDS_KEY = "groups_ids"
        private fun groupsIdsKey() = stringPreferencesKey(GROUPS_IDS_KEY)
        private fun groupNameKey(id: String) = stringPreferencesKey("group_name_$id")

        private const val SUBSCRIPTIONS_IDS_KEY = "subscriptions_ids"
        private val refreshLock = kotlinx.coroutines.sync.Mutex()
        private fun subscriptionsIdsKey() = stringPreferencesKey(SUBSCRIPTIONS_IDS_KEY)
        private fun subNameKey(id: String) = stringPreferencesKey("sub_name_$id")
        private fun subUrlKey(id: String) = stringPreferencesKey("sub_url_$id")
        private fun subDescKey(id: String) = stringPreferencesKey("sub_desc_$id")
        private fun subGroupIdKey(id: String) = stringPreferencesKey("sub_group_id_$id")
        private fun subTrafficLimitKey(id: String) = androidx.datastore.preferences.core.doublePreferencesKey("sub_traffic_limit_$id")
        private fun subRemoteTrafficKey(id: String) = androidx.datastore.preferences.core.doublePreferencesKey("sub_remote_traffic_$id")
        private fun subRemoteUpdatedKey(id: String) = stringPreferencesKey("sub_remote_updated_$id")
        private fun subLastSyncKey(id: String) = androidx.datastore.preferences.core.longPreferencesKey("sub_last_sync_$id")
        private fun subLastErrorKey(id: String) = stringPreferencesKey("sub_last_error_$id")
    private fun subAutoHoursKey(id: String) = intPreferencesKey("sub_auto_hours_$id")
    private fun subPingSwitchKey(id: String) = booleanPreferencesKey("sub_ping_switch_$id")
    }

    private val dataStore = appContext.dataStore
    private val secureStore = SecureStringStore(appContext)

    val profiles: Flow<List<ConnectionProfile>> = dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            val idsRaw = prefs[idsKey()] ?: ""
            if (idsRaw.isBlank()) return@map emptyList()
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val list = mutableListOf<ConnectionProfile>()
            for (id in ids) {
                val name = renameBrand(prefs[nameKey(id)] ?: "")
                val peer = prefs[peerKey(id)] ?: ""
                val hashes = prefs[hashesKey(id)] ?: ""
                val workers = prefs[workersKey(id)] ?: 9
                val port = prefs[portKey(id)] ?: 9000
                val enc = prefs[passKey(id)] ?: ""
                val pass = secureStore.decrypt(enc) ?: ""
                val traffic = prefs[trafficKey(id)] ?: 0.0
                val groupId = prefs[groupIdKey(id)] ?: ""
                val useGlobal = prefs[useGlobalHashesKey(id)] ?: true
                val diagKey = secureStore.decrypt(prefs[diagKeyKey(id)] ?: "") ?: ""
                val kind = prefs[kindKey(id)] ?: ConnectionProfile.KIND_RAW
                list.add(ConnectionProfile(id, name, peer, hashes, workers, port, pass, traffic, groupId, useGlobal, diagKey, kind,
                    rawPort = prefs[rawPortKey(id)] ?: 0, directPort = prefs[directPortKey(id)] ?: 0))
            }
            list
        }

    val groups: Flow<List<ProfileGroup>> = dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            val idsRaw = prefs[groupsIdsKey()] ?: ""
            if (idsRaw.isBlank()) return@map emptyList()
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            val list = mutableListOf<ProfileGroup>()
            for (id in ids) {
                val name = prefs[groupNameKey(id)] ?: ""
                list.add(ProfileGroup(id, name))
            }
            list
        }

    val subscriptions: Flow<List<ProfileSubscription>> = dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { prefs ->
            val idsRaw = prefs[subscriptionsIdsKey()] ?: ""
            if (idsRaw.isBlank()) return@map emptyList()
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            ids.mapNotNull { id ->
                val name = prefs[subNameKey(id)] ?: return@mapNotNull null
                val url = prefs[subUrlKey(id)] ?: ""
                ProfileSubscription(
                    id = id,
                    name = name,
                    url = url,
                    description = prefs[subDescKey(id)] ?: "",
                    groupId = prefs[subGroupIdKey(id)] ?: "",
                    trafficLimitMb = prefs[subTrafficLimitKey(id)] ?: 0.0,
                    remoteTrafficUsedMb = prefs[subRemoteTrafficKey(id)] ?: 0.0,
                    remoteUpdatedAt = prefs[subRemoteUpdatedKey(id)] ?: "",
                    lastSyncAt = prefs[subLastSyncKey(id)] ?: 0L,
                    lastSyncError = prefs[subLastErrorKey(id)] ?: "",
                    autoHours = prefs[subAutoHoursKey(id)] ?: ProfileSubscription.DEFAULT_AUTO_HOURS,
                    pingSwitch = prefs[subPingSwitchKey(id)] ?: true
                )
        }
    }

    suspend fun saveSubscription(sub: ProfileSubscription) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            val idsRaw = prefs[subscriptionsIdsKey()] ?: ""
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            if (!ids.contains(sub.id)) ids.add(sub.id)
            prefs[subscriptionsIdsKey()] = ids.joinToString(",")
            prefs[subNameKey(sub.id)] = sub.name
            prefs[subUrlKey(sub.id)] = sub.url
            prefs[subDescKey(sub.id)] = sub.description
            prefs[subGroupIdKey(sub.id)] = sub.groupId
            prefs[subTrafficLimitKey(sub.id)] = sub.trafficLimitMb
            prefs[subRemoteTrafficKey(sub.id)] = sub.remoteTrafficUsedMb
            prefs[subRemoteUpdatedKey(sub.id)] = sub.remoteUpdatedAt
            prefs[subLastSyncKey(sub.id)] = sub.lastSyncAt
            prefs[subLastErrorKey(sub.id)] = sub.lastSyncError
            prefs[subAutoHoursKey(sub.id)] = sub.autoHours
            prefs[subPingSwitchKey(sub.id)] = sub.pingSwitch
        }
    }

    suspend fun deleteSubscription(id: String) = withContext(Dispatchers.IO) {
        val sub = getSubscriptionOnce(id)
        if (sub?.groupId?.isNotBlank() == true) {
            deleteProfilesInGroup(sub.groupId)
            dataStore.edit { prefs ->
                val idsRaw = prefs[groupsIdsKey()] ?: ""
                val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
                ids.remove(sub.groupId)
                prefs[groupsIdsKey()] = ids.joinToString(",")
                prefs.remove(groupNameKey(sub.groupId))
            }
        }
        clearSubscriptionMetadata(id)
    }

    suspend fun getSubscriptionOnce(id: String): ProfileSubscription? {
        val prefs = dataStore.data.first()
        val name = prefs[subNameKey(id)] ?: return null
        return ProfileSubscription(
            id = id,
            name = name,
            url = prefs[subUrlKey(id)] ?: "",
            description = prefs[subDescKey(id)] ?: "",
            groupId = prefs[subGroupIdKey(id)] ?: "",
            trafficLimitMb = prefs[subTrafficLimitKey(id)] ?: 0.0,
            remoteTrafficUsedMb = prefs[subRemoteTrafficKey(id)] ?: 0.0,
            remoteUpdatedAt = prefs[subRemoteUpdatedKey(id)] ?: "",
            lastSyncAt = prefs[subLastSyncKey(id)] ?: 0L,
            lastSyncError = prefs[subLastErrorKey(id)] ?: "",
            autoHours = prefs[subAutoHoursKey(id)] ?: ProfileSubscription.DEFAULT_AUTO_HOURS,
            pingSwitch = prefs[subPingSwitchKey(id)] ?: true
        )
    }

    suspend fun addSubscription(url: String): Result<ProfileSubscription> = withContext(Dispatchers.IO) {
        val trimmedUrl = url.trim()
        if (trimmedUrl.isEmpty()) return@withContext Result.failure(IllegalArgumentException("Укажите адрес подписки"))

        try {
            // Та же ссылка ещё раз — это обновление, а не вторая копия.
            subscriptions.first().firstOrNull { it.url == trimmedUrl }?.let { known ->
                refreshSubscription(known.id).getOrThrow()
                return@withContext Result.success(known)
            }
            val parsed = SubscriptionImport.fetch(trimmedUrl).getOrThrow()
            val title = parsed.subscriptionName?.trim()?.takeIf { it.isNotEmpty() }
                ?: runCatching { java.net.URI(trimmedUrl).host }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: "Подписка"
            // Чужую папку с тем же именем не трогаем: берём свободное имя.
            val taken = groups.first().map { it.name.lowercase() }.toSet()
            val groupName = generateSequence(1) { it + 1 }
                .map { if (it == 1) title else "$title $it" }
                .first { it.lowercase() !in taken }
            val groupId = UUID.randomUUID().toString()
            saveGroup(ProfileGroup(groupId, groupName))
            val sub = ProfileSubscription(
                id = UUID.randomUUID().toString(),
                name = groupName,
                url = trimmedUrl,
                description = parsed.description,
                groupId = groupId,
                trafficLimitMb = parsed.trafficLimitMb,
                remoteTrafficUsedMb = parsed.trafficUsedMb,
                remoteUpdatedAt = parsed.updatedAt,
                lastSyncAt = System.currentTimeMillis(),
            )
            saveSubscription(sub)
            parsed.profiles.forEach { saveProfile(it.copy(groupId = groupId), fromSubscriptionSync = true) }
            Result.success(sub)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun refreshSubscription(id: String): Result<Int> = refreshLock.withLock { refreshLocked(id) }

    private suspend fun refreshLocked(id: String): Result<Int> = withContext(Dispatchers.IO) {
        val sub = getSubscriptionOnce(id) ?: return@withContext Result.failure(IllegalStateException("Подписка не найдена"))
        if (sub.url.isBlank()) return@withContext Result.failure(IllegalStateException("Адрес подписки пуст"))

        try {
            val parsed = SubscriptionImport.fetch(sub.url).getOrThrow()
            val groupId = sub.groupId.ifBlank { UUID.randomUUID().toString().also { saveGroup(ProfileGroup(it, sub.name)) } }
            val merge = mergeSubscription(profiles.first().filter { it.groupId == groupId }, parsed.profiles, groupId)
            val currentId = settings.currentProfileId.first()
            merge.save.forEach { saveProfile(it, fromSubscriptionSync = true) }
            merge.removed.forEach { deleteProfile(it) }
            // Выбранный ключ пропал из подписки — берём первый из свежих.
            if (currentId in merge.removed) merge.save.firstOrNull()?.let { applyProfile(appContext, it.id) }
            // Настройки и имя могли поменять, пока шла загрузка, — берём свежую запись.
            val now = getSubscriptionOnce(id) ?: return@withContext Result.failure<Int>(IllegalStateException("Подписка удалена"))
            saveSubscription(
                now.copy(
                    description = parsed.description.ifBlank { now.description },
                    groupId = groupId,
                    trafficLimitMb = parsed.trafficLimitMb,
                    remoteTrafficUsedMb = parsed.trafficUsedMb,
                    remoteUpdatedAt = parsed.updatedAt,
                    lastSyncAt = System.currentTimeMillis(),
                    lastSyncError = ""
                )
            )
            Result.success(merge.save.size)
        } catch (e: Exception) {
            getSubscriptionOnce(id)?.let {
                saveSubscription(it.copy(lastSyncAt = System.currentTimeMillis(), lastSyncError = e.message ?: "Ошибка"))
            }
            Result.failure(e)
        }
    }

    /** Обновляет подписки, у которых подошёл их собственный срок. */
    suspend fun refreshDueSubscriptions() = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        // Запас 5 минут: часовая задача приходит неточно, иначе «раз в час» стало бы «раз в два».
        subscriptions.first().filter { it.isDue(now + 5 * 60_000L) }.forEach { refreshSubscription(it.id) }
    }

    suspend fun renameSubscription(id: String, name: String) = withContext(Dispatchers.IO) {
        val sub = getSubscriptionOnce(id) ?: return@withContext
        val trimmed = name.trim().takeIf { it.isNotEmpty() } ?: return@withContext
        saveSubscription(sub.copy(name = trimmed))
        if (sub.groupId.isNotBlank()) saveGroup(ProfileGroup(sub.groupId, trimmed))
    }

    suspend fun isSubscriptionGroup(groupId: String): Boolean {
        if (groupId.isBlank()) return false
        return subscriptions.first().any { it.groupId == groupId }
    }

    private suspend fun clearSubscriptionMetadata(id: String) {
        dataStore.edit { prefs ->
            val idsRaw = prefs[subscriptionsIdsKey()] ?: ""
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            ids.remove(id)
            prefs[subscriptionsIdsKey()] = ids.joinToString(",")
            prefs.remove(subNameKey(id))
            prefs.remove(subUrlKey(id))
            prefs.remove(subDescKey(id))
            prefs.remove(subGroupIdKey(id))
            prefs.remove(subTrafficLimitKey(id))
            prefs.remove(subRemoteTrafficKey(id))
            prefs.remove(subRemoteUpdatedKey(id))
            prefs.remove(subLastSyncKey(id))
            prefs.remove(subLastErrorKey(id))
            prefs.remove(subAutoHoursKey(id))
            prefs.remove(subPingSwitchKey(id))
        }
    }

    suspend fun saveProfile(profile: ConnectionProfile, fromSubscriptionSync: Boolean = false) = withContext(Dispatchers.IO) {
        if (!fromSubscriptionSync && profile.groupId.isNotBlank() && isSubscriptionGroup(profile.groupId)) {
            val existing = getProfileOnce(profile.id)
            if (existing == null || existing.groupId != profile.groupId) {
                throw IllegalArgumentException("В папку подписки нельзя добавлять профили вручную")
            }
        }
        dataStore.edit { prefs ->
            val idsRaw = prefs[idsKey()] ?: ""
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            if (!ids.contains(profile.id)) ids.add(profile.id)
            prefs[idsKey()] = ids.joinToString(",")

            prefs[nameKey(profile.id)] = profile.name
            prefs[peerKey(profile.id)] = profile.peer
            prefs[hashesKey(profile.id)] = profile.vkHashes
            prefs[workersKey(profile.id)] = profile.workersPerHash
            prefs[portKey(profile.id)] = profile.listenPort
            prefs[passKey(profile.id)] = secureStore.encrypt(profile.password)
            prefs[trafficKey(profile.id)] = profile.trafficMb
            prefs[groupIdKey(profile.id)] = profile.groupId
            prefs[useGlobalHashesKey(profile.id)] = profile.useGlobalHashes
            prefs[kindKey(profile.id)] = profile.kind
            prefs[rawPortKey(profile.id)] = profile.rawPort
            prefs[directPortKey(profile.id)] = profile.directPort
            if (profile.diagKey.isBlank()) {
                prefs.remove(diagKeyKey(profile.id))
            } else {
                prefs[diagKeyKey(profile.id)] = secureStore.encrypt(profile.diagKey)
            }
        }
    }

    suspend fun saveGroup(group: ProfileGroup) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            val idsRaw = prefs[groupsIdsKey()] ?: ""
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            if (!ids.contains(group.id)) ids.add(group.id)
            prefs[groupsIdsKey()] = ids.joinToString(",")
            prefs[groupNameKey(group.id)] = group.name
        }
    }

    fun bridgeVia(id: String): Flow<String> = dataStore.data.map { it[bridgeKey(id)] ?: "" }

    suspend fun saveBridgeVia(id: String, carrierId: String) = withContext(Dispatchers.IO) {
        dataStore.edit { it[bridgeKey(id)] = carrierId }
    }

    suspend fun deleteProfile(id: String) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            val idsRaw = prefs[idsKey()] ?: ""
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            ids.remove(id)
            prefs[idsKey()] = ids.joinToString(",")
            prefs.remove(nameKey(id))
            prefs.remove(peerKey(id))
            prefs.remove(hashesKey(id))
            prefs.remove(workersKey(id))
            prefs.remove(portKey(id))
            prefs.remove(passKey(id))
            prefs.remove(useGlobalHashesKey(id))
            prefs.remove(trafficKey(id))
            prefs.remove(groupIdKey(id))
            prefs.remove(diagKeyKey(id))
            prefs.remove(rawPortKey(id))
            prefs.remove(directPortKey(id))
        }
    }

    suspend fun findGroupByName(name: String): ProfileGroup? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        return groups.first().find { it.name.equals(trimmed, ignoreCase = true) }
    }

    suspend fun deleteProfilesInGroup(groupId: String) = withContext(Dispatchers.IO) {
        if (groupId.isBlank()) return@withContext
        val toDelete = profiles.first().filter { it.groupId == groupId }
        if (toDelete.isEmpty()) return@withContext
        val currentId = settings.currentProfileId.first()
        toDelete.forEach { deleteProfile(it.id) }
        if (toDelete.any { it.id == currentId }) {
            settings.saveCurrentProfile("", "")
        }
    }

    /** Существующая папка с тем же именем: профили в ней удаляются, затем импортируются новые. */
    suspend fun resolveGroupIdForImport(groupName: String, fromSubscription: Boolean = false): String = withContext(Dispatchers.IO) {
        val trimmed = groupName.trim()
        if (trimmed.isEmpty()) return@withContext ""
        val existing = findGroupByName(trimmed)
        if (existing != null) {
            if (!fromSubscription && isSubscriptionGroup(existing.id)) {
                throw IllegalArgumentException("Папка «$trimmed» — подписка, добавлять профили вручную нельзя")
            }
            deleteProfilesInGroup(existing.id)
            return@withContext existing.id
        }
        val newId = UUID.randomUUID().toString()
        saveGroup(ProfileGroup(newId, trimmed))
        newId
    }

    suspend fun importProfilesToGroup(groupName: String, profiles: List<ConnectionProfile>, fromSubscription: Boolean = false) = withContext(Dispatchers.IO) {
        val groupId = resolveGroupIdForImport(groupName, fromSubscription)
        for (p in profiles) {
            saveProfile(p.copy(id = UUID.randomUUID().toString(), groupId = groupId), fromSubscriptionSync = fromSubscription)
        }
    }

    suspend fun deleteGroup(id: String) = withContext(Dispatchers.IO) {
        subscriptions.first().find { it.groupId == id }?.let { clearSubscriptionMetadata(it.id) }
        deleteProfilesInGroup(id)
        dataStore.edit { prefs ->
            val idsRaw = prefs[groupsIdsKey()] ?: ""
            val ids = idsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            ids.remove(id)
            prefs[groupsIdsKey()] = ids.joinToString(",")
            prefs.remove(groupNameKey(id))
        }
    }

    suspend fun createProfile(name: String, peer: String, vkHashes: String, workers: Int, listenPort: Int, password: String, groupId: String = ""): ConnectionProfile {
        val id = UUID.randomUUID().toString()
        val p = ConnectionProfile(id, name, peer, vkHashes, workers, listenPort, password, 0.0, groupId)
        saveProfile(p)
        return p
    }

    suspend fun getProfileOnce(id: String): ConnectionProfile? {
        val prefs = dataStore.data.first()
        val name = renameBrand(prefs[nameKey(id)] ?: return null)
        val peer = prefs[peerKey(id)] ?: ""
        val hashes = prefs[hashesKey(id)] ?: ""
        val workers = prefs[workersKey(id)] ?: 9
        val port = prefs[portKey(id)] ?: 9000
        val enc = prefs[passKey(id)] ?: ""
        val pass = secureStore.decrypt(enc) ?: ""
        val traffic = prefs[trafficKey(id)] ?: 0.0
        val groupId = prefs[groupIdKey(id)] ?: ""
        val useGlobal = prefs[useGlobalHashesKey(id)] ?: hashes.isBlank()
        val diagKey = secureStore.decrypt(prefs[diagKeyKey(id)] ?: "") ?: ""
        val kind = prefs[kindKey(id)] ?: ConnectionProfile.KIND_RAW
        return ConnectionProfile(id, name, peer, hashes, workers, port, pass, traffic, groupId, useGlobal, diagKey, kind,
            rawPort = prefs[rawPortKey(id)] ?: 0, directPort = prefs[directPortKey(id)] ?: 0)
    }

    suspend fun incrementProfileTraffic(id: String, additionalTrafficMb: Double) = withContext(Dispatchers.IO) {
        if (id.isBlank() || additionalTrafficMb <= 0.0) return@withContext
        dataStore.edit { prefs ->
            val key = trafficKey(id)
            val current = prefs[key] ?: 0.0
            prefs[key] = current + additionalTrafficMb
        }
    }

    suspend fun reorderProfiles(newOrderForSubset: List<String>) = withContext(Dispatchers.IO) {
        dataStore.edit { prefs ->
            val actualIdsRaw = prefs[stringPreferencesKey("profiles_ids")] ?: ""
            val actualIds = actualIdsRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toMutableList()
            
            val subsetIndices = actualIds.mapIndexedNotNull { index, id -> if (newOrderForSubset.contains(id)) index else null }.sorted()
            if (subsetIndices.size == newOrderForSubset.size) {
                for (i in subsetIndices.indices) {
                    actualIds[subsetIndices[i]] = newOrderForSubset[i]
                }
                prefs[stringPreferencesKey("profiles_ids")] = actualIds.joinToString(",")
            } else if (actualIds.isEmpty() || newOrderForSubset.containsAll(actualIds)) {
                prefs[stringPreferencesKey("profiles_ids")] = newOrderForSubset.joinToString(",")
            }
        }
    }

    // Apply profile: save to SettingsStore
    suspend fun applyProfile(context: Context, id: String) {
        val p = getProfileOnce(id) ?: return
        // save to settings
        val finalHashes = if (p.useGlobalHashes) {
            val global = settings.globalVkHashes.first()
            global.ifEmpty { p.vkHashes }
        } else {
            p.vkHashes
        }
        val manualPorts = settings.manualPortsEnabled.first()
        val serverDtlsPort = if (manualPorts) settings.serverDtlsPort.first() else 56000
        val peerWithPort = PeerAddress.ensurePort(p.peer, serverDtlsPort)
        settings.save(peerWithPort, finalHashes, "", p.workersPerHash, "udp", p.listenPort)
        settings.saveConnectionPassword(p.password)
        settings.saveDiagKey(p.diagKey)
        settings.saveCurrentProfile(p.id, p.name)
    }
}
