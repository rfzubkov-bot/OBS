package com.wdtt.client.lite

import com.wdtt.client.ConnectionProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Base64

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForeignLinksTest {

    private fun blob(raw: String): String {
        val key = "rtptun_secure_shield_key_2026".toByteArray()
        val b = raw.toByteArray()
        return Base64.getEncoder().encodeToString(ByteArray(b.size) { i -> (b[i].toInt() xor key[i % key.size].toInt()).toByte() })
    }

    @Test
    fun wdttPlusConnectLink() {
        val p = ForeignLinks.parseLine("wdtt://connect?v=1&host=vpn.example.org&dtls=56000&wg=56001&local=9000&password=s%40cret&hashes=h1%2Ch2&name=%D0%94%D0%BE%D0%BC")!!
        assertEquals("vpn.example.org:56000", p.peer)
        assertEquals("s@cret", p.password)
        assertEquals("h1,h2", p.vkHashes)
        assertEquals("Дом", p.name)
        assertEquals(ConnectionProfile.KIND_OBS, p.kind)
    }

    @Test
    fun classicLinkInsideText() {
        val p = ForeignLinks.parseLine("Ваш ключ: wdtt://203.0.113.7:56000:56001:9000:pass1:hashA,hashB.")!!
        assertEquals("203.0.113.7:56000", p.peer)
        assertEquals("pass1", p.password)
        assertEquals("hashA,hashB", p.vkHashes)
    }

    @Test
    fun rtptunConfigLink() {
        val p = ForeignLinks.parseLine("rtptun://config?name=Srv&peer=1.2.3.4%3A57000&hashes=https%3A%2F%2Fvk.com%2Fcall%2Fjoin%2Fabc&workers=18&port=9000&pass=pw")!!
        assertEquals("1.2.3.4:57000", p.peer)
        assertEquals("pw", p.password)
        assertEquals("abc", p.vkHashes)
        assertEquals("Srv", p.name)
    }

    @Test
    fun ptvbColonWithFragmentName() {
        val p = ForeignLinks.parseLine("ptvb://5.6.7.8:56000:56001:9000:pw:h1#%D0%9C%D0%B0%D0%BC%D0%B0")!!
        assertEquals("5.6.7.8:56000", p.peer)
        assertEquals("Мама", p.name)
    }

    @Test
    fun rtptunProtectedKey() {
        val p = ForeignLinks.parseLine(blob("9.9.9.9|56000|secret|h1,h2|Германия|DE|18|0"))!!
        assertEquals("9.9.9.9:56000", p.peer)
        assertEquals("secret", p.password)
        assertEquals("h1,h2", p.vkHashes)
        assertEquals("Германия", p.name)
    }

    @Test
    fun base64Subscription() {
        val text = "wdtt://1.1.1.1:56000:56001:9000:a:h1\n" + blob("2.2.2.2|56000|b|h2|Two|XX|9|0") + "\nrtptun://config?peer=3.3.3.3&pass=c&hashes=h3"
        val list = ForeignLinks.parseAll(Base64.getEncoder().encodeToString(text.toByteArray()))
        assertEquals(listOf("1.1.1.1:56000", "2.2.2.2:56000", "3.3.3.3:56000"), list.map { it.peer })
    }

    @Test
    fun randomTextIsNotAKey() {
        assertNull(ForeignLinks.parseLine("привет"))
        assertNull(ForeignLinks.parseLine("SGVsbG8gd29ybGQgdGhpcyBpcyBub3QgYSBrZXk="))
        assertEquals(0, ForeignLinks.parseAll("just some words").size)
    }
}
