package com.wdtt.client.lite

import com.wdtt.client.RuDirect
import org.junit.Assert.assertEquals
import org.junit.Test

class RuDirectListTest {
    @Test fun skipsJunkAndBlocked() = assertEquals(
        listOf("avito.ru", "max.ru"),
        RuDirect.parse("# c\nAvito.ru\nwww.youtube.com\nt.me\nmax.ru\nmax.ru\n<html>\n10.0.0.1\n"),
    )
}
