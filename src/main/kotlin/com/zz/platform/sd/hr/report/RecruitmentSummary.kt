package com.zz.platform.sd.hr.report

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.ApplicationSource
import com.zz.platform.sd.hr.recruitment.InterviewFlow
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.recruitment.RecruitmentRules
import com.zz.platform.sd.hr.recruitment.ResumePoolFields
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

internal object RecruitmentSummary {
    const val MENU = "recruitmentSummary"
    val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    data class Column(val field: String, val title: String, val width: Int, val group: String? = null)
    val columns = listOf(
        Column("number", "序号", 70), Column("candidateName", "姓名", 124), Column("jobTitle", "职位", 190),
        Column("sourceDescription", "来源", 160), Column("channel", "招聘渠道", 124),
        Column("contactName", "对接人", 118), Column("gender", "性别", 76),
        Column("educationLabel", "学历", 104),
        Column("bachelorMajor", "专业", 152, "本科"), Column("bachelorSchool", "院校", 164, "本科"),
        Column("masterMajor", "专业", 152, "硕士"), Column("masterSchool", "院校", 164, "硕士"),
        Column("doctorMajor", "专业", 152, "博士"), Column("doctorSchool", "院校", 164, "博士"),
        Column("screenScore", "初筛评分", 96), Column("stageLabel", "简历进度", 160),
        Column("interviewers", "面试官", 160), Column("interviewTime", "面试时间", 164),
        Column("interviewScore", "面试评分", 96), Column("interviewResultLabel", "面试结果", 148),
        Column("offerLabel", "Offer", 106), Column("expectedStartDate", "预计入职日期", 132),
    )

    val channels = linkedMapOf("wechat" to "公众号投递", "email" to "邮箱采集", "offline" to "线下收录")
    val degrees = linkedMapOf("secondary" to "高中/中专", "college" to "大专", "bachelor" to "本科", "master" to "硕士", "doctor" to "博士")
    val offerStates = linkedMapOf("draft" to "草稿", "sent" to "待回复", "accepted" to "已接受", "declined" to "已拒绝", "expired" to "已过期", "revoked" to "已撤销")
    val interviewResults = (InterviewFlow.conclusions + "reserve").associateWith(InterviewFlow::conclusion) +
        mapOf("pending" to "待反馈", "no_show" to "未参加")
    val stages = linkedMapOf(
        "resume_pending" to "简历解析中", "resume_manual" to "简历待核对", "screening_pending" to "待初筛",
        "screening_running" to "初筛中", "screening_review" to "待初筛复核", "waiting_interview" to "待面试安排",
        "interview_confirming" to "面试待确认", "interview_scheduled" to "面试已预约", "interview_active" to "面试进行中",
        "interview_evaluation" to "面试待评价", "interview_passed" to "面试通过", "decision_pending" to "待录用确认", "reserve" to "储备（待HR决定）",
        "offer_pending" to "待发 Offer", "offer_approval_pending" to "Offer 待审批", "offer_approval_returned" to "Offer 审批退回",
        "offer_approval_rejected" to "Offer 审批驳回", "offer_sent" to "Offer 待回复", "offer_accepted" to "已接受 Offer（待入职）",
        "offer_declined" to "Offer 已拒绝", "offer_expired" to "Offer 已过期", "offer_revoked" to "Offer 已撤销",
        "hired" to "已录用", "not_hired" to "未录用", "closed" to "已关闭", "withdrawn" to "已撤回",
    )

    private val studyLevels = listOf("bachelor", "master", "doctor")
    private val degreeFields = listOf("degree", "education", "educationLevel", "qualification")
    private val majorFields = listOf("major", "fieldOfStudy", "specialization")
    private val schoolFields = listOf("school", "university", "institution")

    // SQL expressions use only column names and labels defined by the report.
    private fun literal(value: String) = "'${value.replace("'", "''")}'"
    private fun literals(values: Collection<String>) = values.joinToString(transform = ::literal)
    private fun labelSql(column: String, labels: Map<String, String>) =
        "case $column " + labels.entries.joinToString(" ") { (key, label) -> "when ${literal(key)} then ${literal(label)}" } + " end"

    private fun degreeSql(): String = "case " + degrees.entries.joinToString(" ") { (level, label) ->
        "when lower(btrim(education)) in (${literals(ResumePoolFields.educationAliases(level))}) then ${literal(label)}"
    } + " else nullif(nullif(btrim(education), ''), 'any') end"

    private fun studySortSql(level: String, fallback: String, fields: List<String>): String {
        fun studyValue(keys: List<String>) = keys.joinToString(", ", "coalesce(", ")") {
            "case when jsonb_typeof(study->'$it')='string' then nullif(btrim(study->>'$it'), '') end"
        }
        val aliases = literals(ResumePoolFields.educationAliases(level))
        return """
            (select case when count(study_value) > 0 then string_agg(coalesce(study_value, '—'), '、' order by position)
                         when lower(btrim(education)) in ($aliases) and count(*) <= 1 then nullif(btrim($fallback), '') end
             from (select ${studyValue(fields)} as study_value, position
                   from jsonb_array_elements(education_history) with ordinality as history(study, position)
                   where lower(${studyValue(degreeFields)}) in ($aliases)) as studies)
        """.trimIndent().replace("\n", " ")
    }

    private val sortFields = mapOf(
        "candidateName" to "candidate_name", "jobTitle" to "job_title", "sourceDescription" to "source_description",
        "channel" to labelSql("source_type", channels), "contactName" to "contact_name", "gender" to "gender",
        "educationLabel" to degreeSql(), "screenScore" to "screen_score",
        "stageLabel" to "array_position(array[${literals(stages.keys)}], stage)",
        "interviewers" to "interviewers", "interviewTime" to "interview_time", "interviewScore" to "interview_score",
        "interviewResultLabel" to labelSql("interview_result", interviewResults), "offerLabel" to labelSql("offer_state", offerStates),
        "expectedStartDate" to "expected_start_date", "appliedTime" to "applied_time",
    ) + studyLevels.flatMap { level ->
        listOf(
            "${level}Major" to studySortSql(level, "major", majorFields),
            "${level}School" to studySortSql(level, "school", schoolFields),
        )
    }
    val sortOptions = columns.filter { it.field in sortFields }.associate { it.field to (it.group.orEmpty() + it.title) } +
        ("appliedTime" to "投递时间")
    private val keys = setOf(
        "keyword", "candidateName", "school", "major", "jobId", "sourceDescription", "sourceType", "contactName", "education", "stage",
        "interviewerId", "interviewResult", "offerState", "appliedDateRange", "interviewDateRange", "sorts",
    )
    val queryKeys = keys + setOf("page", "pageSize", "requireConfig")

    data class Filter(val clauses: String, val values: List<Any?>, val order: String)

    fun options(values: Map<String, String>) = values.map { (value, label) -> mapOf("value" to value, "label" to label) }

    private fun order(raw: Any?): String {
        val items = (raw ?: emptyList<Any>()) as? List<*> ?: JobRules.fail("排序格式错误", 400)
        if (items.size > 3) JobRules.fail("排序最多支持3个字段", 400)
        val seen = mutableSetOf<String>()
        val specified = items.map { entry ->
            val sort = entry as? Map<*, *> ?: JobRules.fail("排序格式错误", 400)
            if (sort.keys != setOf("field", "direction")) JobRules.fail("排序格式错误", 400)
            val field = sort["field"] as? String ?: JobRules.fail("排序字段无效", 400)
            val column = sortFields[field] ?: JobRules.fail("排序字段无效", 400)
            if (!seen.add(field)) JobRules.fail("排序字段不能重复", 400)
            val direction = when (sort["direction"]) {
                "asc" -> "asc"
                "desc" -> "desc"
                else -> JobRules.fail("排序方向无效", 400)
            }
            "$column $direction nulls last"
        }
        return (specified + listOf("updated_at desc", "application_record_id desc", "appointment_id asc nulls last")).joinToString(", ")
    }

    private fun asDate(raw: Any?): LocalDate? = (raw as? String)?.takeIf { it.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")) }
        ?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.takeIf { it.year > 0 }

    fun filter(input: Map<String, Any?>): Filter {
        JobRules.rejectUnknown(input, keys)
        val clauses = mutableListOf<String>()
        val values = mutableListOf<Any?>()
        fun add(clause: String, value: Any) { clauses += clause; values += value }
        fun selections(field: String): List<Any?> {
            val raw = input[field]
            return ((raw as? List<*>) ?: listOf(raw)).filter { it != null && it != "" }.distinct()
        }
        fun matchAny(selected: List<Any>, clause: (String) -> String) {
            if (selected.isEmpty()) return
            clauses += clause(selected.joinToString { "?" })
            values.addAll(selected)
        }
        fun inColumn(column: String, selected: List<Any>) = matchAny(selected) { "$column in ($it)" }
        fun choice(field: String, column: String, allowed: Map<String, String>) {
            val selected = selections(field).map { RecruitmentRules.text(mapOf(field to it), field, 60) }.filter(String::isNotEmpty)
            if (selected.any { it !in allowed }) JobRules.fail("筛选条件无效", 400)
            inColumn(column, selected)
        }
        fun dates(field: String, column: String) {
            val raw = input[field] ?: return
            val items = raw as? List<*> ?: JobRules.fail("日期区间格式无效", 400)
            if (items.isEmpty()) return
            if (items.size != 2) JobRules.fail("请填写开始和结束日期", 400)
            val (from, to) = items.map { value ->
                if (value == null || value == "") null else asDate(value) ?: JobRules.fail("日期格式无效", 400)
            }
            if (from != null && to != null && from > to) JobRules.fail("开始日期不能晚于结束日期", 400)
            fun utc(date: LocalDate) = date.atStartOfDay(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime().toString()
            if (from != null) add("$column >= cast(? as timestamp)", utc(from))
            if (to != null) add("$column < cast(? as timestamp)", utc(to.plusDays(1)))
        }
        fun contains(expression: String) = "strpos(lower($expression), lower(cast(? as text))) > 0"
        fun textFilter(field: String, column: String, vararg aliases: String) {
            val value = RecruitmentRules.text(input, field, 120)
            if (value.isEmpty()) return
            val direct = contains(column)
            if (aliases.isEmpty()) {
                add(direct, value)
            } else {
                val study = aliases.joinToString(", ", "concat_ws(' ', ", ")") { "study->>'$it'" }
                clauses += "($direct or exists (select 1 from jsonb_array_elements(education_history) study where ${contains(study)}))"
                values.addAll(listOf(value, value))
            }
        }
        textFilter("candidateName", "candidate_name")
        textFilter("school", "school", "school", "university", "institution")
        textFilter("major", "major", "major", "fieldOfStudy", "specialization")
        // Clients that already opened the report can still submit their previous filter form.
        val keyword = RecruitmentRules.text(input, "keyword", 120)
        if (keyword.isNotEmpty()) {
            clauses += "(strpos(lower(concat_ws(' ', candidate_name, job_title, school, major)), lower(cast(? as text))) > 0 or exists (select 1 from jsonb_array_elements(education_history) study where strpos(lower(concat_ws(' ', study->>'school', study->>'university', study->>'institution', study->>'major', study->>'fieldOfStudy', study->>'specialization')), lower(cast(? as text))) > 0))"
            values.addAll(listOf(keyword, keyword))
        }
        inColumn("job_id", selections("jobId").map { JobRules.positiveId(it, "职位") })
        inColumn("source_description", selections("sourceDescription").map {
            RecruitmentRules.text(mapOf("sourceDescription" to it), "sourceDescription", 200)
        }.filter(String::isNotEmpty))
        inColumn("source_type", selections("sourceType").mapNotNull(ApplicationSource::filter))
        val contactNames = selections("contactName").map {
            RecruitmentRules.text(mapOf("contactName" to it), "contactName", 200)
        }.filter(String::isNotEmpty)
        inColumn("contact_name", contactNames)
        val education = selections("education").flatMap {
            val selected = RecruitmentRules.text(mapOf("education" to it), "education", 40)
            if (selected.isEmpty()) emptyList()
            else ResumePoolFields.educationAliases(selected).also { aliases ->
                if (aliases.isEmpty()) JobRules.fail("学历筛选无效", 400)
            }
        }
        inColumn("lower(btrim(education))", education.distinct())
        choice("stage", "stage", stages)
        matchAny(selections("interviewerId").map { JobRules.positiveId(it, "面试官") }) {
            "interviewer_ids && array[$it]::bigint[]"
        }
        choice("interviewResult", "interview_result", interviewResults)
        choice("offerState", "offer_state", offerStates + ("none" to "暂无 Offer"))
        dates("appliedDateRange", "applied_time")
        dates("interviewDateRange", "interview_time")
        return Filter(clauses.joinToString(" and ").ifEmpty { "true" }, values, order(input["sorts"]))
    }

    fun display(raw: Map<String, Any?>, number: Long): Map<String, Any?> {
        val history = RecruitmentDb.jsonList(raw["educationHistory"])
        val key = ResumePoolFields.educationKey(raw["education"]?.toString())
        fun text(record: Map<String, Any?>, keys: List<String>) = keys.firstNotNullOfOrNull {
            (record[it] as? String)?.trim()?.takeIf(String::isNotEmpty)
        }.orEmpty()
        val education = studyLevels.flatMap { level ->
            val studies = history.filter { ResumePoolFields.educationKey(text(it, degreeFields)) == level }
            val major = studies.map { text(it, majorFields) }
            val school = studies.map { text(it, schoolFields) }
            fun describe(values: List<String>, fallback: String): String? = when {
                values.any(String::isNotEmpty) -> values.joinToString("、") { it.ifBlank { "—" } }
                key == level && (studies.size <= 1) -> text(raw, listOf(fallback)).takeIf(String::isNotEmpty)
                else -> null
            }
            listOf("${level}Major" to describe(major, "major"), "${level}School" to describe(school, "school"))
        }
        val visible = columns.associate { it.field to raw[it.field] }
        val stageLabel = ResumePoolFields.stageLabel(raw).takeUnless { it == "—" } ?: stages[raw["stage"]]
        return visible + education + mapOf(
            "id" to "${raw["applicationRecordId"]}:${raw["appointmentId"] ?: "application"}", "number" to number,
            "channel" to channels[raw["sourceType"]], "educationLabel" to (degrees[key] ?: raw["education"]?.takeUnless { it == "any" }),
            "stageLabel" to stageLabel, "interviewResultLabel" to interviewResults[raw["interviewResult"]],
            "offerLabel" to offerStates[raw["offerState"]], "expectedStartDate" to asDate(raw["expectedStartDate"])?.toString(),
        )
    }
}
