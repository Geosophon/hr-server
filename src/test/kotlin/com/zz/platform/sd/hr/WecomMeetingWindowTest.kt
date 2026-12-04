package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.*
import java.time.ZoneOffset
import kotlin.test.*

class WecomMeetingWindowTest {
    private val appointment=mapOf("startAt" to "2026-10-21T11:33:00+08:00","endAt" to "2026-10-21T12:33:00+08:00")
    private val task=mapOf("providerContext" to mapOf("adminUserid" to "synthetic-interviewer"),"requestMarker" to "HR-synthetic","externalMeetingId" to "synthetic_123")
    private fun now(value:String)=RecruitmentDb.instant(value)
    private fun saved(window:WecomMeetingWindow)=task+("providerContext" to mapOf("adminUserid" to "synthetic-interviewer","meetingWindow" to RecruitmentDb.jsonMap(RecruitmentDb.encode(window.snapshot(appointment)))))
    @Test fun `future reservation keeps confirmed time and converts offset to epoch seconds`() {
        val result=WecomMeetingWindows.create(appointment,now("2026-10-21T11:32:00+08:00"))
        assertEquals(now("2026-10-21T03:33:00Z").toEpochSecond(ZoneOffset.UTC),result.start)
        assertEquals(3600L,result.duration)
        assertEquals(false,result.preview(appointment)["adjusted"])
    }
    @Test fun `reported failure uses now plus five minutes and retains the confirmed end`() {
        val result=WecomMeetingWindows.create(appointment,now("2026-10-21T11:47:53+08:00"))
        assertEquals(now("2026-10-21T11:52:53+08:00").toEpochSecond(ZoneOffset.UTC),result.start)
        assertEquals(now("2026-10-21T12:33:00+08:00").toEpochSecond(ZoneOffset.UTC),result.end)
        assertEquals(2407L,result.duration)
        val reservation=saved(result)
        val creation=reservation+("providerContext" to (RecruitmentDb.jsonMap(reservation["providerContext"])+("meetingContent" to MeetingContent.create(appointment,task,emptyMap()))))
        val body=WecomMeetingRules.body(appointment,creation,10001,listOf("synthetic-interviewer"))
        assertEquals(result.start,body["meeting_start"]);assertEquals(result.duration,body["meeting_duration"])
        assertEquals("2026-10-21T11:33:00+08:00",appointment["startAt"])
    }
    @Test fun `new start reaching or exceeding confirmed end shifts end by the original duration`() {
        for(time in listOf("12:28:00","12:32:00","12:33:00")) {
            val current=now("2026-10-21T${time}+08:00")
            val result=WecomMeetingWindows.create(appointment,current)
            assertEquals(current.toEpochSecond(ZoneOffset.UTC)+300,result.start)
            assertEquals(3600L,result.duration)
            assertEquals(result,WecomMeetingWindows.expected(appointment,saved(result)))
        }
    }
    @Test fun `exact start is shifted and time strictly beyond confirmed end is historical`() {
        assertEquals(now("2026-10-21T11:38:00+08:00").toEpochSecond(ZoneOffset.UTC),WecomMeetingWindows.create(appointment,now("2026-10-21T11:33:00+08:00")).start)
        val error=assertFailsWith<MeetingTimeUnavailable>{WecomMeetingWindows.create(appointment,now("2026-10-21T12:33:00+08:00").plusNanos(1))}
        assertEquals("历史会议只能手动粘贴会议链接",error.message)
    }
    @Test fun `reconciliation checks the saved reservation even after real meeting starts`() {
        val result=WecomMeetingWindows.create(appointment,now("2026-10-21T11:47:53+08:00"))
        val snapshot=saved(result)
        val detail=mapOf("meetingid" to "synthetic_123","title" to "面试 HR-synthetic","reserve_meeting_start" to result.start,"reserve_meeting_duration" to result.duration,"meeting_start" to result.start+10,"meeting_duration" to 0,"meeting_link" to "https://work.weixin.qq.com/webapp/tm/SYNTHETIC")
        assertEquals(detail["meeting_link"],WecomMeetingRules.verify(detail,snapshot,appointment))
        assertFailsWith<ZZException>{WecomMeetingRules.verify(detail+("reserve_meeting_start" to result.start+1),snapshot,appointment)}
        assertFailsWith<ZZException>{WecomMeetingWindows.expected(appointment+("endAt" to "2026-10-21T13:33:00+08:00"),snapshot)}
        assertEquals(WecomMeetingWindows.planned(appointment),WecomMeetingWindows.expected(appointment,task))
    }
    @Test fun `corrupt saved windows cannot bypass original appointment binding`() {
        val window=WecomMeetingWindows.create(appointment,now("2026-10-21T11:47:53+08:00"))
        for(change in listOf(mapOf("duration" to 0),mapOf("duration" to window.duration+1),mapOf("start" to window.start-1),mapOf("appointmentStart" to 1))) {
            val changed=task+("providerContext" to mapOf("meetingWindow" to window.snapshot(appointment)+change))
            assertFailsWith<ZZException>{WecomMeetingWindows.expected(appointment,changed)}
        }
        assertFailsWith<ZZException>{WecomMeetingWindows.expected(appointment,task+("providerContext" to mapOf("meetingWindow" to emptyMap<String,Any?>())))}
    }

}
