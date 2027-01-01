package com.wdtt.client.lite

import com.wdtt.client.ConnectionProfile
import com.wdtt.client.mergeSubscription
import org.junit.Assert.assertEquals
import org.junit.Test

class KeyNameTest {
    private val link = "vless://11111111-2222-3333-4444-555555555555@example.com:443?security=tls"

    @Test
    fun nameWithSpacesIsKept() = assertEquals(
        "🇳🇱 Обход белых списков (торренты)",
        ForeignLinks.parseLine("$link#🇳🇱 Обход белых списков (торренты)")?.name,
    )

    @Test
    fun keyInsideSentenceStillEndsAtSpace() =
        assertEquals("NL", ForeignLinks.parseLine("Ваш ключ: $link#NL удачи")?.name)

    @Test
    fun renamedKeyKeepsItsId() {
        fun key(id: String, name: String) = ConnectionProfile(
            id = id, name = name, peer = "example.com:443", vkHashes = "", password = "$link#$name",
            workersPerHash = 1, listenPort = 9000, kind = ConnectionProfile.KIND_PROXY,
        )
        val merge = mergeSubscription(listOf(key("old", "🇳🇱")), listOf(key("new", "🇳🇱 Торренты")), "g")
        assertEquals("old", merge.save.single().id)
        assertEquals(emptyList<String>(), merge.removed)
    }
}
