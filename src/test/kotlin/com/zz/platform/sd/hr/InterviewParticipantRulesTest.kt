package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.interviewer.InterviewParticipantRules
import com.zz.platform.sd.hr.recruitment.CalendarSync
import com.zz.platform.sd.core.exception.ZZException
import java.math.BigDecimal
import java.time.LocalDateTime
import kotlin.test.*

class InterviewParticipantRulesTest {
    @Test fun `only future confirmed unfrozen human appointments allow personnel changes`() {
        val now=LocalDateTime.of(2026,10,29,10,0)
        val a=mapOf("mode" to "human","state" to "confirmed","startAt" to now.plusHours(1).toString()+"Z")
        assertTrue(InterviewParticipantRules.mutable(a,now))
        for(change in listOf(mapOf("mode" to "digital"),mapOf("state" to "completed"),mapOf("evaluationFrozenAt" to now.toString()),mapOf("startAt" to now.toString()+"Z")))assertFalse(InterviewParticipantRules.mutable(a+change,now))
    }
    @Test fun `batch selection rejects duplicates empty or excess and transfer requires one`() {
        assertEquals(listOf(3L,7L),InterviewParticipantRules.targets(listOf("7","3"),false))
        for(ids in listOf(emptyList(),listOf("3","3"),(1..21).map{it.toString()}))assertFailsWith<ZZException>{InterviewParticipantRules.targets(ids,false)}
        assertFailsWith<ZZException>{InterviewParticipantRules.targets(listOf("3","7"),true)}
    }
    @Test fun `mean includes zero and rounds only the final average to display precision`() {
        assertEquals(BigDecimal("80"),InterviewParticipantRules.average(listOf(BigDecimal("82"),BigDecimal("78"))))
        assertEquals(BigDecimal("83"),InterviewParticipantRules.average(listOf(BigDecimal("82"),BigDecimal("78"),BigDecimal("90"))))
        assertEquals(BigDecimal("41"),InterviewParticipantRules.average(listOf(BigDecimal.ZERO,BigDecimal("82"))))
        assertEquals(BigDecimal("83"),InterviewParticipantRules.average(listOf(BigDecimal("82"),BigDecimal("83"))))
        assertFailsWith<ZZException>{InterviewParticipantRules.average(listOf(null,BigDecimal.TEN))}
        assertFailsWith<ZZException>{InterviewParticipantRules.average(listOf(BigDecimal("101")))}
    }
    @Test fun `shared calendar keeps all and only supplied members without duplicate attendees`() {
        val a=mapOf("startAt" to "2026-11-01T02:00:00Z","endAt" to "2026-11-01T03:00:00Z","roundNo" to 1,"snapshot" to mapOf("job" to mapOf("title" to "合成岗位"),"profile" to mapOf("name" to "合成候选人")))
        val body=CalendarSync.body(mapOf("id" to "1","externalId" to "same-event"),a,listOf("new-interviewer","other-interviewer","other-interviewer"),"https://example.test/task","")
        val schedule=body["schedule"] as Map<*,*>
        assertEquals("same-event",schedule["schedule_id"])
        assertEquals(listOf(mapOf("userid" to "new-interviewer"),mapOf("userid" to "other-interviewer")),schedule["attendees"])
        val live=CalendarSync.body(mapOf("id" to "2"),a+mapOf("meetingProvider" to "livekit","meetingUrl" to "https://candidate.invalid/only-candidate"),listOf("employee"),"https://employee.invalid/my-interview/tasks","")
        assertFalse((live["schedule"] as Map<*,*>)["description"].toString().contains("candidate.invalid"))
        assertFailsWith<ZZException>{CalendarSync.body(mapOf("id" to "1"),a,listOf("@all"),"","")}
    }
}
