package com.wdtt.client.lite

import com.wdtt.client.ConnectionProfile
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RawPortLinkTest {

    @Test
    fun rawAndDirectFromLink() {
        val p = parseQrConfig("qwdtt://config?name=A&peer=vpn.example.org%3A57000&hashes=h&workers=9&port=9000&pass=p&raw=57003&direct=57002&type=obs")!!
        assertEquals(57003, p.rawPort)
        assertEquals(57002, p.directPort)
        assertEquals(ConnectionProfile.KIND_OBS, p.kind)
    }

    @Test
    fun noPortsInLink() {
        val p = parseQrConfig("qwdtt://config?name=A&peer=vpn.example.org%3A56000&hashes=h&pass=p&raw=abc")!!
        assertEquals(0, p.rawPort)
        assertEquals(0, p.directPort)
    }

    @Test
    fun linkPortRange() {
        assertEquals(0, ConnectionProfile.linkPort(null))
        assertEquals(0, ConnectionProfile.linkPort("0"))
        assertEquals(0, ConnectionProfile.linkPort("70000"))
        assertEquals(56003, ConnectionProfile.linkPort(" 56003 "))
    }
}
