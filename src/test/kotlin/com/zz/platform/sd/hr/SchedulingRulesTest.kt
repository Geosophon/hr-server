package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.interviewer.*
import java.time.LocalDateTime
import kotlin.test.*

class SchedulingRulesTest {
    @Test fun `task visibility hides inactive assignments and expired invitations by default`() {
        for(value in listOf(null,false,0))assertEquals("task.state not in ('cancelled','replaced') and task.phase not in ('transferred','transfer_declined','addition_declined','expired')",InterviewerTasks.visibility(value))
        for(value in listOf(true,1))assertNull(InterviewerTasks.visibility(value))
        for(value in listOf("true","false","1",2,-1,emptyList<Any>(),mapOf("enabled" to true)))assertFails{InterviewerTasks.visibility(value)}
    }
    private val from=LocalDateTime.parse("2020-10-20T01:00:00")
    @Test fun `candidate resend preserves staff consent and is limited by the last accepted slot end`() {
        val proposal=mapOf("mode" to "human","state" to "awaiting_candidate","staffConfirmedAt" to from.minusHours(2),"candidateConfirmedAt" to null,"expiresAt" to (from.toString()+"Z"))
        fun slot(end:LocalDateTime,state:String="accepted")=mapOf<String,Any?>("staffState" to state,"endAt" to (end.toString()+"Z"))
        val choices=listOf(slot(from.minusHours(1)),slot(from.plusHours(2)),slot(from.plusDays(5),"rejected"),slot(from.plusDays(6),"offered"))
        assertTrue(SchedulingRules.canResendCandidateConfirmation(proposal,choices,from))
        assertTrue(SchedulingRules.canResendCandidateConfirmation(proposal+("state" to "expired"),choices,from))
        assertEquals(from.plusHours(2),SchedulingRules.candidateResendExpires(from,choices))
        assertEquals(from.plusHours(24),SchedulingRules.candidateResendExpires(from,listOf(slot(from.plusDays(3)))))
        for(change in listOf(mapOf("mode" to "digital"),mapOf("state" to "awaiting_interviewer"),mapOf("state" to "cancelled"),mapOf("state" to "booked"),mapOf("staffConfirmedAt" to null),mapOf("candidateConfirmedAt" to from),mapOf("expiresAt" to (from.plusSeconds(1).toString()+"Z"))))assertFalse(SchedulingRules.canResendCandidateConfirmation(proposal+change,choices,from))
        for(ended in listOf(emptyList(),listOf(slot(from)),listOf(slot(from.minusSeconds(1))),listOf(slot(from.plusHours(1),"offered")))){
            assertFalse(SchedulingRules.canResendCandidateConfirmation(proposal,ended,from))
            assertFails{SchedulingRules.candidateResendExpires(from,ended)}
        }
    }
    @Test fun `confirmation deadline may be chosen and digital deadlines precede the first slot`() {
        val chosen=from.plusDays(3)
        assertEquals(chosen,SchedulingRules.expires(from,chosen.toString()+"Z"))
        assertEquals(from.plusHours(2),SchedulingRules.expires(from,null,from.plusHours(2)))
        assertFails{SchedulingRules.expires(from,from.toString()+"Z")}
        assertFails{SchedulingRules.expires(from,from.minusMinutes(1).toString()+"Z")}
        assertFails{SchedulingRules.expires(from,chosen.toString()+"Z",from.plusDays(2))}
    }
    @Test fun `confirmation timeout identifies the waiting party at the exact deadline`() {
        fun task(state:String,deadline:LocalDateTime=from,staff:Boolean=false)=mapOf("state" to state,"expiresAt" to deadline.toString()+"Z","staffConfirmedAt" to if(staff)from.minusHours(1)else null)
        assertEquals("awaiting_candidate",InterviewerTasks.proposalPhase(task("awaiting_candidate",from.plusSeconds(1)),from))
        assertEquals("candidate_confirmation_timeout",InterviewerTasks.proposalPhase(task("awaiting_candidate"),from))
        assertEquals("interviewer_confirmation_timeout",InterviewerTasks.proposalPhase(task("awaiting_interviewer"),from))
        assertEquals("candidate_confirmation_timeout",InterviewerTasks.proposalPhase(task("expired",staff=true),from))
        assertEquals("interviewer_confirmation_timeout",InterviewerTasks.proposalPhase(task("expired"),from))
        for(state in listOf("cancelled","booked","declined"))assertEquals(state,InterviewerTasks.proposalPhase(task(state),from))
    }
    @Test fun `historical ranges are accepted and invalid spans are rejected`() {
        SchedulingRules.range(from,from.plusDays(1))
        SchedulingRules.range(from,from.plusDays(30))
        assertFails{SchedulingRules.range(from,from)}
        assertFails{SchedulingRules.range(from,from.minusMinutes(1))}
        assertFails{SchedulingRules.range(from,from.plusDays(30).plusMinutes(1))}
        assertEquals(from.plusHours(24),SchedulingRules.expires(from))
    }
    @Test fun `duration defaults to thirty and supports positive whole minute durations`() {
        assertEquals(30,SchedulingRules.duration(null))
        for(value in listOf(1,15,30,45,60))assertEquals(value,SchedulingRules.duration(value))
        for(value in listOf(0,-1,1.5,43201,"invalid"))assertFails{SchedulingRules.duration(value)}
        assertEquals(from.plusMinutes(30),ScheduleMath.interview(from,null).end)
    }
    @Test fun `manual slots preserve past times and default durations and reject duplicates and overlaps`() {
        fun slot(minutes:Long,duration:Int?=null)=mapOf("startAt" to (from.plusMinutes(minutes).toString()+"Z"))+ (duration?.let{mapOf("durationMinutes" to it)}?:emptyMap())
        val result=SchedulingRules.manualSlots(listOf(slot(60),slot(0)),45)
        assertEquals(listOf(ScheduleMath.Interval(from,from.plusMinutes(45)),ScheduleMath.Interval(from.plusMinutes(60),from.plusMinutes(105))),result)
        assertEquals(2,SchedulingRules.manualSlots(listOf(slot(0),slot(30)),30).size)
        for(rows in listOf(emptyList(),listOf(slot(0),slot(0)),listOf(slot(0),slot(15)),List(13){slot(it*60L)},listOf(slot(0,0))))assertFails{SchedulingRules.manualSlots(rows,30)}
        assertFails{SchedulingRules.manualSlots(listOf(mapOf("startAt" to from.plusSeconds(1).toString()+"Z")),30)}
    }
    @Test fun `matching excludes ranges shorter than the requested duration`() {
        val start=ScheduleMath.midnight(java.time.LocalDate.of(2020,10,20))
        val windows=listOf(mapOf<String,Any?>("weekday" to 2,"start" to "09:00","end" to "09:45"))
        assertEquals(1,ScheduleMath.freeRanges(windows,emptyList(),start,start.plusDays(1),emptyList(),3,emptyMap(),45).size)
        assertTrue(ScheduleMath.freeRanges(windows,emptyList(),start,start.plusDays(1),emptyList(),3,emptyMap(),60).isEmpty())
        assertEquals(1,ScheduleMath.freeRanges(windows,emptyList(),start.plusHours(9).plusMinutes(30),start.plusDays(1),emptyList(),3,emptyMap(),15).size)
    }
    @Test fun `empty matching may fall back to a historical range but never to a future or invalid range`() {
        val now=from.plusDays(1)
        assertEquals(ScheduleMath.Interval(from,from.plusHours(1)),SchedulingRules.historicalRange(from,from.plusHours(1),60,now))
        assertNotNull(SchedulingRules.historicalRange(from,now,30,now))
        assertNull(SchedulingRules.historicalRange(from,now.plusMinutes(1),30,now))
        assertNull(SchedulingRules.historicalRange(now.plusDays(1),now.plusDays(1).plusHours(1),30,now))
        assertFails{SchedulingRules.historicalRange(from,from,30,now)}
        assertFails{SchedulingRules.historicalRange(from,from.plusMinutes(29),30,now)}
        assertFails{SchedulingRules.historicalRange(from,from.plusDays(31),30,from.plusDays(32))}
        assertEquals(ScheduleMath.Interval(from.plusMinutes(1),from.plusHours(1)),SchedulingRules.historicalRange(from.plusSeconds(1),from.plusHours(1).plusSeconds(59),30,now))
    }
}
