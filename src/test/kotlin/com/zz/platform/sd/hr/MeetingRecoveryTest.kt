package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.MeetingRecovery
import java.time.LocalDateTime
import kotlin.test.*

class MeetingRecoveryTest {
    private val task:Map<String,Any?> = mapOf("provider" to "wecom","operation" to "create","state" to "unknown","externalMeetingId" to "existing_123",
        "providerContext" to mapOf("meetingWindow" to mapOf("start" to 123L,"duration" to 1800)))

    @Test fun `only acknowledged WeCom create tasks can recover automatically`() {
        assertTrue(MeetingRecovery.active(task))
        for(change in listOf(mapOf("externalMeetingId" to null),mapOf("externalMeetingId" to ""),mapOf("externalMeetingId" to "../other"),mapOf("operation" to "cancel"),mapOf("provider" to "tencent"),mapOf("state" to "pending"),mapOf("state" to "ready"),mapOf("state" to "cancelled")))assertFalse(MeetingRecovery.active(task+change),change.toString())
        assertTrue(MeetingRecovery.active(task+("state" to "running")))
    }
    @Test fun `leases and retry deadlines prevent repeated detail queries`() {
        val now=LocalDateTime.parse("2026-10-21T05:00:00")
        assertTrue(MeetingRecovery.due(task,now))
        assertFalse(MeetingRecovery.due(task+("leaseUntil" to (now.plusSeconds(10).toString()+"Z")),now))
        assertTrue(MeetingRecovery.due(task+("leaseUntil" to (now.toString()+"Z")),now))
        assertFalse(MeetingRecovery.due(task+("state" to "ready"),now))
    }
    @Test fun `temporary failures keep the receipt and window but stop after a bounded budget`() {
        var current=task
        val window=(task["providerContext"] as Map<*,*>)["meetingWindow"]
        for(failure in 1..MeetingRecovery.LIMIT){
            val context=MeetingRecovery.failureContext(current)
            current=current+("providerContext" to context)
            assertEquals(failure,MeetingRecovery.failures(current))
            assertEquals(window,context["meetingWindow"])
            assertEquals("existing_123",current["externalMeetingId"])
            assertEquals(failure<MeetingRecovery.LIMIT,MeetingRecovery.active(current))
        }
        assertEquals(listOf(10L,20L,40L,60L,120L,120L),(1..6).map{MeetingRecovery.delaySeconds(it)})
    }
    @Test fun `validation failure stops automatic recovery and public state hides provider credentials`() {
        val stopped=task+("providerContext" to MeetingRecovery.failureContext(task,true))
        assertFalse(MeetingRecovery.active(stopped))
        val public=MeetingRecovery.public(stopped)
        assertEquals(setOf("active","nextAt","failures","limit"),public.keys)
        assertEquals(false,public["active"])
        assertEquals(1,public["failures"])
    }
}
