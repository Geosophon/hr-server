package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.AgentContracts
import com.zz.platform.sd.hr.digest.AiDigestContract
import kotlin.test.*

class AiDigestContractTest {
    private val item = mapOf("candidateId" to "1", "category" to "opensource", "eventKey" to "synthetic-release-v1", "title" to "合成项目开源", "summary" to "发布可公开下载的代码", "facts" to listOf(mapOf("text" to "代码可公开下载", "quote" to "提供可公开下载的代码")), "analysis" to "便于研发评估", "scenarios" to "技术验证", "availability" to "已公开", "limitations" to "具体性能仍待评测", "score" to 80)
    @Test fun onlyInputEvidenceAndKnownCategoriesAreAccepted() {
        val output = mapOf("items" to listOf(item))
        assertEquals(1, (AiDigestContract.validate(output, AiDigestContract.sample)["items"] as List<*>).size)
        for (changed in listOf(item + ("candidateId" to "outside"), item + ("category" to "unknown"), item + ("facts" to listOf(mapOf("text" to "fabricated", "quote" to "不存在的来源原文内容"))))) assertFailsWith<ZZException> { AiDigestContract.validate(mapOf("items" to listOf(changed)), AiDigestContract.sample) }
        assertFailsWith<ZZException> { AiDigestContract.validate(mapOf("items" to listOf(item, item)), AiDigestContract.sample) }
    }
    @Test fun modelBudgetsShrinkBatchesAndSourceText() {
        val candidates = (1..5).map { mapOf<String, Any?>("id" to it.toString(), "content" to "a".repeat(16000)) }
        val input = AiDigestContract.input(emptyList<Any>(), candidates, mapOf("maxInputChars" to 8000, "maxOutputTokens" to 2500), "prompt")
        val selected = input["candidates"] as List<*>
        assertEquals(1, selected.size)
        assertTrue(com.zz.platform.sd.hr.recruitment.RecruitmentDb.encode(input).length < 8000)
        assertFailsWith<ZZException> { AiDigestContract.input(emptyList<Any>(), candidates, mapOf("maxInputChars" to 2000, "maxOutputTokens" to 256), "prompt") }
    }
    @Test fun invalidQuotationsDoNotDiscardOtherVerifiedItems() {
        val source = "At 96 bytes per passage, rescored binary codes reach an \$L\$ of 0.97 yet move 10.1 percent of passages to another theme."
        val input = AiDigestContract.sample + ("candidates" to listOf(
            mapOf("id" to "1", "content" to "合成开源项目发布了新版本，提供可公开下载的代码。"),
            mapOf("id" to "2", "content" to source)))
        val invalid = item + mapOf("candidateId" to "2", "facts" to listOf(mapOf("text" to "模型改写的事实引文", "quote" to source.replace("\$L\$", "L"))))
        val output = mapOf("items" to listOf(invalid, item))
        assertFailsWith<ZZException> { AiDigestContract.validate(output, input) }
        val result = AiDigestContract.validate(output, input, skipInvalidItems = true)
        assertEquals(listOf(item), result["items"])
        val rejected = (result["rejectedItems"] as List<*>).single() as Map<*, *>
        assertEquals("2", rejected["candidateId"])
        assertEquals("资讯事实缺少可回查的原文引文", rejected["reason"])
    }
    @Test fun rejectedItemDoesNotReserveItsCandidateAndMalformedItemsAreRecorded() {
        val invalid = item + ("facts" to listOf(mapOf("text" to "无证据", "quote" to "不存在的来源原文内容")))
        val input = AiDigestContract.sample + ("candidates" to listOf(
            mapOf("id" to "1", "content" to "合成开源项目发布了新版本，提供可公开下载的代码。"),
            mapOf("id" to "2", "content" to "第二条候选来源的原文内容"),
            mapOf("id" to "3", "content" to "第三条候选来源的原文内容")))
        val result = AiDigestContract.validate(mapOf("items" to listOf(invalid, item, 42)), input, skipInvalidItems = true)
        assertEquals(listOf(item), result["items"])
        assertEquals(2, (result["rejectedItems"] as List<*>).size)
        val repeated = AiDigestContract.validate(mapOf("items" to listOf(item, item)), input, skipInvalidItems = true)
        assertEquals(1, (repeated["items"] as List<*>).size)
        assertEquals(1, (repeated["rejectedItems"] as List<*>).size)
    }
    @Test fun batchScreeningRejectsInvalidStructureAndRetainsNoUnverifiedItems() {
        val invalid = item + ("facts" to listOf(mapOf("text" to "无法验证", "quote" to "提供可公开...的代码")))
        val result = AiDigestContract.validate(mapOf("items" to listOf(invalid)), AiDigestContract.sample, skipInvalidItems = true)
        assertTrue((result["items"] as List<*>).isEmpty())
        assertEquals(1, (result["rejectedItems"] as List<*>).size)
        assertFailsWith<ZZException> { AiDigestContract.validate(mapOf("items" to "bad"), AiDigestContract.sample, skipInvalidItems = true) }
        assertFailsWith<ZZException> { AiDigestContract.validate(mapOf("items" to emptyList<Any>(), "unknown" to true), AiDigestContract.sample, skipInvalidItems = true) }
    }
    @Test fun agentPurposeHasDedicatedPromptSampleAndValidation() {
        assertEquals("AI前沿快递", AgentContracts.names["ai_digest"])
        assertFalse(AgentContracts.prompt("ai_digest").contains("简历和对话"))
        assertTrue(AgentContracts.instructions("ai_digest", "custom").contains("quote必须"))
        AgentContracts.validate("ai_digest", mapOf("items" to listOf(item)), AgentContracts.sample("ai_digest"))
    }
}
