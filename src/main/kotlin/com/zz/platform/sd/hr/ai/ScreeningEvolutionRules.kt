package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import java.math.BigDecimal
import java.time.*

/** All persisted dates are UTC. Only schedule calculations use the configured business zone. */
object ScreeningEvolutionRules {
    internal var clock: Clock = Clock.systemUTC()
    fun now(): LocalDateTime = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC)
    val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    val defaults: Map<String, Any?> = linkedMapOf(
        "enabled" to false, "autoPublish" to true, "weekday" to 1, "hour" to 3,
        "windowStart" to 0, "windowEnd" to 6, "screenThreshold" to 80,
        "interviewThreshold" to 80, "minSupport" to 3, "sampleLimit" to 40, "callBudget" to 200
    )
    val activeStates = setOf("collecting", "analysing", "validating", "publishing")

    fun config(input: Map<String, Any?>): Map<String, Any?> {
        JobRules.rejectUnknown(input, defaults.keys)
        val value = defaults + input
        for (key in listOf("enabled", "autoPublish"))
            if (value[key] !is Boolean) JobRules.fail("请选择有效的开关状态", 400)
        val result = value.toMutableMap()
        val bounds = mapOf("weekday" to (1..7), "hour" to (0..5), "windowStart" to (0..5),
            "windowEnd" to (1..6), "screenThreshold" to (1..100), "interviewThreshold" to (1..100),
            "minSupport" to (3..40), "sampleLimit" to (3..40), "callBudget" to (1..2000))
        for ((key, range) in bounds) result[key] = JobRules.integer(value[key], key, range.first, range.last)
        if (number(result, "windowStart") >= number(result, "windowEnd") ||
            number(result, "hour") !in number(result, "windowStart") until number(result, "windowEnd"))
            JobRules.fail("执行时间须位于00:00–06:00内配置的夜间窗口", 400)
        if (number(result, "sampleLimit") < number(result, "minSupport"))
            JobRules.fail("分析量须达到最低支持人数", 400)
        return result
    }

    fun number(config: Map<String, Any?>, key: String) = config.getValue(key).toString().toInt()
    private fun local(now: LocalDateTime) = now.atOffset(ZoneOffset.UTC).atZoneSameInstant(zone)
    private fun utc(time: ZonedDateTime) = time.withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime()
    fun inWindow(config: Map<String, Any?>, now: LocalDateTime): Boolean =
        local(now).hour in number(config, "windowStart") until number(config, "windowEnd")

    fun nextWindow(config: Map<String, Any?>, now: LocalDateTime): LocalDateTime {
        if (inWindow(config, now)) return now
        val time = local(now)
        val start = time.toLocalDate().atTime(number(config, "windowStart"), 0).atZone(zone)
        return utc(if (time < start) start else start.plusDays(1))
    }

    fun windowEnd(config: Map<String, Any?>, now: LocalDateTime): LocalDateTime =
        utc(local(now).toLocalDate().atTime(number(config, "windowEnd"), 0).atZone(zone))

    fun nextDue(config: Map<String, Any?>, now: LocalDateTime): LocalDateTime {
        val current = local(now)
        var due = current.toLocalDate().atTime(number(config, "hour"), 0).atZone(zone)
        val days = Math.floorMod(number(config, "weekday") - due.dayOfWeek.value, 7)
        due = due.plusDays(days.toLong())
        if (due <= current) due = due.plusWeeks(1)
        return utc(due)
    }

    fun normalizedScore(value: Any?, scale: Int?): BigDecimal? {
        if (scale !in setOf(10, 100) || value !is Number && value !is String) return null
        val score = value.toString().takeIf { it.length <= 40 }?.toBigDecimalOrNull() ?: return null
        if (score < BigDecimal.ZERO || score > BigDecimal(scale!!)) return null
        return if (scale == 10) score.multiply(BigDecimal.TEN) else score
    }

    fun lowPositive(snapshot: Map<String, Any?>, config: Map<String, Any?>): Boolean {
        val screen = normalizedScore(snapshot["screenScore"], 100) ?: return false
        val interview = normalizedScore(snapshot["interviewScore"], 100) ?: return false
        return snapshot["eligible"] == true && snapshot["conclusion"] in setOf("pass", "next_round") &&
            screen < BigDecimal(number(config, "screenThreshold")) && interview >= BigDecimal(number(config, "interviewThreshold"))
    }

    fun fingerprint(value: Any?): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(RecruitmentDb.encode(value).toByteArray()).joinToString("") { "%02x".format(it) }

    /** Each row represents one sample and model, with exactly two paired runs on each side. */
    fun metrics(rows: List<Map<String, Any?>>, config: Map<String, Any?>): Map<String, Any?> {
        val issues = mutableListOf<String>()
        val details = mutableListOf<Map<String, Any?>>()
        val threshold = number(config, "screenThreshold").toDouble()
        var improved = 0
        for (row in rows) {
            val before = RecruitmentDb.jsonList(RecruitmentDb.encode(row["before"]))
            val after = RecruitmentDb.jsonList(RecruitmentDb.encode(row["after"]))
            val scoresBefore = before.mapNotNull { normalizedScore(it["score"], 100)?.toDouble() }
            val scoresAfter = after.mapNotNull { normalizedScore(it["score"], 100)?.toDouble() }
            if (scoresBefore.size != 2 || scoresAfter.size != 2) {
                issues += "${row["caseId"]}缺少完整的两次配对评分"
                continue
            }
            val original = scoresBefore.average()
            val candidate = scoresAfter.average()
            val newlyRecommended = before.zip(after).any { (a, b) -> a["recommendation"] != "recommend_pass" && b["recommendation"] == "recommend_pass" }
            val degradedRecommendation = before.zip(after).any { (a, b) ->
                b["recommendation"] !in setOf("recommend_pass", "recommend_review") ||
                    a["recommendation"] == "recommend_pass" && b["recommendation"] != "recommend_pass"
            }
            val valid = when (row["role"]) {
                "low" -> {
                    if (original < threshold && candidate >= threshold) improved++
                    candidate >= original && !degradedRecommendation
                }
                "high" -> candidate >= threshold && !degradedRecommendation
                "negative" -> !(original < threshold && candidate >= threshold) && !newlyRecommended && candidate - original <= 5
                "outside" -> kotlin.math.abs(candidate - original) <= 5 && before.zip(after).all { (a, b) -> a["recommendation"] == b["recommendation"] }
                else -> false
            }
            if (!valid) issues += "${row["caseId"]}未通过${row["role"]}组回测"
            details += mapOf("caseId" to row["caseId"], "role" to row["role"], "before" to original, "after" to candidate, "valid" to valid)
        }
        for (role in listOf("low", "high", "negative", "outside"))
            if (rows.count { it["role"] == role } < 3) issues += "$role 组至少需要3名独立候选人"
        if (improved < 1) issues += "低分通过组尚无候选人跨越初筛门槛"
        return mapOf("valid" to issues.isEmpty(), "improved" to improved, "issues" to issues, "details" to details)
    }
}
