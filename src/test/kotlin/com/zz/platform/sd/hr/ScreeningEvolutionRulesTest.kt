package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import java.math.BigDecimal
import java.time.LocalDateTime
import kotlin.test.*

class ScreeningEvolutionRulesTest {
    private val config = ScreeningEvolutionRules.config(emptyMap())

    @Test fun `night window boundaries and monday schedule use Shanghai time`() {
        val before = LocalDateTime.parse("2026-11-29T15:59:59")
        val midnight = LocalDateTime.parse("2026-11-29T16:00:00")
        val end = LocalDateTime.parse("2026-11-29T22:00:00")
        assertFalse(ScreeningEvolutionRules.inWindow(config, before))
        assertTrue(ScreeningEvolutionRules.inWindow(config, midnight))
        assertTrue(ScreeningEvolutionRules.inWindow(config, end.minusNanos(1)))
        assertFalse(ScreeningEvolutionRules.inWindow(config, end))
        assertEquals(midnight, ScreeningEvolutionRules.nextWindow(config, before))
        assertEquals(midnight.plusDays(1), ScreeningEvolutionRules.nextWindow(config, end))
        assertEquals(LocalDateTime.parse("2026-11-29T19:00:00"), ScreeningEvolutionRules.nextDue(config, before))
        assertEquals(LocalDateTime.parse("2026-12-06T19:00:00"), ScreeningEvolutionRules.nextDue(config, LocalDateTime.parse("2026-11-29T19:00:00")))
        assertFails { ScreeningEvolutionRules.config(mapOf("hour" to 9)) }
        assertFails { ScreeningEvolutionRules.config(mapOf("windowStart" to 4, "hour" to 3)) }
    }

    @Test fun `score normalization requires an explicit scale and preserves zero`() {
        assertEquals(BigDecimal("80"), ScreeningEvolutionRules.normalizedScore(8, 10))
        assertEquals(BigDecimal("80"), ScreeningEvolutionRules.normalizedScore(80, 100))
        assertEquals(BigDecimal("8"), ScreeningEvolutionRules.normalizedScore(8, 100))
        assertEquals(BigDecimal.ZERO, ScreeningEvolutionRules.normalizedScore(0, 100))
        assertNull(ScreeningEvolutionRules.normalizedScore(8, null))
        assertNull(ScreeningEvolutionRules.normalizedScore("NaN", 100))
        assertNull(ScreeningEvolutionRules.normalizedScore(11, 10))
        val base = mapOf("eligible" to true, "conclusion" to "pass", "screenScore" to 79.9, "interviewScore" to 80)
        assertTrue(ScreeningEvolutionRules.lowPositive(base, config))
        assertFalse(ScreeningEvolutionRules.lowPositive(base + ("screenScore" to 80), config))
        assertFalse(ScreeningEvolutionRules.lowPositive(base + ("interviewScore" to 79.9), config))
        assertFalse(ScreeningEvolutionRules.lowPositive(base + ("conclusion" to "reject"), config))
    }

    private fun report(score: Int, recommendation: String = "recommend_review") = mapOf("score" to score, "recommendation" to recommendation)
    private fun pairs(): List<Map<String, Any?>> = listOf("low", "high", "negative", "outside").flatMap { role ->
        (1..3).map { index ->
            val original = when (role) { "low" -> 70; "negative" -> 50; else -> 85 }
            val candidate = if (role == "low" && index == 1) 80 else original
            mapOf("caseId" to "$role$index", "role" to role, "before" to List(2) { report(original) }, "after" to List(2) { report(candidate) })
        }
    }

    @Test fun `paired metrics require improvement and protect negative and outside controls`() {
        assertEquals(true, ScreeningEvolutionRules.metrics(pairs(), config)["valid"])
        val negative = pairs().map { if (it["caseId"] == "negative1") it + ("after" to List(2) { report(80, "recommend_pass") }) else it }
        assertEquals(false, ScreeningEvolutionRules.metrics(negative, config)["valid"])
        val outside = pairs().map { if (it["caseId"] == "outside1") it + ("after" to List(2) { report(91) }) else it }
        assertEquals(false, ScreeningEvolutionRules.metrics(outside, config)["valid"])
        val incomplete = pairs().map { if (it["caseId"] == "low1") it + ("after" to listOf(report(80))) else it }
        assertEquals(false, ScreeningEvolutionRules.metrics(incomplete, config)["valid"])
        assertEquals(false, ScreeningEvolutionRules.metrics(pairs().filter { it["caseId"] != "outside1" }, config)["valid"])
    }

    private fun analysis(): Pair<Map<String, Any?>, Map<String, Any?>> {
        val cases = (1..3).map { index -> mapOf("caseId" to "$index", "candidateId" to "$index", "jobId" to "10",
            "input" to mapOf("resume" to mapOf("projects" to listOf(mapOf("description" to "设计SQL索引优化查询")))),
            "interview" to mapOf("content" to "能够解释查询计划")) }
        val evidence = mapOf("path" to "/input/resume/projects/0/description", "quote" to "SQL索引")
        val findings = cases.map { mapOf("caseId" to it["caseId"], "category" to "undervalued_project", "reason" to "已有项目实践被低估", "evidence" to listOf(evidence)) }
        val rule = mapOf("jobId" to "10", "category" to "undervalued_project", "text" to "结合简历中明确描述的索引优化实践评价数据库能力。",
            "supportCaseIds" to listOf("1", "2", "3"), "evidence" to cases.map { evidence + ("caseId" to it["caseId"]) })
        return mapOf("cases" to cases) to mapOf("findings" to findings, "rules" to listOf(rule))
    }

    @Test fun `rules require independent candidate evidence from the original resume`() {
        val (input, output) = analysis()
        val validated = ScreeningEvolutionContract.validate(output, input, 3)
        val prompt = ScreeningEvolutionContract.candidate("人工规则", validated)
        assertTrue(prompt.contains("jobId"))
        assertEquals(1, Regex("<screening_evolution_rules>").findAll(ScreeningEvolutionContract.candidate(prompt, validated)).count())
        val rules = RecruitmentDb.jsonList(RecruitmentDb.encode(output["rules"]))
        val invalidRule = rules.single() + ("evidence" to (1..3).map { mapOf("caseId" to "$it", "path" to "/interview/content", "quote" to "查询计划") })
        assertFails { ScreeningEvolutionContract.validate(output + ("rules" to listOf(invalidRule)), input, 3) }
        val duplicates = RecruitmentDb.jsonList(RecruitmentDb.encode(input["cases"])).map { it + ("candidateId" to "1") }
        assertFails { ScreeningEvolutionContract.validate(output, mapOf("cases" to duplicates), 3) }
        val fakeQuote = rules.single() + ("evidence" to (1..3).map { mapOf("caseId" to "$it", "path" to "/input/resume/projects/0/description", "quote" to "不存在的证据") })
        assertFails { ScreeningEvolutionContract.validate(output + ("rules" to listOf(fakeQuote)), input, 3) }
    }

    @Test fun `analysis data removes names and contacts before requesting shared guidance`() {
        val value = mapOf("name" to "合成人员", "text" to "合成人员 电话13812345678 邮箱test@example.com", "phone" to "13812345678")
        val text = RecruitmentDb.encode(ScreeningEvolutionContract.anonymize(value, listOf("合成人员")))
        assertFalse(text.contains("合成人员"))
        assertFalse(text.contains("13812345678"))
        assertFalse(text.contains("test@example.com"))
    }
}
