package com.wdtt.client.lite

import com.wdtt.client.WhitelistProbe
import com.wdtt.client.WhitelistProbe.Status
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 2.2.64: одна сорвавшаяся проверка не делает значок серым (qWDTT-Client issue #2). */
class WhitelistSettleTest {
    private fun settle(cur: Status, raw: Status, wl: Boolean = false, unk: Boolean = false) =
        WhitelistProbe.settle(cur, raw, pendingWhitelist = wl, pendingUnknown = unk)

    @Test
    fun singleFailureKeepsKnownState() {
        assertNull(settle(Status.OPEN, Status.UNKNOWN))
        assertNull(settle(Status.WHITELIST, Status.UNKNOWN))
        assertEquals(Status.UNKNOWN, settle(Status.OPEN, Status.UNKNOWN, unk = true))
    }

    @Test
    fun unknownStaysUnknownAndOpenIsImmediate() {
        assertEquals(Status.UNKNOWN, settle(Status.UNKNOWN, Status.UNKNOWN))
        assertEquals(Status.OPEN, settle(Status.WHITELIST, Status.OPEN))
    }

    @Test
    fun whitelistNeedsConfirmation() {
        assertNull(settle(Status.OPEN, Status.WHITELIST))
        assertEquals(Status.WHITELIST, settle(Status.OPEN, Status.WHITELIST, wl = true))
    }
}
