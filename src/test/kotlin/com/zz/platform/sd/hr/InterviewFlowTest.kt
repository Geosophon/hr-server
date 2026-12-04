package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.core.exception.ZZException
import kotlin.test.*

class InterviewFlowTest {
    @Test fun `round and application stage remain separate from completion and conclusion`() {
        assertEquals(2,InterviewFlow.round(mapOf("state" to "waiting_second")))
        assertEquals(3,InterviewFlow.nextRound(mapOf("state" to "interview_passed","currentRoundNo" to 2)))
        assertEquals("待三面安排",InterviewFlow.label(mapOf("state" to "waiting_interview","currentRoundNo" to 3)))
        assertEquals("三面被拒绝",InterviewFlow.label(mapOf("state" to "closed","currentRoundNo" to 3,"latestInterviewResultId" to "123","latestConclusion" to "reject")))
        assertNull(InterviewFlow.label(mapOf("state" to "closed")))
        assertEquals("第12轮面试通过",InterviewFlow.label(mapOf("state" to "interview_passed","currentRoundNo" to 12)))
    }
    @Test fun `new AI conclusions use explicit evidence without guessing from a score`() {
        val report=mapOf<String,Any?>("recommendation" to "recommend_review","summary" to "能力依据来自真实文字","score" to 75,"evidence" to listOf("segment-1"),"conclusion" to "next_round")
        assertEquals("next_round",RecruitmentRules.report(report,setOf("segment-1"))["conclusion"])
        assertFailsWith<ZZException>{RecruitmentRules.report(report+("conclusion" to "hire"),setOf("segment-1"))}
        assertFailsWith<ZZException>{RecruitmentRules.report(report,setOf("another-segment"))}
        assertEquals("https://wemeet.qq.com/w/verified",RecruitmentRules.meetingLink("https://wemeet.qq.com/w/verified"))
    }
    @Test fun `Tencent signature includes query body and exact UTF8 bytes`() {
        assertEquals("ODk4MGVkYjM5NWRmYzQ0Y2I1N2ExOGM1ZWRjOThjNjhlY2EwYzFmNGViMWI4MzU0ZmRmMWU2MzNiMzZhOTAwYw==",TencentMeetingRules.signature("test-id","test-secret","POST","123","1700000000","/v1/meetings","{\"subject\":\"面试\"}"))
        assertNotEquals(TencentMeetingRules.signature("id","secret","GET","1","2","/v1/meetings?userid=a",""),TencentMeetingRules.signature("id","secret","GET","1","2","/v1/meetings?userid=b",""))
    }
}
