package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.offer.OfferApprovalNotificationRules as Rules
import kotlin.test.*

class OfferApprovalNotificationRulesTest {
    private val offer=mapOf<String,Any?>("id" to "9007199254740993","applicationRecordId" to "41","state" to "draft","revision" to 8,"approvalRoundId" to "51")
    private val round=mapOf<String,Any?>("id" to "51","offerId" to offer["id"],"status" to "pending","currentNode" to 1)
    private val task=mapOf<String,Any?>("id" to "61","offerId" to offer["id"],"applicationRecordId" to "41","channel" to "wecom","recipientKind" to "employee","recipientId" to "71","eventType" to Rules.PENDING,"payload" to mapOf("roundId" to "51","eventId" to "81","offerRevision" to "8","status" to "pending","node" to "1"))

    @Test fun `only the current flow event and revision may send even when a round revisits the same node`() {
        assertTrue(Rules.matches(task,offer,round,"81"))
        assertFalse(Rules.matches(task,offer,round,"82"))
        for(change in listOf(mapOf("state" to "sent"),mapOf("revision" to 9),mapOf("approvalRoundId" to "52"),mapOf("applicationRecordId" to "42"),mapOf("id" to "2")))assertFalse(Rules.matches(task,offer+change,round,"81"))
        for(change in listOf(mapOf("status" to "approved"),mapOf("currentNode" to 0),mapOf("id" to "52"),mapOf("offerId" to "2")))assertFalse(Rules.matches(task,offer,round+change,"81"))
        assertFalse(Rules.matches(task,offer,null,"81"))
        assertFalse(Rules.matches(task+("recipientKind" to "candidate"),offer,round,"81"))
        assertFalse(Rules.matches(task+("payload" to emptyMap<String,Any?>()),offer,round,null))
        assertNotEquals(Rules.dedupeKey(81,71),Rules.dedupeKey(82,71))
        assertNotEquals(Rules.dedupeKey(81,71),Rules.dedupeKey(81,72))
    }

    @Test fun `HR deployment paths and large ids survive deep links without reusing an SSO route`() {
        for(prefix in listOf("/","/hr/hr-qw/","/hr/hr-qw-test/"))assertEquals("https://example.com${prefix}#/recruitment/offers?offerId=9007199254740993",Rules.link("https://example.com${prefix}#/login/wecom",offer["id"]))
        for(entry in listOf("http://example.com/#/login/wecom","https://user:pass@example.com/#/login/wecom","https://example.com/sso/#/login/token","https://example.com/#/login/wecom?redirect=evil","https://example.com/?token=secret#/login/wecom"))assertFailsWith<ZZException>{Rules.link(entry,offer["id"])}
        assertFailsWith<ZZException>{Rules.link("https://example.com/#/login/wecom","1&redirect=evil")}
    }

    @Test fun `cards distinguish approval outcomes and contain only the trusted Offer link`() {
        val titles=Rules.events.map{Rules.card(task+("eventType" to it),"https://example.com/hr/#/login/wecom")["title"]}
        assertEquals(4,titles.distinct().size)
        val card=Rules.card(task+("payload" to mapOf("title" to "<script>secret salary</script>","url" to "https://evil.com")),"https://example.com/hr/#/login/wecom")
        assertEquals("查看详情",card["btntxt"])
        assertEquals("https://example.com/hr/#/recruitment/offers?offerId=9007199254740993",card["url"])
        assertFalse(card.toString().contains("secret"))
        assertFalse(card.toString().contains("evil.com"))
        assertFailsWith<ZZException>{Rules.card(task+("eventType" to "interview"),"https://example.com/hr/#/login/wecom")}
    }
}
