package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules

/** ORDER BY identifiers and keywords must come entirely from server-owned constants. */
object ApplicationSort {
    private val fields = mapOf(
        "title" to "title", "candidateName" to "candidate_name", "bindingCode" to "binding_code", "sourceType" to "source_type", "collectorName" to "collector_name",
        "state" to "t1.state", "screenState" to "screen_state", "screenScore" to "screen_score",
        "revision" to "t1.revision", "foundTime" to "t1.found_time", "gender" to "rv.gender",
        "phone" to "rv.resume_phone", "education" to "rv.education_level", "school" to "rv.school",
        "major" to "rv.major", "experience" to "rv.work_experience", "targetJob" to "rv.target_job",
        "location" to "rv.intended_location", "salaryMin" to "rv.salary_min", "salaryMax" to "rv.salary_max"
    )
    val defaultOrder = listOf("t1.update_time desc", "t1.id desc")

    fun order(value: Any?): List<String> {
        if (value == null) return defaultOrder
        if (value !is List<*> || value.size > 3) JobRules.fail("排序最多支持3个字段", 400)
        val seen = mutableSetOf<String>()
        val order = value.map { item ->
            if (item !is Map<*, *> || item.keys != setOf("field", "direction")) JobRules.fail("排序格式错误", 400)
            val field = item["field"] as? String ?: JobRules.fail("排序字段无效", 400)
            val column = fields[field] ?: JobRules.fail("排序字段无效", 400)
            if (!seen.add(field)) JobRules.fail("排序字段不能重复", 400)
            val direction = when (item["direction"]) {
                "asc" -> "asc"
                "desc" -> "desc"
                else -> JobRules.fail("排序方向无效", 400)
            }
            "$column $direction"
        }
        return order + defaultOrder
    }
}
