package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.core.dataset.ConditionItem
import com.zz.platform.sd.core.dataset.ConditionConfig
import org.anyline.entity.Compare

/** Query-only stages; persisted application states and transitions stay unchanged. */
object ApplicationStateFilter {
    private abstract class ConditionJson {
        @com.fasterxml.jackson.annotation.JsonProperty("var")
        abstract fun getVar_(): String
    }
    private val conditionJson = com.fasterxml.jackson.databind.ObjectMapper()
        .setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        .addMixIn(ConditionItem::class.java, ConditionJson::class.java)
    private val interviewStages = setOf(
        "waiting_interview", "interview_confirming", "interview_scheduled",
        "interview_active", "interview_evaluation", "interview_passed"
    )
    private val aliases = mapOf(
        "waiting_interview:1" to listOf("first_manual_pending", "waiting_first"),
        "interview_scheduled:1" to listOf("first_scheduled"),
        "interview_active:1" to listOf("first_active"),
        "interview_evaluation:1" to listOf("first_evaluation", "first_review"),
        "waiting_interview:2" to listOf("waiting_second"),
        "interview_scheduled:2" to listOf("second_scheduled"),
        "interview_evaluation:2" to listOf("second_evaluation")
    )
    private val legacyStates = aliases.values.flatten().toSet()

    fun options(base: List<Map<String, Any?>>, rounds: List<Int>): List<Map<String, Any?>> {
        val interviews = (listOf(1, 2, 3) + rounds).distinct().sorted().flatMap { round ->
            interviewStages.map { state ->
                mapOf("label" to InterviewFlow.label(mapOf("state" to state, "currentRoundNo" to round)),
                    "value" to "$state:$round")
            }
        }
        val labels = interviews.map { it["label"] }.toSet()
        val retained = base.filter {
            it["value"].toString().substringBefore(':') !in interviewStages &&
                it["value"] !in legacyStates && it["label"] !in labels
        }
        val stages = listOf("resume_pending", "resume_manual", "screening_pending", "screening_running", "screening_review") +
            interviews.map { it["value"].toString() } +
            listOf("decision_pending", "reserve", "offer_pending", "offer_sent", "offer_accepted", "hired",
                "offer_declined", "offer_expired", "offer_revoked", "not_hired", "closed", "withdrawn")
        val order = stages.withIndex().associate { (index, value) -> value to index }
        return (retained + interviews).sortedBy { order[it["value"].toString()] ?: Int.MAX_VALUE }
    }

    fun condition(template: ConditionItem, values: List<String>): ConditionItem {
        if (values.none { ':' in it }) return template.copy(values = values)
        val clauses = interviewStages.filterNot { it in values }.map { state ->
            "when t1.state='$state' then concat(t1.state,':',coalesce(t1.current_round_no,1))"
        } + aliases.flatMap { (stage, states) ->
            states.filterNot { it in values }.map { alias -> "when t1.state='$alias' then '$stage'" }
        }
        if (clauses.isEmpty()) return template.copy(values = values)
        val expression = "(case ${clauses.joinToString(" ")} else ${template.var_} end)"
        return template.copy(var_ = expression, values = values)
    }

    fun queryConfig(conditions: ConditionConfig) = org.anyline.data.param.ConfigBuilder.build(
        conditionJson.writeValueAsString(mapOf("conditions" to conditions))
    )

    fun roundOptions(scope: ConditionConfig): List<Int> = RecruitmentDb.db().selects(
            "select distinct t1.current_round_no from hr_application t1",
            queryConfig(scope)
        ).mapNotNull { it.getInt("current_round_no") }.filter { it > 3 }

    fun visibility(showAll:Any?=null):List<ConditionItem> = when(showAll) {
        null,false,0 -> listOf(ConditionItem(var_="t1.state",compare=Compare.NOT_IN.code,values=listOf("closed")))
        true,1 -> emptyList()
        else -> JobRules.fail("显示所有须为开关值",400)
    }

    fun normalize(value:Any?):List<String> {
        val values=when(value){null->emptyList();is String->listOf(value);is List<*>->value;else->JobRules.fail("阶段格式错误",400)}
        if(values.size>50)JobRules.fail("阶段最多选择50项",400)
        return values.flatMap { item ->
            if(item !is String||item.length>60)JobRules.fail("阶段格式错误",400)
            if (':' in item) {
                val parts = item.trim().split(':')
                if (parts.size != 2 || parts[0] !in interviewStages || parts[1].toIntOrNull() !in 1..10000)
                    JobRules.fail("阶段格式错误",400)
                return@flatMap listOf("${parts[0]}:${parts[1].toInt()}")
            }
            when(val state=item.trim()) {
                ""->emptyList()
                "screening_manual"->listOf("screening_running","screening_review")
                else->listOf(state)
            }
        }.distinct()
    }
}
