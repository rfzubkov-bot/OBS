package com.wdtt.client.servers

import com.jcraft.jsch.HostKeyRepository
import org.junit.Assert.assertEquals
import org.junit.Test

class HostKeysTest {
    @Test fun firstKeyIsTrustedChangedKeyIsRejectedUntilForgotten() {
        val store = mutableMapOf<String, String>()
        val keys = HostKeys({ store[it] }, { host, v -> if (v == null) store.remove(host) else store[host] = v })
        assertEquals(HostKeyRepository.OK, keys.check("h", byteArrayOf(1)))
        assertEquals(HostKeyRepository.OK, keys.check("h", byteArrayOf(1)))
        assertEquals(HostKeyRepository.CHANGED, keys.check("h", byteArrayOf(2)))
        keys.forget("h")
        assertEquals(HostKeyRepository.OK, keys.check("h", byteArrayOf(2)))
    }
}
