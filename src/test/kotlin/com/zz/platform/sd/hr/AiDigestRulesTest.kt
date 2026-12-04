package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.digest.*
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.recruitment.EmployeeNotificationLinks
import java.time.LocalDate
import kotlin.test.*

class AiDigestRulesTest {
    private fun config() = mapOf("categories" to AiDigestRules.defaults, "recipientIds" to listOf("1", "1", "2"))
    @Test fun settingsValidateCountsPromptsAndRecipients() {
        val checked = AiDigestRules.config(config())
        assertEquals(listOf("1", "2"), checked["recipientIds"])
        assertEquals(emptyList<String>(), AiDigestRules.config(config() + ("recipientIds" to emptyList<String>()), requireRecipients = false)["recipientIds"])
        val categories = AiDigestRules.defaults
        for (count in listOf(-1, 21, 1.5)) assertFailsWith<ZZException> { AiDigestRules.config(config() + ("categories" to categories.map { it + ("count" to count) })) }
        assertFailsWith<ZZException> { AiDigestRules.config(config() + ("categories" to categories.map { it + ("count" to 0) })) }
        assertFailsWith<ZZException> { AiDigestRules.config(config() + ("categories" to categories.map { it + ("prompt" to "") })) }
        assertFailsWith<ZZException> { AiDigestRules.config(config() + ("recipientIds" to emptyList<String>())) }
        assertFailsWith<ZZException> { AiDigestRules.config(config() + ("recipientIds" to (1..21).map(Int::toString))) }
    }
    @Test fun categoryQuotasAndCrossSourceEventsAreEnforced() {
        val items = listOf(
            mapOf("category" to "models", "eventKey" to "company-model-v1", "title" to "模型首次发布", "score" to 90),
            mapOf("category" to "opensource", "eventKey" to "Company Model v1", "title" to "同一模型开源", "score" to 89),
            mapOf("category" to "industry", "eventKey" to "different", "title" to "行业应用", "score" to 88))
        assertEquals(2, AiDigestRules.select(items, AiDigestRules.config(config())).size)
        val zero = config() + ("categories" to AiDigestRules.defaults.map { it + ("count" to if (it["code"] == "models") 1 else 0) })
        assertEquals(1, AiDigestRules.select(items, AiDigestRules.config(zero)).size)
    }
    @Test fun freshEventsFillQuotaBeforeSupplementalHigherScores() {
        val config = config() + ("categories" to AiDigestRules.defaults.map { it + ("count" to if (it["code"] == "models") 1 else 0) })
        val rows = listOf(mapOf("category" to "models", "eventKey" to "old", "title" to "旧事件", "score" to 100, "supplemental" to true), mapOf("category" to "models", "eventKey" to "fresh", "title" to "新事件", "score" to 70, "supplemental" to false))
        assertEquals("fresh", AiDigestRules.select(rows, AiDigestRules.config(config)).single()["eventKey"])
    }
    @Test fun notificationLinksBindTheExactDigestAndLocalWindowUsesShanghai() {
        val task = mapOf("eventType" to AiDigestRules.EVENT, "payload" to RecruitmentDb.encode(mapOf("digestId" to "9007199254740993")))
        assertEquals("https://example.com/hr/#/ai-digests/9007199254740993", EmployeeNotificationLinks.link(task, "https://example.com/hr/#/login/wecom"))
        assertEquals("2026-11-06T01:00", AiDigestRules.localTime(LocalDate.parse("2026-11-06"), 9).toString())
    }
}
