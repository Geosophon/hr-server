package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.interviewer.InterviewerRules
import com.zz.platform.sd.core.exception.ZZException
import kotlin.test.*

class InterviewerRulesTest {
    @Test fun `round preferences default to unrestricted and enforce inclusion and exclusion`() {
        for(round in listOf(1,2,3,12))assertTrue(InterviewerRules.allowsRound(emptyMap(),round))
        val included=mapOf<String,Any?>("includedRounds" to listOf(1,3))
        assertTrue(InterviewerRules.allowsRound(included,1))
        assertFalse(InterviewerRules.allowsRound(included,2))
        val excluded=mapOf<String,Any?>("excludedRounds" to listOf(2))
        assertTrue(InterviewerRules.allowsRound(excluded,12))
        assertFalse(InterviewerRules.allowsRound(excluded,2))
        assertFalse(InterviewerRules.allowsRound(included+excluded,2))
        assertTrue(InterviewerRules.allowsRound(mapOf("includedRounds" to "[1,3]","excludedRounds" to "[]"),3))
        assertFailsWith<ZZException>{InterviewerRules.validateRounds(listOf(1,2),listOf(2))}
        assertEquals(emptyList(),InterviewerRules.rounds(null))
        assertEquals(listOf(1,4),InterviewerRules.rounds(listOf(4,1)))
        for(raw in listOf(0,-1,10001,1.5,"abc"))assertFailsWith<ZZException>{InterviewerRules.rounds(listOf(raw))}
        assertFailsWith<ZZException>{InterviewerRules.rounds(listOf(1,1))}
        assertFailsWith<ZZException>{InterviewerRules.rounds("1,2")}
    }

    @Test fun `availability accepts adjacent quarter hour windows and refuses overlap or implicit overnight`() {
        val morning=mapOf("weekday" to 1,"start" to "09:00","end" to "10:00")
        assertEquals(2,InterviewerRules.windows(listOf(morning,morning+mapOf("start" to "10:00","end" to "11:00"))).size)
        assertFailsWith<ZZException>{InterviewerRules.windows(listOf(morning,morning+mapOf("start" to "09:45","end" to "11:00")))}
        assertFailsWith<ZZException>{InterviewerRules.windows(listOf(morning+mapOf("start" to "23:00","end" to "01:00")))}
        assertFailsWith<ZZException>{InterviewerRules.windows(listOf(morning+mapOf("start" to "09:01")))}
        assertFailsWith<ZZException>{InterviewerRules.windows(listOf(morning+mapOf("weekday" to 0)))}
        assertEquals(1440,InterviewerRules.minute("24:00",true))
        assertFailsWith<ZZException>{InterviewerRules.minute("24:00")}
    }
    @Test fun `date exceptions preserve explicit availability and reject contradictory intervals`() {
        val row=mapOf("date" to "2026-10-12","start" to "00:00","end" to "24:00","available" to false,"reason" to "合成请假")
        assertEquals(false,InterviewerRules.exceptions(listOf(row)).first()["available"])
        assertFailsWith<ZZException>{InterviewerRules.exceptions(listOf(row,row+mapOf("start" to "09:00","end" to "10:00","available" to true)))}
        assertFailsWith<ZZException>{InterviewerRules.exceptions(listOf(row+mapOf("date" to "2026-02-30")))}
        assertFailsWith<ZZException>{InterviewerRules.exceptions(listOf(row+mapOf("employeeId" to "other")))}
    }
}
