package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.*
import kotlin.test.*

class WecomMeetingRulesTest {
    private val appointment=mapOf("startAt" to "2026-11-01T02:00:00Z","endAt" to "2026-11-01T02:30:00Z")
    private val task=mapOf("requestMarker" to "HR-123-1","externalMeetingId" to "wecom_123","providerContext" to mapOf("adminUserid" to "verified-hr"))
    private val meeting=mapOf("meetingid" to "wecom_123","title" to "面试 HR-123-1","meeting_start" to 1793498400L,"meeting_duration" to 1800,"meeting_link" to "https://work.weixin.qq.com/webapp/tm/SYNTHETIC_MEETING")
    private fun creationTask(admin:String="verified-interviewer")=task+("providerContext" to mapOf("adminUserid" to admin,"organizerUserid" to "verified-hr","meetingContent" to MeetingContent.create(appointment,task,mapOf("profile" to mapOf("name" to "合成姓名"),"job" to mapOf("title" to "合成岗位")))))
    @Test fun `generation includes only interviewers and appoints an interviewer administrator`() {
        val body=WecomMeetingRules.body(appointment,creationTask(),10001,listOf("verified-interviewer"))
        assertEquals(mapOf("userid" to listOf("verified-interviewer")),body["attendees"])
        assertFalse(body.containsKey("invitees"));assertFalse(body.containsKey("cal_id"))
        assertEquals("verified-interviewer",body["admin_userid"])
        assertEquals(1800L,body["meeting_duration"])
        val settings=body["settings"] as Map<*,*>
        assertEquals(1,settings["remind_scope"]);assertEquals(true,settings["allow_external_user"])
        assertFalse(settings.containsKey("ring_users"))
        assertFailsWith<ZZException>{WecomMeetingRules.body(appointment,task+("providerContext" to mapOf("adminUserid" to "@all")),10001,listOf("verified-interviewer"))}
        assertFailsWith<ZZException>{WecomMeetingRules.body(appointment,creationTask("verified-hr"),10001,listOf("verified-interviewer"))}
    }
    @Test fun `verified participants are deduplicated including HR serving as interviewer`() {
        val body=WecomMeetingRules.body(appointment,creationTask("another-hr"),10001,
            listOf("another-hr","first-interviewer","second-interviewer","first-interviewer"))
        assertEquals(mapOf("userid" to listOf("another-hr","first-interviewer","second-interviewer")),body["attendees"])
        assertEquals("another-hr",body["admin_userid"])
    }
    @Test fun `generation rejects missing or invalid interviewer identities`() {
        for(members in listOf(emptyList(),listOf(""),listOf("@all"),listOf("a|b"),listOf("invalid member"),listOf("a".repeat(65)),listOf("valid-member",""))) {
            assertFailsWith<ZZException>{WecomMeetingRules.body(appointment,creationTask(),10001,members)}
        }
    }
    @Test fun `administrator uses the first verified interviewer in the persisted stable order`() {
        assertEquals("first-interviewer",WecomMeetingRules.administrator(listOf("first-interviewer","second-interviewer")))
        assertFailsWith<ZZException>{WecomMeetingRules.administrator(emptyList())}
        assertFailsWith<ZZException>{WecomMeetingRules.administrator(listOf("valid","invalid member"))}
        assertFailsWith<ZZException>{WecomMeetingRules.body(appointment,creationTask("second-interviewer"),10001,listOf("first-interviewer","second-interviewer"))}
    }
    @Test fun `creation persists the interviewer separately from the HR calendar recipient including legacy pending requests`() {
        val organizer=mapOf("calendarAudience" to "organizer","organizerEmployeeId" to "100","organizerName" to "安排HR","organizerUserid" to "organizer-hr","meetingWindow" to mapOf("start" to 123L))
        val current=WecomMeetingRules.creationContext(organizer,"200","interviewer-a","其他HR")
        assertEquals("200",current["adminEmployeeId"]);assertEquals("interviewer-a",current["adminUserid"])
        assertEquals("100",current["organizerEmployeeId"]);assertEquals("organizer-hr",current["organizerUserid"])
        assertEquals("安排HR",current["organizerName"]);assertEquals(organizer["meetingWindow"],current["meetingWindow"])
        val legacy=mapOf("adminEmployeeId" to "100","adminUserid" to "organizer-hr")
        val upgraded=WecomMeetingRules.creationContext(legacy,"200","interviewer-a","安排HR")
        assertEquals("100",upgraded["organizerEmployeeId"]);assertEquals("organizer-hr",upgraded["organizerUserid"])
        assertEquals("interviewer-a",upgraded["adminUserid"])
        assertFalse(legacy.containsKey("calendarAudience"),"Existing receipts are not mutated")
    }
    @Test fun `binding requires matching ID marker time and an actual official HTTPS join URL`() {
        assertEquals(meeting["meeting_link"],WecomMeetingRules.verify(meeting,task,appointment))
        for(change in listOf(mapOf("meetingid" to "other"),mapOf("title" to "another interview"),mapOf("meeting_start" to 1),mapOf("meeting_duration" to 3600),mapOf("status" to 4),mapOf("meeting_link" to "https://work.weixin.qq.com.evil.example/webapp/tm/x"),mapOf("meeting_link" to ""))){
            assertFailsWith<ZZException>{WecomMeetingRules.verify(meeting+change,task,appointment)}
        }
        assertFailsWith<ZZException>{WecomMeetingRules.externalId("../other")}
    }
    @Test fun `get info can omit echoed ID while remaining bound to the requested stored ID`() {
        val detail=(meeting-"meetingid")+mapOf("errcode" to 0,"status" to 1)
        assertEquals(meeting["meeting_link"],WecomMeetingRules.verify(detail,task,appointment))
        assertFailsWith<ZZException>{WecomMeetingRules.verify(detail,task-"externalMeetingId",appointment)}
        assertFailsWith<ZZException>{WecomMeetingRules.verify(detail,task+("externalMeetingId" to "../other"),appointment)}
    }
    @Test fun `omitted echoed ID never bypasses marker time link or explicit response ID validation`() {
        val detail=meeting-"meetingid"
        for(change in listOf(mapOf("title" to "another interview"),mapOf("meeting_start" to 1),mapOf("meeting_duration" to 1),mapOf("meeting_link" to "https://invalid.example/meeting"),mapOf("meetingid" to "other"),mapOf("meetingid" to null))) {
            assertFailsWith<ZZException>{WecomMeetingRules.verify(detail+change,task,appointment)}
        }
    }

}
