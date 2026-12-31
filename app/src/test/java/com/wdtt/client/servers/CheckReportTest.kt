package com.wdtt.client.servers

import com.wdtt.client.StreamInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckReportTest {
    private val base = "OBS_CHECK|arch|x86_64\nOBS_CHECK|os|Debian\nOBS_CHECK|systemd|yes\nOBS_CHECK|tun|yes\nOBS_CHECK|installed|no\n"

    @Test fun report() {
        assertTrue(SshDeployer.checkReport(base + "OBS_CHECK|done|1\n").ok)
        val busy = SshDeployer.checkReport(base + "OBS_CHECK|busy|57000/udp — xray\nOBS_CHECK|done|1\n")
        assertFalse(busy.ok)
        assertTrue("57000/udp" in busy.message)
        assertFalse(SshDeployer.checkReport("error: timeout").ok)
    }

    @Test fun splitCounter() {
        assertEquals(4, StreamInfo.parse("[СТАТИСТИКА] | TCP: 2 | UDP: 2 | Дробление: 4").split)
        assertEquals(null, StreamInfo.parse("[СТАТИСТИКА] | TCP: 2 | UDP: 2").split)
    }
}
