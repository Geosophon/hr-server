package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.interviewer.*
import java.time.LocalDate
import kotlin.test.*

class AvailabilityDiagnosticsTest {
    private val week=LocalDate.of(2026,10,19)
    private val start=ScheduleMath.midnight(week).plusHours(10)
    private val appointment=ScheduleMath.Interval(start,start.plusMinutes(30))
    @Test fun `time conflicts identify candidate and interviewer separately in Beijing time`() {
        for((kind,expected) in listOf("candidate" to "候选人","employee" to "面试官“合成面试官”")){
            val message=AvailabilityDiagnostics.reasons(listOf(appointment),listOf(AvailabilityDiagnostics.Busy(appointment,kind)),"合成面试官",3,emptyMap()).single()
            assertContains(message,expected);assertContains(message,"2026-10-19 10:00—2026-10-19 10:30")
            assertContains(message,"时间冲突");assertContains(message,"北京时间");assertFalse(message.contains("缓冲"))
            assertFalse(message.contains("每周上限"))
            if(kind=="employee")assertFalse(message.contains("候选人"))else assertFalse(message.contains("合成面试官"))
        }
    }
    @Test fun `adjacent times and positive gaps are allowed while any actual overlap is refused`() {
        val busy=listOf(AvailabilityDiagnostics.Busy(appointment,"employee"))
        for(minutes in listOf(30L,35L,40L))assertTrue(AvailabilityDiagnostics.reasons(listOf(ScheduleMath.Interval(start.plusMinutes(minutes),start.plusHours(1))),busy,"合成人员",3,emptyMap()).isEmpty())
        assertTrue(AvailabilityDiagnostics.reasons(listOf(ScheduleMath.Interval(start.minusMinutes(30),start)),busy,"合成人员",3,emptyMap()).isEmpty())
        assertTrue(AvailabilityDiagnostics.reasons(listOf(ScheduleMath.Interval(start.plusMinutes(29),start.plusHours(1))),busy,"合成人员",3,emptyMap()).isNotEmpty())
    }
    @Test fun `quota reports the exact week current count and limit without claiming a time conflict`() {
        val message=AvailabilityDiagnostics.reasons(listOf(appointment),emptyList(),"合成面试官",3,mapOf(week to 4)).single()
        assertContains(message,"2026-10-19 至 2026-10-25");assertContains(message,"已安排4次，每周上限3次")
        assertFalse(message.contains("时间冲突"))
    }
    @Test fun `both blocking causes are reported and repeated weekly reasons are deduplicated`() {
        val reasons=AvailabilityDiagnostics.reasons(listOf(appointment,appointment.copy(start=start.plusMinutes(5))),listOf(AvailabilityDiagnostics.Busy(appointment,"candidate"),AvailabilityDiagnostics.Busy(appointment,"employee")),"合成人员",3,mapOf(week to 3))
        assertTrue(reasons.any{it.contains("候选人")});assertTrue(reasons.any{it.contains("面试官")&&it.contains("时间冲突")})
        assertEquals(1,reasons.count{it.contains("每周上限")})
    }
    @Test fun `an exclusive end at Monday midnight does not consume the next week`() {
        val monday=ScheduleMath.midnight(week.plusWeeks(1))
        val slot=ScheduleMath.Interval(monday.minusMinutes(30),monday)
        assertTrue(AvailabilityDiagnostics.reasons(listOf(slot),emptyList(),"合成人员",3,mapOf(week.plusWeeks(1) to 3)).isEmpty())
        assertTrue(AvailabilityDiagnostics.reasons(listOf(slot.copy(end=monday.plusMinutes(1))),emptyList(),"合成人员",3,mapOf(week.plusWeeks(1) to 3)).isNotEmpty())
    }
}
