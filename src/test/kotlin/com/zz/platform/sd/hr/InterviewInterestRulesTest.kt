package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.*
import kotlin.test.*

class InterviewInterestRulesTest {
    @Test fun `only a schedulable stage without a live arrangement or offer can show shortcut`() {
        for(state in InterviewFlow.waiting){
            val app=mapOf("state" to state,"archived" to false,"currentRoundNo" to 2)
            assertTrue(InterviewInterestRules.canSchedule(app,false,false),state)
            assertFalse(InterviewInterestRules.canSchedule(app,true,false),state)
            assertFalse(InterviewInterestRules.canSchedule(app,false,true),state)
            assertFalse(InterviewInterestRules.canSchedule(app+("archived" to true),false,false),state)
        }
        for(state in listOf("screening_pending","screening_manual","interview_confirming","interview_scheduled","interview_active","interview_evaluation","first_review","decision_pending","offer_pending","offer_sent","hired","closed","withdrawn","not_hired")){
            assertFalse(InterviewInterestRules.canSchedule(mapOf("state" to state),false,false),state)
        }
        assertEquals(3,InterviewFlow.nextRound(mapOf("state" to "interview_passed","currentRoundNo" to 2)))
        assertEquals(3,InterviewFlow.nextRound(mapOf("state" to "waiting_interview","currentRoundNo" to 3)))
    }
    @Test fun `screening pass becomes invalid at reset even before a new decision exists`() {
        fun event(id:Long,type:String,decision:String?=null)=mapOf("id" to id.toString(),"eventType" to type,"payload" to mapOf("decision" to decision))
        val pass=event(100,"human_screen","pass")
        assertNull(InterviewInterestRules.cycle(emptyList()))
        assertNull(InterviewInterestRules.cycle(listOf(event(100,"ai_screen","pass"))))
        assertEquals("100",InterviewInterestRules.cycle(listOf(pass,event(150,"screen_score_adjusted"))))
        for(reset in InterviewInterestRules.resetEvents){
            val events=listOf(pass,event(200,reset))
            assertNull(InterviewInterestRules.cycle(events),reset)
            assertEquals("300",InterviewInterestRules.cycle((events+event(300,"human_screen","pass")).reversed()),reset)
        }
        assertNull(InterviewInterestRules.cycle(listOf(pass,event(200,"human_screen","reject"))))
    }
    @Test fun `pool access ends at screening reset or application end and archived records never qualify`() {
        assertTrue(InterviewInterestRules.poolState("waiting_interview",false))
        assertTrue(InterviewInterestRules.poolState("interview_scheduled",false))
        for(state in InterviewInterestRules.excludedPoolStates)assertFalse(InterviewInterestRules.poolState(state,false),state)
        assertFalse(InterviewInterestRules.poolState("waiting_interview",true))
        assertFalse(InterviewInterestRules.poolState(null,false))
    }
    @Test fun `decision pending accepts wishes only for reserve conclusions`() {
        assertTrue(InterviewInterestRules.poolState("decision_pending",false))
        assertFalse(InterviewInterestRules.canExpress(mapOf("state" to "decision_pending")))
        val reserved=mapOf("state" to "decision_pending","latestConclusion" to "reserve")
        assertTrue(InterviewInterestRules.canExpress(reserved))
        assertFalse(InterviewInterestRules.canSchedule(reserved,false,false))
        assertFalse(InterviewInterestRules.canExpress(reserved+("archived" to true)))
        for(conclusion in listOf("hire","reject","pass",""))
            assertFalse(InterviewInterestRules.canExpress(reserved+("latestConclusion" to conclusion)),conclusion)
        for(state in listOf("waiting_interview","interview_confirming","interview_scheduled","interview_active","interview_evaluation","interview_passed"))
            assertTrue(InterviewInterestRules.canExpress(mapOf("state" to state)),state)
        for(state in InterviewInterestRules.excludedPoolStates)
            assertFalse(InterviewInterestRules.canExpress(mapOf("state" to state,"latestConclusion" to "reserve")),state)
        assertFalse(InterviewInterestRules.canExpress(mapOf("state" to "waiting_interview","archived" to true)))
    }
}
