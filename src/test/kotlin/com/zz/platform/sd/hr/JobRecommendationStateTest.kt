package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.JobRecommendationRules
import com.zz.platform.sd.hr.recruitment.RecruitmentRules
import kotlin.test.*

class JobRecommendationStateTest {
    @Test fun `comparison includes stages before interview passed without restarting other terminal tasks`() {
        for(state in listOf("screening_pending","screening_manual","closed","waiting_first","first_manual_pending","waiting_second","waiting_interview","interview_confirming","interview_scheduled","interview_active","interview_evaluation","first_scheduled","first_active","first_evaluation","first_review","second_scheduled","second_evaluation")) {
            assertTrue(RecruitmentRules.canRecommend(state),state)
            assertTrue(RecruitmentRules.canRunAi(state,"recommend"),state)
        }
        for(kind in listOf("screen","questions","report","score"))assertFalse(RecruitmentRules.canRunAi("closed",kind))
        for(state in listOf(null,"withdrawn","hired","not_hired","resume_pending","resume_manual","unknown","interview_passed","decision_pending","offer_pending","offer_sent","offer_accepted","offer_declined","offer_expired","offer_revoked"))assertFalse(RecruitmentRules.canRecommend(state),state.toString())
        for(state in listOf("withdrawn","hired","not_hired"))assertFalse(RecruitmentRules.canRunAi(state,"recommend"))
    }
    @Test fun `new comparisons require one to three distinct positive job IDs`() {
        for(count in 1..3)assertEquals((1..count).map{it.toLong()},JobRecommendationRules.jobIds((1..count).map{it.toString()}))
        for(value in listOf(null,emptyList<Any>(),listOf(1,2,3,4),listOf(1,1),listOf(0),listOf(-1)))assertEquals(400,assertFailsWith<ZZException>{JobRecommendationRules.jobIds(value)}.code)
    }
    @Test fun `reserve decisions allow manual comparison and transfer but retain all active process guards`() {
        assertTrue(RecruitmentRules.canRecommend("decision_pending","reserve"))
        assertTrue(RecruitmentRules.canRunAi("decision_pending","recommend","reserve"))
        assertNull(JobRecommendationRules.blockedReason("decision_pending",false,false,false,false,"reserve"))
        assertEquals("manual",JobRecommendationRules.mode(emptyMap(),"decision_pending"))
        assertEquals(409,assertFailsWith<ZZException>{JobRecommendationRules.mode(mapOf("selectionMode" to "auto"),"decision_pending")}.code)
        for(conclusion in listOf(null,"hire","pass","reject")) {
            assertFalse(RecruitmentRules.canRecommend("decision_pending",conclusion))
            assertFalse(RecruitmentRules.canRunAi("decision_pending","recommend",conclusion))
        }
        assertContains(JobRecommendationRules.blockedReason("decision_pending",false,true,false,false,"reserve")!!,"初筛")
        assertContains(JobRecommendationRules.blockedReason("decision_pending",false,false,true,false,"reserve")!!,"Offer")
        assertContains(JobRecommendationRules.blockedReason("decision_pending",false,false,false,true,"reserve")!!,"面试")
        assertNotNull(JobRecommendationRules.blockedReason("decision_pending",true,false,false,false,"reserve"))
    }
    @Test fun `expanded stages default to manual and cannot request automatic transfer`() {
        for(state in listOf("screening_pending","screening_manual","closed"))assertEquals("manual",JobRecommendationRules.mode(emptyMap(),state))
        for(state in listOf("waiting_interview","interview_active","waiting_second")) {
            assertEquals("manual",JobRecommendationRules.mode(emptyMap(),state))
            assertEquals("manual",JobRecommendationRules.mode(mapOf("selectionMode" to "manual"),state))
            assertEquals(409,assertFailsWith<ZZException>{JobRecommendationRules.mode(mapOf("selectionMode" to "auto"),state)}.code)
        }
    }
    @Test fun `applying results blocks unfinished interviews screening and any Offer history`() {
        for(state in listOf("closed","screening_manual","waiting_first","waiting_second","waiting_interview")) {
            assertNull(JobRecommendationRules.blockedReason(state,false,false,false,false),state)
            assertContains(JobRecommendationRules.blockedReason(state,false,true,false,false)!!,"初筛")
            assertContains(JobRecommendationRules.blockedReason(state,false,false,true,false)!!,"Offer")
            assertContains(JobRecommendationRules.blockedReason(state,false,false,false,true)!!,"面试")
        }
        for(state in listOf("interview_confirming","interview_active","interview_evaluation","first_review"))assertContains(JobRecommendationRules.blockedReason(state,false,false,false,false)!!,"面试")
        for(state in listOf("interview_passed","decision_pending","offer_pending","offer_sent","offer_accepted","offer_revoked"))assertNotNull(JobRecommendationRules.blockedReason(state,false,false,false,false))
        assertNotNull(JobRecommendationRules.blockedReason("waiting_interview",true,false,false,false))
    }
}
