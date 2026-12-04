package com.zz.platform.sd.hr

import com.fasterxml.jackson.databind.ObjectMapper
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.ScreeningScores
import java.math.BigDecimal
import kotlin.test.*

class ScreeningScoresTest {
    private fun execution(id: String = "10", state: String = "succeeded", score: Any? = 80) = mapOf("id" to id, "kind" to "screen", "state" to state, "report" to mapOf("score" to score))
    private fun adjustment(id: String, execution: String? = "10", score: Any? = 90) = mapOf("id" to id, "eventType" to ScreeningScores.EVENT, "payload" to mapOf("screenExecutionId" to execution, "score" to score))

    @Test fun `validates zero hundred and decimal scores and rejects invalid inputs`() {
        for (score in listOf(0, 100, "89.5")) assertEquals(BigDecimal(score.toString()), ScreeningScores.score(score))
        for (score in listOf(null, "", "NaN", Double.NaN, Double.POSITIVE_INFINITY, -1, 100.1, "0.01", true, emptyMap<String,Any>()))
            assertEquals(400, assertFailsWith<ZZException> { ScreeningScores.score(score) }.code)
    }
    @Test fun `keeps original score and latest manual score including zero`() {
        val scores = ScreeningScores.summary(listOf(execution()), listOf(adjustment("11"), adjustment("12", score=0)))
        assertEquals(BigDecimal(80), scores["initialScore"])
        assertEquals(BigDecimal.ZERO, scores["finalScore"])
        assertEquals(2, (scores["history"] as List<*>).size)
    }
    @Test fun `never reuses prior execution adjustments or successful scores`() {
        val scores = ScreeningScores.summary(listOf(execution("20", "failed"), execution()), listOf(adjustment("11")))
        assertNull(scores["initialScore"]); assertNull(scores["finalScore"])
        assertEquals(1, (scores["history"] as List<*>).size)
    }
    @Test fun `new cycle invalidates prior adjustments while allowing later adjustments`() {
        for (reset in ScreeningScores.resets) {
            val events = listOf(adjustment("11"), mapOf("id" to "12", "eventType" to reset))
            assertEquals(BigDecimal(80), ScreeningScores.summary(listOf(execution()), events)["finalScore"])
            assertEquals(BigDecimal(95), ScreeningScores.summary(listOf(execution()), events + adjustment("13", score=95))["finalScore"])
        }
    }
    @Test fun `manual score can fill missing AI score and no screening execution`() {
        assertEquals(BigDecimal(90), ScreeningScores.summary(emptyList(), listOf(adjustment("1", execution=null)))["finalScore"])
        assertNull(ScreeningScores.summary(emptyList(), emptyList())["finalScore"])
        assertNull(ScreeningScores.summary(listOf(execution(score="invalid")), emptyList())["initialScore"])
        assertNull(ScreeningScores.summary(listOf(execution(score=101)), emptyList())["initialScore"])
    }
    @Test fun `locks arrangements unfinished screening and pending resume review`() {
        val app = mapOf("state" to "waiting_interview", "snapshot" to "{}")
        assertNull(ScreeningScores.lockedReason(app, emptyMap(), false))
        assertNotNull(ScreeningScores.lockedReason(app, emptyMap(), true))
        for (state in listOf("pending", "running", "retry_wait", "unknown")) assertNotNull(ScreeningScores.lockedReason(app, mapOf("screenState" to state), false))
        assertNotNull(ScreeningScores.lockedReason(app + ("snapshot" to mapOf("offlineReviewPending" to true)), emptyMap(), false))
        assertNotNull(ScreeningScores.lockedReason(app + ("state" to "resume_manual"), emptyMap(), false))
    }
    @Test fun `list projection uses exactly the shared final score expression`() {
        val config = ObjectMapper().readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
        assertEquals(ScreeningScores.finalSql() + " as screen_score", config["joins"]["cols"].single { it.asText().endsWith(" as screen_score") }.asText())
        assertEquals("初筛得分", config["columns"].single { it["field"].asText() == "screenScore" }["title"].asText())
    }
}
