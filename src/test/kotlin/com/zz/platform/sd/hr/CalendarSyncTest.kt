package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.CalendarSync
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.core.exception.ZZException
import kotlin.test.*

class CalendarSyncTest {
    private val appointment=mapOf("startAt" to "2026-10-12T01:00:00Z","endAt" to "2026-10-12T01:30:00Z","roundNo" to 1,"snapshot" to mapOf("job" to mapOf("title" to "工程师"),"profile" to mapOf("name" to "合成候选人","phone" to "private-phone"),"resumeText" to "private-resume","score" to 90))
    @Test fun `create uses verified attendee official reminder and no private resume`() {
        val body=CalendarSync.body(mapOf("id" to "123"),appointment,"verified-member","https://hr.example/#/my-interview/tasks","app-calendar")
        val text=RecruitmentDb.encode(body)
        assertFalse(text.contains("private-phone"));assertFalse(text.contains("private-resume"));assertFalse(text.contains("score"))
        val schedule=body["schedule"] as Map<*,*>
        assertEquals("app-calendar",schedule["cal_id"]);assertNull(schedule["organizer"])
        assertEquals(900,(schedule["reminders"] as Map<*,*>)["remind_before_event_secs"])
        assertEquals(1800L,(schedule["end_time"] as Long)-(schedule["start_time"] as Long))
        assertTrue(schedule["description"].toString().contains("HR日程关联:123"))
    }
    @Test fun `update keeps event id and does not change calendar owner`() {
        val schedule=CalendarSync.body(mapOf("id" to "123","externalId" to "known-event"),appointment,"verified-member","https://hr.example/#/my-interview/tasks","other-calendar")["schedule"] as Map<*,*>
        assertEquals("known-event",schedule["schedule_id"]);assertFalse(schedule.containsKey("cal_id"))
        assertEquals(900,(schedule["reminders"] as Map<*,*>)["remind_before_event_secs"])
    }
    @Test fun `broadcast recipients are rejected`() {
        assertFailsWith<ZZException>{CalendarSync.body(mapOf("id" to "123"),appointment,"@all","https://hr.example","")}
        assertFailsWith<ZZException>{CalendarSync.body(mapOf("id" to "123"),appointment,"one|two","https://hr.example","")}
    }
    @Test fun `HR reminder invites only the organizer and links to arrangements without inviting them to join`() {
        val schedule=CalendarSync.reminderBody(mapOf("id" to "123"),appointment+("meetingUrl" to "https://work.weixin.qq.com/webapp/tm/PRIVATE_MEETING"),"organizer-hr","https://hr.example/#/recruitment/appointments")["schedule"] as Map<*,*>
        assertEquals(listOf(mapOf("userid" to "organizer-hr")),schedule["attendees"])
        assertTrue(schedule["summary"].toString().contains("HR面试跟进提醒"))
        assertTrue(schedule["summary"].toString().contains("合成候选人"))
        assertTrue(schedule["description"].toString().contains("无需参加会议"))
        assertTrue(schedule["description"].toString().contains("#/recruitment/appointments"))
        assertFalse(RecruitmentDb.encode(schedule).contains("PRIVATE_MEETING"))
        assertFalse(schedule.containsKey("organizer"));assertFalse(schedule.containsKey("cal_id"))
        assertEquals(900,(schedule["reminders"] as Map<*,*>)["remind_before_event_secs"])
        val update=CalendarSync.reminderBody(mapOf("id" to "123","externalId" to "original-reminder"),appointment,"organizer-hr","https://hr.example/#/recruitment/appointments")["schedule"] as Map<*,*>
        assertEquals("original-reminder",update["schedule_id"])
        assertEquals(schedule["start_time"],update["start_time"])
        assertEquals(schedule["end_time"],update["end_time"])
    }
    @Test fun `only explicitly marked new WeCom tasks use HR reminder calendars`() {
        val context=mapOf("calendarAudience" to "organizer","organizerEmployeeId" to "1")
        assertTrue(CalendarSync.hrReminder(mapOf("provider" to "wecom","providerContext" to context)))
        assertFalse(CalendarSync.hrReminder(mapOf("provider" to "wecom","providerContext" to mapOf("adminEmployeeId" to "1"))))
        assertFalse(CalendarSync.hrReminder(mapOf("provider" to "livekit","providerContext" to context)))
    }
}
