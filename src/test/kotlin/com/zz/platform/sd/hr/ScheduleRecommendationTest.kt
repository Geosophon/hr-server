package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.interviewer.ScheduleRecommendation
import kotlin.test.*

class ScheduleRecommendationTest {
    private fun profile(id:Long,interested:Boolean,first:String?=null)=mapOf<String,Any?>("id" to id,"interested" to interested,"availableCount" to if(first==null)0 else 1,"firstAvailableAt" to first)
    private val early=profile(1,false,"2026-10-30T01:00:00Z")
    private val wish=profile(2,true,"2026-10-30T03:00:00Z")
    @Test fun `interested interviewer wins even when someone else is available earlier`() {
        assertEquals(2L,ScheduleRecommendation.choose(listOf(early,wish),true)?.get("id"))
    }
    @Test fun `earliest available wish wins among multiple interested interviewers`() {
        assertEquals(2L,ScheduleRecommendation.choose(listOf(early,profile(3,true),profile(4,true,"2026-10-31T01:00:00Z"),wish),true)?.get("id"))
    }
    @Test fun `no free time retains wish for manual scheduling and invalid wishes never silently fall back`() {
        assertEquals(2L,ScheduleRecommendation.choose(listOf(early,profile(2,true)),true)?.get("id"))
        assertNull(ScheduleRecommendation.choose(listOf(early),true))
        assertNull(ScheduleRecommendation.choose(emptyList(),true))
    }
    @Test fun `without wishes existing earliest time and empty range fallback remain available`() {
        assertEquals(1L,ScheduleRecommendation.choose(listOf(profile(3,false),wish,early),false)?.get("id"))
        assertEquals(3L,ScheduleRecommendation.choose(listOf(profile(3,false)),false)?.get("id"))
    }
    @Test fun `HR explicit selection overrides interest priority`() {
        assertEquals(1L,ScheduleRecommendation.choose(listOf(early,wish),true,1L)?.get("id"))
        assertNull(ScheduleRecommendation.choose(listOf(early,wish),true,99L))
    }
}
