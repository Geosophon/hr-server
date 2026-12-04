package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.interviewer.InterviewerRules
import kotlin.test.*

class InterviewerJobRulesTest {
    @Test fun `precise selections retain bigint ids and empty means no coverage`() {
        assertEquals(emptyList(),InterviewerRules.selectionIds(emptyList<String>(),"职位"))
        assertEquals(listOf(9007199254740993L),InterviewerRules.selectionIds(listOf("9007199254740993"),"职位"))
        assertEquals(1000,InterviewerRules.selectionIds((1..1000).toList(),"职位").size)
    }
    @Test fun `malformed duplicate and excessive selections are rejected`() {
        for(raw in listOf(null,"1",listOf(0),listOf(-1),listOf(true),listOf("bad"),listOf(1,"1"),(1..1001).toList())) {
            assertEquals(400,assertFailsWith<ZZException>{InterviewerRules.selectionIds(raw,"职位")}.code)
        }
    }
}
