package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.*
import kotlin.test.*

class MeetingContentTest {
    private val appointment=mapOf("roundNo" to 2,"startAt" to "2026-11-01T02:00:00Z","endAt" to "2026-11-01T02:30:00Z")
    private val task=mapOf("requestMarker" to "HR-123456789-1","externalMeetingId" to "existing_123")
    private val snapshot=mapOf("profile" to mapOf("name" to "合成姓名"),"job" to mapOf("title" to "管培生"))
    @Test fun `meeting title explains candidate position and round with correlation in description`() {
        val content=MeetingContent.create(appointment,task,snapshot)
        assertEquals("合成姓名 · 管培生 · 第2轮面试",content["title"])
        assertFalse(content["title"].toString().contains(task["requestMarker"].toString()))
        assertTrue(content["description"].toString().lineSequence().any{it==MeetingContent.marker(task)})
        val current=task+("providerContext" to mapOf("adminUserid" to "verified-interviewer","meetingContent" to content))
        val body=WecomMeetingRules.body(appointment,current,10001,listOf("verified-interviewer"))
        assertEquals(content["title"],body["title"]);assertEquals(content["description"],body["description"])
    }
    @Test fun `long Unicode names keep a bounded title and full details without control characters`() {
        val content=MeetingContent.create(appointment,task,mapOf("profile" to mapOf("name" to "很长的合成姓名🙂\n\t继续"),"job" to mapOf("title" to "智能体开发（偏前端交付）".repeat(8))))
        val title=content["title"].toString()
        assertTrue(title.toByteArray(Charsets.UTF_8).size<=60)
        assertTrue(title.endsWith("第2轮面试"));assertFalse(title.any{it.isISOControl()})
        assertFalse(title.contains('\uFFFD'));assertTrue(title.contains("…"))
        assertTrue(content["description"].toString().toByteArray(Charsets.UTF_8).size<=600)
        assertTrue(content["description"].toString().endsWith(MeetingContent.marker(task)))
        val fallback=MeetingContent.create(emptyMap(),task,emptyMap())["title"].toString()
        assertEquals("候选人 · 招聘岗位 · 第1轮面试",fallback)
    }
    @Test fun `binding new human title still requires original description marker and rejects tampering`() {
        val content=MeetingContent.create(appointment,task,snapshot)
        val current=task+("providerContext" to mapOf("meetingContent" to content))
        val meeting=content+mapOf("meeting_start" to 1793498400L,"meeting_duration" to 1800,"meeting_link" to "https://work.weixin.qq.com/webapp/tm/SYNTHETIC_MEETING")
        assertEquals(meeting["meeting_link"],WecomMeetingRules.verify(meeting,current,appointment))
        for(change in listOf(mapOf("title" to "其他面试"),mapOf("description" to "HR预约关联:HR-other-1"),mapOf("description" to null),mapOf("description" to "prefix ${MeetingContent.marker(task)} suffix")))assertFailsWith<ZZException>{WecomMeetingRules.verify(meeting+change,current,appointment)}
    }
}
