package com.wdtt.client.lite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.TimeZone

class UptimeLogTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private val h = 60 * 60_000L
    private val day = 24 * h

    @Test fun stateFromFacts() {
        assertEquals(Uptime.Off, Uptime.of(false, false, false, false, false, true))
        assertEquals(Uptime.Down, Uptime.of(false, true, false, false, false, false))
        assertEquals(Uptime.Down, Uptime.of(true, false, false, false, false, false))
        assertEquals(Uptime.Paused, Uptime.of(true, false, false, true, false, false))
        assertEquals(Uptime.Lists, Uptime.of(true, false, false, false, true, true))
        assertEquals(Uptime.Works, Uptime.of(true, false, false, false, true, false))
    }

    @Test fun daysSplitAtMidnightAndCountDrops() {
        val d = 100 * day
        val marks = listOf(
            UptimeMark(d + 21 * h, Uptime.Down), // первое подключение — не обрыв
            UptimeMark(d + 22 * h, Uptime.Works),
            UptimeMark(d + 23 * h, Uptime.Down), // смена мощности — не обрыв
            UptimeMark(d + 23 * h + 5_000, Uptime.Works),
            UptimeMark(d + day + 1 * h, Uptime.Down),
            UptimeMark(d + day + 2 * h, Uptime.Lists),
            UptimeMark(d + day + 3 * h, Uptime.Off),
        )
        val days = UptimeMarks.days(marks, d + day + 10 * h, utc)
        assertEquals(2, days.size)
        assertEquals(1 * h, days[0].ms(Uptime.Works))
        assertEquals(1 * h, days[0].ms(Uptime.Lists))
        assertEquals(1, days[0].drops)
        assertEquals(2 * h - 5_000, days[1].ms(Uptime.Works))
        assertEquals(0, days[1].drops)
    }

    @Test fun openStateLastsToNow() {
        val d = 100 * day
        assertEquals(3 * h, UptimeMarks.days(listOf(UptimeMark(d + h, Uptime.Works)), d + 4 * h, utc)[0].ms(Uptime.Works))
    }

    @Test fun repeatedStateIsNotWrittenAndClockBackDropsTheFuture() {
        val one = UptimeMarks.add(emptyList(), Uptime.Works, 1000)
        assertEquals(one, UptimeMarks.add(one, Uptime.Works, 2000))
        assertEquals(emptyList<UptimeMark>(), UptimeMarks.add(emptyList(), Uptime.Off, 1000))
        assertEquals(listOf(UptimeMark(500, Uptime.Down)), UptimeMarks.add(one, Uptime.Down, 500))
    }

    @Test fun brokenLineLosesOneMark() {
        val marks = listOf(UptimeMark(1, Uptime.Works), UptimeMark(5, Uptime.Off))
        assertEquals(marks, UptimeMarks.read("1 u\n3\nzz q\n5 x\n7"))
    }

    @Test fun pruneKeepsTheStateThatWentOn() {
        val now = 100 * day
        val out = UptimeMarks.prune(listOf(UptimeMark(1, Uptime.Works), UptimeMark(now - h, Uptime.Off)), now)
        assertEquals(listOf(UptimeMark(now - 31 * day, Uptime.Works), UptimeMark(now - h, Uptime.Off)), out)
    }

    @Test fun speedFromCountersSurvivesARestart() {
        LinkHistory.clear()
        LinkHistory.onStats(100_000, 10.0, 1.0, 40) { -90 }
        LinkHistory.onStats(105_000, 11.0, 1.0, 40) { -90 } // чаще 10 с — пропуск
        LinkHistory.onStats(110_000, 20.0, 1.0, 40) { -90 }
        LinkHistory.onStats(120_000, 5.0, 0.0, 0) { null } // новый запуск клиента
        LinkHistory.onStats(400_000, 50.0, 1.0, 40) { null } // после перерыва скорость неизвестна
        val s = LinkHistory.samples.value
        assertEquals(2, s.size)
        assertEquals(8.39f, s[0].downMbit, 0.01f)
        assertEquals(4.19f, s[1].downMbit, 0.01f)
        assertNull(s[1].pingMs)
        LinkHistory.clear()
    }
}
