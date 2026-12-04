package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.CandidateProgress
import kotlin.test.*

class CandidateProgressTest {
    @Test fun `rejected and closed applications receive defaults without a recorded reason`() {
        assertEquals(CandidateProgress.CLOSED, CandidateProgress.message("closed"))
        assertEquals(CandidateProgress.REJECTED, CandidateProgress.message("closed", true))
        assertEquals(CandidateProgress.REJECTED, CandidateProgress.message("not_hired"))
        for (state in listOf("withdrawn", "hired", "screening_manual", "waiting_interview", "offer_accepted")) {
            assertNull(CandidateProgress.message(state, true), state)
        }
    }

    @Test fun `historical event payloads cannot expose internal reasons or harsh labels`() {
        val event = mapOf("toState" to "closed", "reason" to "内部关闭依据")
        assertEquals(CandidateProgress.REJECTED, CandidateProgress.eventMessage(event, mapOf("decision" to "reject", "candidateReason" to "原始拒绝原因")))
        assertEquals(CandidateProgress.REJECTED, CandidateProgress.eventMessage(event, mapOf("conclusion" to "reject", "publicLabel" to "初面被拒绝")))
        assertEquals(CandidateProgress.CLOSED, CandidateProgress.eventMessage(event, emptyMap()))
        assertNull(CandidateProgress.eventMessage(mapOf("toState" to "screening_manual"), mapOf("decision" to "reject")))
        assertEquals("本轮面试未能继续推进", CandidateProgress.conclusion("reject"))
        assertEquals("通过", CandidateProgress.conclusion("pass"))
    }

    @Test fun `old rejection notices are softened only for candidate rejection events`() {
        assertEquals(CandidateProgress.REJECTED, CandidateProgress.notice("screen_rejected", "请查看最新招聘安排。"))
        for (text in listOf("初面被拒绝", "二面被拒绝", "三面被拒绝", "第12轮面试被拒绝")) {
            assertEquals(CandidateProgress.REJECTED, CandidateProgress.notice("result_update", text))
        }
        assertEquals("初面通过", CandidateProgress.notice("result_update", "初面通过"))
        assertEquals("初面被拒绝", CandidateProgress.notice("other", "初面被拒绝"))
    }
}
