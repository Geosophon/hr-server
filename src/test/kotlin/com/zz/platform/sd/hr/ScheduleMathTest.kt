package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.interviewer.ScheduleMath
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.test.*

class ScheduleMathTest {
    private val monday=LocalDate.of(2026,10,12)
    private val from=ScheduleMath.midnight(monday)
    private val window=mapOf<String,Any?>("weekday" to 1,"start" to "09:00","end" to "12:00")
    @Test fun `date exceptions and weekly quota filter actual availability without limiting choices to quota`() {
        val all=ScheduleMath.freeRanges(listOf(window),emptyList(),from,from.plusDays(1),emptyList(),3,emptyMap())
        assertEquals(listOf(ScheduleMath.Interval(from.plusHours(9),from.plusHours(12))),all)
        assertTrue(ScheduleMath.freeRanges(listOf(window),emptyList(),from,from.plusDays(1),emptyList(),3,mapOf(monday to 3)).isEmpty())
        val exception=mapOf<String,Any?>("date" to monday.toString(),"start" to "10:00","end" to "11:00","available" to false)
        val busy=ScheduleMath.Interval(from.plusHours(9),from.plusHours(9).plusMinutes(30)) // 09:00–09:30 Beijing
        val filtered=ScheduleMath.freeRanges(listOf(window),listOf(exception),from,from.plusDays(1),listOf(busy),3,emptyMap())
        assertTrue(filtered.none{ScheduleMath.overlap(it,ScheduleMath.Interval(from.plusHours(10),from.plusHours(11)))})
        assertEquals(from.plusHours(9).plusMinutes(30),filtered.first().start)
        val remaining=ScheduleMath.freeRanges(listOf(window),emptyList(),from,from.plusDays(1),listOf(busy),3,emptyMap())
        assertEquals(from.plusHours(9).plusMinutes(30),remaining.first().start)
    }
    @Test fun `natural week begins Monday in Beijing including UTC Sunday evening`() {
        assertEquals(monday,ScheduleMath.week(LocalDateTime.parse("2026-10-11T16:00:00")))
        assertEquals(monday.minusDays(7),ScheduleMath.week(LocalDateTime.parse("2026-10-11T15:59:59")))
    }
    @Test fun `adjacent midnight windows can form one valid interview`() {
        val windows=listOf(mapOf<String,Any?>("weekday" to 1,"start" to "23:00","end" to "24:00"),mapOf<String,Any?>("weekday" to 2,"start" to "00:00","end" to "01:00"))
        val slots=ScheduleMath.freeRanges(windows,emptyList(),from,from.plusDays(2),emptyList(),3,emptyMap())
        assertTrue(slots.any{ScheduleMath.localDate(it.start)!=ScheduleMath.localDate(it.end)})
        assertEquals(1,slots.size)
    }
    @Test fun `busy intervals split ranges at actual boundaries and selections stay contained`() {
        val busy=ScheduleMath.Interval(from.plusHours(10),from.plusHours(11))
        val free=ScheduleMath.freeRanges(listOf(window),emptyList(),from,from.plusDays(1),listOf(busy),3,emptyMap())
        assertEquals(listOf(ScheduleMath.Interval(from.plusHours(9),from.plusHours(10)),ScheduleMath.Interval(from.plusHours(11),from.plusHours(12))),free)
        assertTrue(ScheduleMath.contains(free,ScheduleMath.interview(from.plusHours(9).plusMinutes(7),35)))
        assertFalse(ScheduleMath.contains(free,ScheduleMath.interview(from.plusHours(9).plusMinutes(45),30)))
        assertFalse(ScheduleMath.contains(free,ScheduleMath.interview(from.plusHours(11).plusMinutes(31),30)))
        for(duration in listOf(0,-1,30.5,"1e2"))assertFails{ScheduleMath.interview(from.plusHours(9),duration)}
        assertEquals(from.plusHours(10),ScheduleMath.interview(from.plusHours(9),60).end)
        assertFails{ScheduleMath.interview(from.plusHours(9).plusSeconds(1),30)}
    }
    @Test fun `saturated natural weeks and subminute boundaries do not create fake availability`() {
        val sunday=monday.minusDays(1);val lower=ScheduleMath.midnight(sunday)
        val windows=listOf(mapOf<String,Any?>("weekday" to 7,"start" to "23:00","end" to "24:00"),mapOf<String,Any?>("weekday" to 1,"start" to "00:00","end" to "02:00"))
        assertEquals(listOf(ScheduleMath.Interval(lower.plusHours(23),from)),ScheduleMath.freeRanges(windows,emptyList(),lower,from.plusHours(2),emptyList(),3,mapOf(monday to 3)))
        val ranges=ScheduleMath.freeRanges(listOf(window),emptyList(),from.plusHours(9).plusMinutes(7).plusSeconds(1),from.plusHours(12),emptyList(),3,emptyMap())
        assertEquals(from.plusHours(9).plusMinutes(8),ranges.single().start)
    }
}
