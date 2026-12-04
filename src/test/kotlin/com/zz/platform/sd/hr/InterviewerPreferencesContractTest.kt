package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.interviewer.InterviewerRules
import kotlin.test.*

class InterviewerPreferencesContractTest {
    @Test fun `empty jobs mean no matching job and ids retain bigint precision`() {
        assertEquals(emptyList(),InterviewerRules.selectionIds(emptyList<Any>(),"职位"))
        assertEquals(listOf(9007199254740993L),InterviewerRules.selectionIds(listOf("9007199254740993"),"职位"))
        assertEquals((1L..100L).toList(),InterviewerRules.selectionIds((1L..100L).toList(),"职位"))
    }

    @Test fun `rejects malformed duplicate and excessive job selections`() {
        for(raw in listOf(null,"1",listOf(0),listOf(-1),listOf(true),listOf("bad"),listOf(1,"1"),(1..1001).toList())) {
            assertEquals(400,assertFailsWith<ZZException>{InterviewerRules.selectionIds(raw,"职位")}.code)
        }
    }
}
