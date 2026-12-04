package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.interviewer.ConfirmationRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import java.time.LocalDateTime
import kotlin.test.*

class OfflineConfirmationRulesTest {
    @Test fun `only exact staff additions may extend the original ranges`() {
        val range=ConfirmationRules.selection(mapOf("startAt" to "2026-10-28T10:00:00+08:00","durationMinutes" to 40))
        val added=ConfirmationRules.selection(mapOf("startAt" to "2026-11-05T20:00:00+08:00","durationMinutes" to 40))
        assertEquals(listOf(added),ConfirmationRules.additionalStaffSlots(listOf(range),listOf(range,added)))
        assertEquals(listOf(added),ConfirmationRules.additionalStaffSlots(emptyList(),listOf(added)))
        val facts=mapOf("staffAddedSlots" to listOf(ConfirmationRules.slot(added)))
        assertTrue(ConfirmationRules.isStaffAddedSlot(facts,added))
        assertFalse(ConfirmationRules.isStaffAddedSlot(facts,range))
        assertFalse(ConfirmationRules.isStaffAddedSlot(facts,added.copy(end=added.end.plusMinutes(1))))
        assertFalse(ConfirmationRules.isStaffAddedSlot(emptyMap(),added))
    }
    private val now=LocalDateTime.of(2026,10,16,8,0)
    private val actor=RecruitmentDb.Actor(123,"登记HR","employee")
    private val communication=mapOf("channel" to "phone","communicatedAt" to "2026-10-16T15:00:00+08:00","note" to "已约好")
    @Test fun `offline facts use real operator and require each consenting party`() {
        val details=ConfirmationRules.communications(mapOf("staff" to communication,"candidate" to communication),"both",actor,now)
        assertEquals(setOf("staff","candidate"),details.keys)
        assertEquals("123",details["staff"]!!["actorId"])
        assertEquals("hr_offline",details["candidate"]!!["source"])
        assertEquals("2026-10-16T07:00Z",details["candidate"]!!["communicatedAt"])
        assertFailsWith<ZZException>{ConfirmationRules.communications(mapOf("staff" to communication),"both",actor,now)}
        assertFailsWith<ZZException>{ConfirmationRules.communications(mapOf("candidate" to communication+mapOf("actorId" to 1)),"candidate",actor,now)}
        assertFailsWith<ZZException>{ConfirmationRules.communications(mapOf("candidate" to communication+mapOf("communicatedAt" to "2026-10-16T08:01:00Z")),"candidate",actor,now)}
        assertFailsWith<ZZException>{ConfirmationRules.communications(mapOf("candidate" to communication+mapOf("channel" to "other","note" to "")),"candidate",actor,now)}
    }
    @Test fun `consent belongs to the exact interval and public projection excludes notes and operator`() {
        val first=ConfirmationRules.selection(mapOf("startAt" to "2026-10-17T09:00:00+08:00","durationMinutes" to 30))
        val longer=ConfirmationRules.selection(mapOf("startAt" to "2026-10-17T01:00:00Z","durationMinutes" to 45))
        assertNotEquals(first,longer)
        assertEquals(first,ConfirmationRules.interval(ConfirmationRules.slot(first)))
        val details=mapOf("candidate" to (ConfirmationRules.slot(first)+communication+mapOf("actorName" to "内部姓名")))
        assertEquals(setOf("startAt","endAt"),ConfirmationRules.publicCandidate(details)!!.keys)
        assertFailsWith<ZZException>{ConfirmationRules.selection(mapOf("startAt" to "2026-10-17T01:00:00Z","durationMinutes" to 0))}
        assertFailsWith<ZZException>{ConfirmationRules.selections(listOf(mapOf("startAt" to "2026-10-17T01:00:00Z","durationMinutes" to 30),mapOf("startAt" to "2026-10-17T01:00:00Z","durationMinutes" to 30)))}
    }
    @Test fun `retry signatures are independent of object key order and ID representation`() {
        val first=mapOf("id" to 123L,"expectedRevision" to 1,"communications" to mapOf("candidate" to communication))
        val same=mapOf("communications" to mapOf("candidate" to communication.toSortedMap()),"expectedRevision" to "1","id" to "123")
        assertEquals(ConfirmationRules.signature(first),ConfirmationRules.signature(same))
        assertNotEquals(ConfirmationRules.signature(first),ConfirmationRules.signature(first+mapOf("expectedRevision" to 2)))
    }
}
