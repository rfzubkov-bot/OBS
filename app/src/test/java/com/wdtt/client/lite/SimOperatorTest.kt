package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SimOperatorTest {
    @Test fun byName() {
        assertEquals("mts", SimOperator.fromSim("MTS RUS", "25001")?.id)
        assertEquals("beeline", SimOperator.fromSim("Beeline", "")?.id)
        assertEquals("megafon", SimOperator.fromSim("Yota", "25011")?.id)
        assertEquals("tele2", SimOperator.fromSim("Tele2", "25020")?.id)
    }

    @Test fun nameBeatsCodeForVirtualOperators() {
        // СберМобайл работает в сети Т2 и может отдавать её код.
        assertEquals("sbermobile", SimOperator.fromSim("SberMobile", "25020")?.id)
    }

    @Test fun byCode() {
        assertEquals("mts", SimOperator.fromSim("", "25001")?.id)
        assertEquals("megafon", SimOperator.fromSim("", "25002")?.id)
        assertEquals("beeline", SimOperator.fromSim("", "25099")?.id)
        assertEquals("tele2", SimOperator.fromSim("", "25020")?.id)
    }

    @Test fun unknown() {
        assertNull(SimOperator.fromSim("Vodafone", "26202"))
        assertNull(SimOperator.fromSim("", ""))
    }

    @Test fun operatorDnsGoesAfterNetworkDns() {
        val op = SimOperator.fromSim("MTS", "25001")
        val out = SimOperator.withOperatorDns(listOf("10.0.0.1", "212.188.4.10"), op)
        assertEquals("10.0.0.1", out[0])
        assertEquals("212.188.4.10", out[1])
        assertEquals(out.distinct(), out)
        assertEquals(listOf("1.1.1.1"), SimOperator.withOperatorDns(listOf("1.1.1.1"), null))
    }
}
