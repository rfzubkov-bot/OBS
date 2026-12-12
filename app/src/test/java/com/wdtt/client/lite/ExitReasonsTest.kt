package com.wdtt.client.lite

import org.junit.Assert.assertTrue
import org.junit.Test

class ExitReasonsTest {
    @Test fun describesKnownReasons() {
        assertTrue(ExitReasons.describe(3, false, null).startsWith("нехватка памяти"))
        assertTrue(ExitReasons.describe(14, false, null).contains("заморожено"))
        assertTrue(ExitReasons.describe(16, true, null).contains("на переднем плане"))
        assertTrue(ExitReasons.describe(13, false, "freezer").endsWith("— freezer"))
        assertTrue(ExitReasons.describe(99, false, "").contains("код 99"))
    }
}
