package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.*
import kotlin.test.*

class MeetingDispatchRulesTest {
    private val appointment=mapOf("id" to "123","revision" to 1,"state" to "confirmed","mode" to "human","meetingProvider" to "wecom","meetingUrl" to "https://work.weixin.qq.com/webapp/tm/SYNTHETIC_MEETING","roundNo" to 2,"startAt" to "2026-11-01T02:00:00Z","endAt" to "2026-11-01T02:30:00Z")
    private val task=mapOf("state" to "ready","provider" to "wecom","appointmentRevision" to 1,"meetingUrl" to appointment["meetingUrl"])
    @Test fun `confirmed end is the deadline and an already started interview remains eligible`() {
        val start=RecruitmentDb.instant(appointment["startAt"])
        val end=RecruitmentDb.instant(appointment["endAt"])
        assertFalse(MeetingDispatchRules.hasEnded(appointment,start.minusSeconds(1)))
        assertFalse(MeetingDispatchRules.hasEnded(appointment,start))
        assertFalse(MeetingDispatchRules.hasEnded(appointment,start.plusMinutes(10)))
        assertFalse(MeetingDispatchRules.hasEnded(appointment,end))
        assertTrue(MeetingDispatchRules.hasEnded(appointment,end.plusNanos(1)))
    }
    @Test fun `only the same ready formal appointment can be previewed or authorized`() {
        assertTrue(MeetingDispatchRules.valid(appointment,task))
        for(change in listOf(mapOf("state" to "cancelled"),mapOf("state" to "replaced"),mapOf("revision" to 2),mapOf("mode" to "digital"),mapOf("meetingUrl" to "https://wemeet.qq.com/w/another"))){
            assertFalse(MeetingDispatchRules.valid(appointment+change,task))
        }
        assertFalse(MeetingDispatchRules.valid(appointment,task+("provider" to "tencent")))
        assertFalse(MeetingDispatchRules.valid(appointment,task+("state" to "unknown")))
    }
    @Test fun `preview comparison survives JSON persistence but detects changed recipients and content`() {
        val preview=mapOf("employeeId" to "123","calendar" to mapOf("start_time" to 1793498400L),"message" to "会议通知")
        assertTrue(MeetingDispatchRules.same(preview,RecruitmentDb.jsonMap(RecruitmentDb.encode(preview))))
        assertFalse(MeetingDispatchRules.same(preview,preview+("employeeId" to "124")))
        assertFalse(MeetingDispatchRules.same(preview,preview+("message" to "different")))
    }
    @Test fun `employee notification exactly matches approved preview and has a direct meeting entry`() {
        val entry="https://hr.example/#/my-interview/tasks"
        val message=MeetingDispatchRules.message(appointment,"合成应聘者","工程师",entry)
        assertTrue(message.contains("2026-11-01 10:00"));assertTrue(message.contains("二面"))
        assertTrue(message.contains("方式：线上\n地点：${appointment["meetingUrl"]}"))
        assertEquals(6,message.lines().size)
        assertTrue(message.lines().last().startsWith("面试任务 查看详情 > "))
        assertTrue(message.endsWith(entry))
        assertEquals(message,WecomMessageRules.message(mapOf("id" to "999","payload" to mapOf("meetingTaskId" to "123","message" to message)),"https://other-entry.example"))
    }
}
