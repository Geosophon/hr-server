package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.settings.CompanyAddresses
import kotlin.test.*

class MeetingArrangementRulesTest {
    @Test fun `company addresses preserve order normalize whitespace and reject malformed lists`() {
        assertEquals(listOf("合成地址甲","合成地址乙"),CompanyAddresses.validate(listOf(" 合成地址甲 ","合成地址乙")))
        assertEquals(emptyList(),CompanyAddresses.validate(null))
        for(value in listOf("地址",listOf(""),listOf("甲"," 甲 "),listOf(1),List(21){"地址$it"},listOf("甲".repeat(1001))))assertFailsWith<ZZException>{CompanyAddresses.validate(value)}
        assertEquals(listOf("地址甲"),CompanyAddresses.decode("[\"地址甲\"]"))
    }
    @Test fun `offline readiness requires saved address and never falls back to a meeting URL`() {
        val physical=mapOf("meetingMode" to "offline","meetingState" to "manual_ready","meetingAddress" to "合成路1号")
        assertTrue(MeetingArrangements.ready(physical))
        assertFalse(MeetingArrangements.ready(physical+("meetingAddress" to " ")+("meetingUrl" to "https://meeting.tencent.com/test")))
        assertFalse(MeetingArrangements.ready(physical+("meetingState" to "unprepared")))
        assertTrue(MeetingArrangements.ready(mapOf("meetingState" to "auto_ready","meetingUrl" to "https://meeting.tencent.com/test")))
        assertFalse(MeetingArrangements.ready(mapOf("meetingState" to "manual_ready","meetingUrl" to null)))
        assertEquals("面试方式：线下\n面试地址：合成路1号",MeetingArrangements.description(physical))
        assertFalse(MeetingArrangements.description(physical).contains("会议链接"))
    }
    @Test fun `offline command accepts a trimmed physical address and rejects mixed online inputs`() {
        assertEquals("合成地址",MeetingArrangements.address(mapOf("meetingMode" to "offline","meetingAddress" to " 合成地址 ")))
        for(change in listOf(mapOf("meetingAddress" to " "),mapOf("meetingAddress" to 1),mapOf("meetingAddress" to "甲".repeat(1001)),mapOf("meetingMode" to "auto"),mapOf("meetingUrl" to "https://meeting.tencent.com/test")))assertFailsWith<ZZException>{MeetingArrangements.address(mapOf("meetingMode" to "offline","meetingAddress" to "地址")+change)}
    }
    @Test fun `calendar for physical interview includes the address and excludes an online placeholder`() {
        val body=CalendarSync.body(mapOf("id" to "1"),mapOf("meetingMode" to "offline","meetingAddress" to "合成路1号","roundNo" to 2,"startAt" to "2026-11-01T02:00:00Z","endAt" to "2026-11-01T02:30:00Z","snapshot" to mapOf("profile" to mapOf("name" to "合成应聘者"),"job" to mapOf("title" to "合成岗位"))),"synthetic","https://example.invalid/tasks","")
        val description=RecruitmentDb.jsonMap(body["schedule"])["description"].toString()
        assertContains(description,"面试地址：合成路1号");assertFalse(description.contains("会议链接"))
    }
}
