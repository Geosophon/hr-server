package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.interviewer.InterviewerResponseRules
import kotlin.test.*

class InterviewerResponseRulesTest {
    private val base=mapOf("response" to "recommend","reason" to "建议其他部门进一步沟通")
    @Test fun `recommendations are optional and multiple while reasons are mandatory`() {
        assertTrue(InterviewerResponseRules.validate(base).recommendedIds.isEmpty())
        assertEquals(listOf(12L,13L),InterviewerResponseRules.validate(base+mapOf("recommendedInterviewerIds" to listOf("12",13))).recommendedIds)
        assertEquals("reject",InterviewerResponseRules.validate(base+mapOf("response" to "reject")).type)
        for(reason in listOf("","  ","长".repeat(1001)))assertFailsWith<ZZException>{InterviewerResponseRules.validate(base+mapOf("reason" to reason))}
    }
    @Test fun `forged actions recommendation values and operator fields are refused`() {
        for(extra in listOf(mapOf("response" to "close"),mapOf("actorId" to 12),mapOf("recommendedInterviewerIds" to "12"),mapOf("recommendedInterviewerIds" to listOf(12,12)),mapOf("recommendedInterviewerIds" to listOf(-1)),mapOf("recommendedInterviewerIds" to (1..31).toList()),mapOf("response" to "reject","recommendedInterviewerIds" to listOf(12)))){
            assertFailsWith<ZZException>{InterviewerResponseRules.validate(base+extra)}
        }
    }
}
