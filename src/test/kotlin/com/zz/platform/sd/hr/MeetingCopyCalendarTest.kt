package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.*
import kotlin.test.*

class MeetingCopyCalendarTest {
    private val snapshot=mapOf("startAt" to "2026-11-06T03:00:00Z","endAt" to "2026-11-06T03:30:00Z","calendarTitle" to "人工一面 · 合成职位 · 合成应聘者","text" to "面试方式：线下\n面试地址：合成会议室")
    @Test fun `HR calendar follows the interview time and retains identity without exposing a meeting entry`() {
        val hr=snapshot+mapOf("roundNo" to 1,"candidateName" to "合成应聘者","jobTitle" to "合成职位","hrCalendarRecipient" to mapOf("employeeId" to "901"),"meetingProvider" to "livekit","meetingUrl" to "https://example.invalid/staff-room","text" to "会议入口：https://example.invalid/staff-room")
        val task=mapOf("id" to "902","recipientId" to "901","externalId" to "existing-hr-calendar")
        val event=RecruitmentDb.jsonMap(MeetingCopyCalendarRules.body(task,hr,"hr-member","https://example.invalid/#/recruitment/appointments?recordId=903")["schedule"])
        assertEquals("HR面试跟进提醒 · 初面 · 合成职位 · 合成应聘者",event["summary"])
        assertEquals(1793934000L,event["start_time"])
        assertEquals("existing-hr-calendar",event["schedule_id"])
        assertEquals(listOf(mapOf("userid" to "hr-member")),event["attendees"])
        assertEquals(900,RecruitmentDb.jsonMap(event["reminders"])["remind_before_event_secs"])
        assertContains(event["description"].toString(),MeetingCopyCalendarRules.marker("902"))
        assertContains(event["description"].toString(),"无需参加会议")
        assertContains(event["description"].toString(),"recordId=903")
        assertFalse(RecruitmentDb.encode(event).contains("/staff-room"))
        assertFalse(MeetingCopyCalendarRules.hrReminder(task, snapshot))
        assertFalse(MeetingCopyCalendarRules.hrReminder(task+("recipientId" to "904"),hr))
        val later=hr+mapOf("startAt" to "2026-11-07T03:00:00Z","endAt" to "2026-11-07T03:30:00Z")
        val updated=RecruitmentDb.jsonMap(MeetingCopyCalendarRules.body(task,later,"hr-member","https://example.invalid/#/recruitment/appointments")["schedule"])
        assertEquals("existing-hr-calendar",updated["schedule_id"])
        assertEquals(86400L,(updated["start_time"] as Long)-(event["start_time"] as Long))
    }
    @Test fun `copy event has separate identity correct time address title and read-only entry`() {
        val event=RecruitmentDb.jsonMap(MeetingCopyCalendarRules.body(mapOf("id" to "901"),snapshot,"synthetic-member","https://example.invalid/#/meeting-copies/902")["schedule"])
        assertEquals("人工一面 · 合成职位 · 合成应聘者-抄送",event["summary"])
        assertEquals(1793934000L,event["start_time"])
        assertEquals(listOf(mapOf("userid" to "synthetic-member")),event["attendees"])
        assertTrue(event["description"].toString().startsWith("HR抄送日程关联:901\n"))
        assertContains(event["description"].toString(),"合成会议室")
        assertContains(event["description"].toString(),"#/meeting-copies/902")
        assertFalse(event.containsKey("schedule_id"))
    }
    @Test fun `system video copies never receive a candidate or staff room entry`() {
        val event=RecruitmentDb.jsonMap(MeetingCopyCalendarRules.body(mapOf("id" to "901"),snapshot+mapOf("meetingProvider" to "livekit","meetingUrl" to "https://example.invalid/staff-room","text" to "会议入口：https://example.invalid/staff-room"),"member","https://example.invalid/#/meeting-copies/902")["schedule"])
        assertFalse(event["description"].toString().contains("/staff-room"))
        assertContains(event["description"].toString(),"只读安排")
    }
    @Test fun `resend updates same external event and rejects broadcast recipients`() {
        val event=RecruitmentDb.jsonMap(MeetingCopyCalendarRules.body(mapOf("id" to "901","externalId" to "existing-calendar"),snapshot,"member","https://example.invalid")["schedule"])
        assertEquals("existing-calendar",event["schedule_id"])
        for(member in listOf("@all","one|two"," "))assertFailsWith<ZZException>{MeetingCopyCalendarRules.body(mapOf("id" to "901"),snapshot,member,"https://example.invalid")}
    }
}
