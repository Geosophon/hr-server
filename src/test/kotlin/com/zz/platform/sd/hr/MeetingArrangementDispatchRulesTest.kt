package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.*
import kotlin.test.*

class MeetingArrangementDispatchRulesTest {
    @Test fun `HR gets a calendar for offline manual and system video without duplicating existing recipients`() {
        val hr=mapOf<String,Any?>("employeeId" to "905422407146729472","employeeName" to "安排HR")
        val interviewer=listOf(mapOf<String,Any?>("employeeId" to "2"))
        for(automatic in listOf(null,mapOf<String,Any?>("employees" to interviewer,"meetingProvider" to "livekit"))){
            assertEquals(hr,MeetingArrangementDispatchRules.hrCalendar(hr,interviewer,emptyList(),automatic))
            assertTrue(MeetingArrangementDispatchRules.hrCalendar(hr,interviewer+hr,emptyList(),automatic).isEmpty())
            assertTrue(MeetingArrangementDispatchRules.hrCalendar(hr,interviewer,listOf(hr),automatic).isEmpty())
        }
        assertTrue(MeetingArrangementDispatchRules.hrCalendar(hr,interviewer,emptyList(),mapOf("calendarRecipient" to hr)).isEmpty(),"WeCom organizer reminder is already present")
    }
    @Test fun `copy recipients are bounded positive ids and preserve snowflake precision`() {
        assertEquals(listOf(905422407146729472L),MeetingArrangementDispatchRules.ids(listOf("905422407146729472","905422407146729472")))
        assertFailsWith<ZZException>{MeetingArrangementDispatchRules.ids(listOf("-1"))}
        assertFailsWith<ZZException>{MeetingArrangementDispatchRules.ids("1,2")}
        assertFailsWith<ZZException>{MeetingArrangementDispatchRules.ids((1..51).toList())}
        assertEquals(emptyList(),MeetingArrangementDispatchRules.ids(null))
    }
    @Test fun `explicit dispatch identity and copy suffix are stable`() {
        assertEquals("人工一面-抄送",MeetingArrangementDispatchRules.title("人工一面"))
        assertEquals("人工一面-抄送",MeetingArrangementDispatchRules.title("人工一面-抄送"))
        assertEquals("same-request-123",MeetingArrangementDispatchRules.request(mapOf("requestId" to "same-request-123")))
        assertFailsWith<ZZException>{MeetingArrangementDispatchRules.request(mapOf("requestId" to ""))}
        assertFailsWith<ZZException>{MeetingArrangementDispatchRules.request(mapOf("requestId" to "unsafe request"))}
    }
    @Test fun `different explicit sends survive Wecom duplicate checks but a retry keeps the same body`() {
        fun body(send:String)=WecomMessageRules.body(mapOf("id" to "1","eventType" to MeetingArrangementDispatch.EVENT,"payload" to RecruitmentDb.encode(mapOf("title" to "面试安排有更新","text" to "合成面试安排","arrangementSendId" to send))),"https://example.invalid/#/login/wecom","synthetic-member",1)
        assertEquals(body("123"),body("123"))
        assertNotEquals(body("123"),body("124"))
        val copied=mapOf("eventType" to MeetingArrangementDispatch.EVENT,"payload" to RecruitmentDb.encode(mapOf("arrangementRole" to "cc","arrangementSendId" to "123")))
        assertEquals("https://example.invalid/#/meeting-copies/123",EmployeeNotificationLinks.link(copied,"https://example.invalid/#/login/wecom"))
        val hr=mapOf("eventType" to MeetingArrangementDispatch.EVENT,"appointmentId" to "9007199254740993","payload" to RecruitmentDb.encode(mapOf("arrangementRole" to "hr_reminder","arrangementSendId" to "123")))
        assertEquals("https://example.invalid/#/recruitment/appointments?recordId=9007199254740993",EmployeeNotificationLinks.link(hr,"https://example.invalid/#/login/wecom"))
    }
}
