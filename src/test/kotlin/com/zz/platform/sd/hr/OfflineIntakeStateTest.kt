package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.OfflineIntakeState
import com.zz.platform.sd.hr.recruitment.OfflineReviewRules
import kotlin.test.*

class OfflineIntakeStateTest {
    private fun fields(state:String="awaiting_review",parsed:String?=null)=OfflineIntakeState.fields(mapOf("state" to state,"parseState" to parsed))
    @Test fun `a complete upload is a record without waiting for extraction`() {
        assertEquals("uploading",fields("awaiting_file")["processingState"])
        assertEquals(listOf("detail"),fields("awaiting_file")["actions"])
        assertEquals("uploaded",fields()["processingState"])
        assertEquals(listOf("detail","parse"),fields()["actions"])
    }
    @Test fun `active and unknown calls cannot be retried or silently confirmed`() {
        for(state in listOf("pending","running","cancelled")){
            assertEquals(state,fields(parsed=state)["processingState"])
            assertEquals(listOf("detail"),fields(parsed=state)["actions"])
        }
        assertEquals(listOf("detail","resolve"),fields(parsed="unknown")["actions"])
        assertTrue(fields(parsed="unknown")["processingMessage"].toString().contains("转人工核对"))
    }
    @Test fun `failed blocked and unreadable documents retain manual review and retry`() {
        for(state in listOf("failed","blocked","needs_manual"))assertEquals(listOf("detail","retry","review"),fields(parsed=state)["actions"])
        assertEquals(listOf("detail","review"),fields(parsed="needs_review")["actions"])
    }
    @Test fun `confirmed and claimed intakes keep their later actions independent of old parse failures`() {
        assertEquals(listOf("detail"),fields("ready","failed")["actions"])
        assertEquals(listOf("detail"),OfflineIntakeState.fields(mapOf("state" to "ready","expiresAt" to "2030-01-01T00:00:00Z"))["actions"])
        assertEquals("claimed",fields("claimed","running")["processingState"])
        assertEquals(listOf("detail"),fields("claimed","failed")["actions"])
        assertEquals(listOf("detail"),fields("closed","needs_review")["actions"])
    }
    @Test fun `binding is optional and only available after human screening approval`() {
        val ready=mapOf("state" to "ready","applicationState" to "waiting_interview","screeningPassed" to true)
        assertEquals(listOf("detail","code"),OfflineIntakeState.fields(ready)["actions"])
        assertEquals("初筛已通过",OfflineIntakeState.fields(ready)["processingLabel"])
        assertTrue(OfflineIntakeState.fields(ready)["processingMessage"].toString().contains("全线下"))
        for(state in listOf("screening_pending","screening_manual","withdrawn","closed","hired","not_hired")) {
            assertFalse(OfflineIntakeState.canIssueCode(ready+("applicationState" to state)))
        }
        for(change in listOf(mapOf("screeningPassed" to false),mapOf("applicationState" to null),mapOf("applicationArchived" to true),mapOf("state" to "claimed"),mapOf("claimedBy" to "123")))assertFalse(OfflineIntakeState.canIssueCode(ready+change))
        for(state in listOf("waiting_interview","interview_scheduled","interview_evaluation","interview_passed","offer_pending"))assertTrue(OfflineIntakeState.canIssueCode(ready+("applicationState" to state)))
        assertEquals("待初筛",OfflineIntakeState.fields(ready+mapOf("applicationState" to "screening_pending","screeningPassed" to false))["processingLabel"])
        assertEquals("待初筛复核",OfflineIntakeState.fields(ready+mapOf("applicationState" to "screening_manual","screeningPassed" to false))["processingLabel"])
    }
    @Test fun `detail and list use the same state contract`() {
        assertEquals(fields(parsed="needs_manual"),OfflineIntakeState.fields(mapOf("state" to "awaiting_review"),mapOf("state" to "needs_manual")))
    }
    @Test fun `withdrawal requires confirmed intake and explicit absence of interview arrangements`() {
        val eligible=mapOf("state" to "ready","applicationRecordId" to "12","interviewArranged" to false,"applicationArchived" to false)
        assertEquals("needs_review",OfflineIntakeState.fields(mapOf("state" to "awaiting_review","withdrawnForReview" to true,"parseState" to "failed"))["processingState"])
        assertEquals("running",OfflineIntakeState.fields(mapOf("state" to "awaiting_review","withdrawnForReview" to true,"parseState" to "running"))["processingState"])
        assertTrue(OfflineReviewRules.canWithdraw(eligible))
        assertTrue("withdraw" in OfflineIntakeState.fields(eligible)["actions"] as List<*>)
        assertTrue(OfflineReviewRules.canWithdraw(eligible+("state" to "claimed")))
        for(change in listOf(mapOf("interviewArranged" to true),mapOf("interviewArranged" to null),mapOf("applicationRecordId" to null),mapOf("applicationArchived" to true),mapOf("acceptedOffer" to true),mapOf("state" to "awaiting_review")))assertFalse(OfflineReviewRules.canWithdraw(eligible+change))
    }
    @Test fun `withdrawn records can be deleted while resumed and merged records cannot`() {
        val row=mapOf("state" to "awaiting_review","applicationRecordId" to "12","withdrawnForReview" to true,"applicationState" to "resume_manual","applicationArchived" to true,"interviewArranged" to false)
        assertTrue("delete" in OfflineIntakeState.fields(row)["actions"] as List<*>)
        assertTrue(OfflineReviewRules.canDeleteWithdrawn(row+("applicationArchived" to false)))
        for(change in listOf(mapOf("state" to "ready"),mapOf("state" to "claimed"),mapOf("withdrawnForReview" to false),mapOf("applicationState" to "screening_pending"),mapOf("interviewArranged" to true),mapOf("interviewArranged" to null),mapOf("acceptedOffer" to true)))assertFalse(OfflineReviewRules.canDeleteWithdrawn(row+change))
    }
    @Test fun `ended recruitment keeps detail but never offers withdrawal`() {
        for(state in listOf("ready","claimed")) {
            val row=mapOf("state" to state,"applicationRecordId" to "12","interviewArranged" to false,"applicationArchived" to false)
            for(applicationState in listOf("withdrawn","closed","hired","not_hired")) {
                val ended=row+("applicationState" to applicationState)
                assertFalse(OfflineReviewRules.canWithdraw(ended))
                assertEquals(listOf("detail"),OfflineIntakeState.fields(ended)["actions"])
                if(state=="ready")assertEquals("招聘已结束",OfflineIntakeState.fields(ended)["processingLabel"])
            }
            val archived=row+mapOf("applicationState" to "waiting_interview","applicationArchived" to true)
            assertEquals(listOf("detail"),OfflineIntakeState.fields(archived)["actions"])
            assertTrue(OfflineReviewRules.canWithdraw(row+("applicationState" to "screening_manual")))
        }
    }
    @Test fun `recommendation is an active stage shown identically in list and detail`() {
        val record=mapOf("state" to "awaiting_review","parseState" to "running","parsePhase" to "recommending")
        val listed=OfflineIntakeState.fields(record)
        assertEquals("recommending",listed["processingState"])
        assertEquals("推荐职位中",listed["processingLabel"])
        assertEquals(listOf("detail"),listed["actions"])
        assertEquals(listed,OfflineIntakeState.fields(mapOf("state" to "awaiting_review"),mapOf("state" to "running","phase" to "recommending")))
        assertEquals("ready",OfflineIntakeState.fields(record+("state" to "ready"))["processingState"])
    }
    @Test fun `opening password errors are visible in the list and detail without changing review actions`() {
        val record=mapOf<String,Any?>("state" to "awaiting_review","parseState" to "needs_manual","parseErrorCode" to "PDF_PASSWORD_REQUIRED")
        val list=OfflineIntakeState.fields(record)
        assertEquals("needs_manual",list["processingState"])
        assertEquals("需要PDF打开密码",list["processingLabel"])
        assertTrue(list["processingMessage"].toString().contains("正确密码"))
        val detail=OfflineIntakeState.fields(mapOf("state" to "awaiting_review"),mapOf("state" to "needs_manual","errorCode" to "PDF_PASSWORD_REQUIRED"))
        assertEquals(list["processingLabel"],detail["processingLabel"])
        assertTrue((detail["actions"] as List<*>).contains("retry"))
    }

}
