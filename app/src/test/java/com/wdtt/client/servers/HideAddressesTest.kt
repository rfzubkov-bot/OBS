package com.wdtt.client.servers

import org.junit.Assert.assertEquals
import org.junit.Test

class HideAddressesTest {
    @Test fun sameAddressSameLabelLocalAndTimeStay() {
        val hide = HideAddresses(listOf("vpn.example.com", "203.0.113.7"))
        assertEquals("12:34:56 <ip1>:22 <host1> 10.0.0.2", hide.apply("12:34:56 203.0.113.7:22 VPN.example.com 10.0.0.2"))
        assertEquals("<ip1> <ip2> <host2> <ip3>.", hide.apply("203.0.113.7 198.51.100.4 me.duckdns.org 2a01:4f8::1."))
        assertEquals("OBS 2.2.26 · 0.0.0.0", hide.apply("OBS 2.2.26 · 0.0.0.0"))
    }
}
