package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import java.math.BigDecimal
import java.time.ZoneOffset

object ResumePoolFields {
    fun stageLabel(row: Map<String, Any?>): String = InterviewFlow.label(row) ?: when(row["state"]) {
        "waiting_first" -> "待初面预约"
        "first_manual_pending" -> "待人工初面排期"
        "first_scheduled" -> "初面已预约"
        "first_active" -> "初面进行中"
        "first_evaluation" -> "初面待评价"
        "first_review" -> "初面待复核"
        "waiting_second" -> "待二面排期"
        "second_scheduled" -> "二面已预约"
        "second_evaluation" -> "二面待评价"
        "decision_pending" -> if(row["latestConclusion"]=="reserve") "储备（待HR决定）" else "待录用确认"
        else -> "—"
    }
    private val degrees = linkedMapOf(
        "secondary" to listOf("secondary", "high_school", "高中", "中专", "高中/中专", "职高"),
        "college" to listOf("college", "大专", "专科", "大学专科"),
        "bachelor" to listOf("bachelor", "本科", "大学本科", "学士"),
        "master" to listOf("master", "硕士", "硕士研究生"),
        "doctor" to listOf("doctor", "博士", "博士研究生"))
    private val labels = mapOf("secondary" to "高中/中专", "college" to "大专", "bachelor" to "本科", "master" to "硕士", "doctor" to "博士")
    internal fun educationAliases(key: String): List<String> = degrees[key].orEmpty()
    internal fun educationKey(value: String?): String? = degrees.entries.firstOrNull { value?.trim()?.lowercase() in it.value }?.key
    private fun text(row: Map<String, Any?>, vararg keys: String): String =
        keys.firstNotNullOfOrNull { (row[it] as? String)?.trim()?.takeIf(String::isNotEmpty) }.orEmpty()
    private fun history(value: Any?): List<Map<String, Any?>> = when (value) {
        null -> emptyList()
        is List<*> -> value.map { RecruitmentDb.jsonMap(it) }
        else -> RecruitmentDb.jsonList(value)
    }

    fun filters(input: Map<String, Any?>): Map<String, Any?> {
        val education = RecruitmentRules.text(input, "education", 40).lowercase()
        val aliases = if (education.isEmpty()) emptyList() else degrees[education] ?: JobRules.fail("学历筛选无效", 400)
        val range = input["screenedTimeRange"]
        if (range != null && range !is List<*>) JobRules.fail("初筛通过时间段格式无效", 400)
        val values = range as? List<*> ?: emptyList<Any?>()
        if (values.isNotEmpty() && values.size != 2) JobRules.fail("请选择初筛通过起止时间", 400)
        val times = values.map { value ->
            if (value == null || value == "") null
            else if (value is String && value.length <= 80) RecruitmentDb.instant(value)
            else JobRules.fail("初筛通过时间格式无效", 400)
        }
        val from = times.getOrNull(0)
        val to = times.getOrNull(1)
        if (from != null && to != null && from > to) JobRules.fail("初筛通过开始时间不能晚于结束时间", 400)
        fun epoch(time: java.time.LocalDateTime) = BigDecimal.valueOf(time.toEpochSecond(ZoneOffset.UTC))
            .add(BigDecimal.valueOf(time.nano.toLong(), 9))
        return mapOf("school" to RecruitmentRules.text(input, "school", 200), "major" to RecruitmentRules.text(input, "major", 200), "education" to aliases, "screenedFromEpoch" to from?.let(::epoch), "screenedToEpoch" to to?.let(::epoch))
    }

    fun display(row: Map<String, Any?>): Map<String, Any?> {
        val profile = RecruitmentDb.jsonMap(row["resumeProfile"])
        val data = RecruitmentDb.jsonMap(row["resumeData"])
        val base = RecruitmentDb.jsonMap(row["resumeBaseInfo"]).ifEmpty { RecruitmentDb.jsonMap(data["baseInfo"]) }
        val education = history(row["educationHistory"]).ifEmpty { history(data["education"]) }
        // Keep each school and major together; independent deduplication loses their correspondence.
        val studies = education.map { text(it, "school", "university", "institution") to text(it, "major", "fieldOfStudy", "specialization") }
            .filter { it.first.isNotEmpty() || it.second.isNotEmpty() }.distinct()
            .ifEmpty { listOf(
                (text(row, "primarySchool").ifEmpty { text(profile, "school") }) to
                    (text(row, "primaryMajor").ifEmpty { text(profile, "major") })) }
        val degree = row["education"]?.toString()?.trim().orEmpty()
        val degreeKey = educationKey(degree)
        val years = if (profile["studentType"] == "campus" || text(base, "studentType") in setOf("campus", "应届", "应届生")) "0年"
            else sequenceOf(base, profile).flatMap { source ->
                sequenceOf("workYears", "experienceYears", "yearsOfExperience", "workExperienceYears", "experience", "workExperience").mapNotNull { source[it] }
            }.mapNotNull(::workYears).firstOrNull() ?: "—"
        return (row - setOf("resumeProfile", "resumeData", "resumeBaseInfo", "educationHistory", "primarySchool", "primaryMajor", "latestConclusion")) + mapOf(
            "stageLabel" to stageLabel(row),
            "educationLabel" to (labels[degreeKey] ?: degree.takeUnless { it.isBlank() || it == "any" } ?: "—"),
            "schools" to studies.joinToString("、") { it.first.ifBlank { "—" } },
            "majors" to studies.joinToString("、") { it.second.ifBlank { "—" } }, "workYears" to years)
    }

    private fun workYears(value: Any): String? {
        val raw = value.toString().trim()
        if (raw in setOf("应届", "应届生", "在校生", "无工作经验")) return "0年"
        val number = Regex("^(?:工作年限[:：]?\\s*|工作经验[:：]?\\s*|从业)?(\\d+(?:\\.\\d+)?)\\s*(?:年(?:工作经验|经验|工作年限)?)?$").matchEntire(raw)?.groupValues?.get(1)?.toBigDecimalOrNull() ?: return null
        return number.takeIf { it >= BigDecimal.ZERO && it <= BigDecimal(80) }?.stripTrailingZeros()?.toPlainString()?.plus("年")
    }
}
