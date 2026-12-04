package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component

@Component
class ScreeningEvolutionSamples {
    private val source = """
        select r.id as result_id,r.application_record_id,r.appointment_id,r.score as interview_score,
          r.conclusion,r.source_type,r.submitted_at,r.content,a.candidate_id,
          x.id as screen_execution_id,x.report::text as screen_report,x.payload::text as screen_payload,
          s.input::text as screen_input,s.agent_version_id,s.prompt_snapshot,
          exists(select 1 from hr_interview_result later where later.tenant_id=r.tenant_id
            and later.application_id=r.application_id and later.application_record_id=r.application_record_id
            and later.conclusion='reject' and (later.submitted_at,later.id)>(r.submitted_at,r.id)) as later_reject,
          (select jsonb_agg(jsonb_build_object('id',e.id::text,'score',e.score,'content',e.content,'recommendation',e.recommendation,'details',e.evaluation_details) order by e.id)
            from hr_evaluation e where e.tenant_id=r.tenant_id and e.application_id=r.application_id
              and e.appointment_id=r.appointment_id and e.state='submitted')::text as evaluations,
          (select jsonb_agg(jsonb_build_object('id',ev.id::text,'reason',ev.reason,'payload',ev.payload) order by ev.id)
            from hr_application_event ev where ev.tenant_id=r.tenant_id and ev.application_id=r.application_id
              and ev.application_record_id=r.application_record_id and ev.event_type='screen_score_adjusted'
              and ev.payload->>'screenExecutionId'=x.id::text)::text as adjustments
        from hr_interview_result r
        join hr_application a on a.tenant_id=r.tenant_id and a.application_id=r.application_id and a.id=r.application_record_id
        join hr_appointment ap on ap.tenant_id=r.tenant_id and ap.application_id=r.application_id and ap.id=r.appointment_id
        left join lateral (
          select e.* from hr_ai_execution e where e.tenant_id=r.tenant_id and e.application_id=r.application_id
            and e.application_record_id=r.application_record_id and e.kind='screen'
            and e.state in ('succeeded','needs_review') and e.update_time<=ap.start_at
            and not exists(select 1 from hr_application_event reset where reset.tenant_id=e.tenant_id
              and reset.application_id=e.application_id and reset.application_record_id=e.application_record_id
              and reset.event_type in ('screen_requested','recommended_job_selected','offline_withdrawn')
              and reset.found_time>e.found_time and reset.found_time<=ap.start_at)
          order by e.found_time desc,e.id desc limit 1
        ) x on true
        left join lateral (
          select c.* from hr_agent_step_execution c where c.tenant_id=x.tenant_id and c.application_id=x.application_id
            and c.parent_execution_id=x.id and c.kind='screen' and c.attempt=x.attempts and c.state='succeeded'
          order by c.id desc limit 1
        ) s on true
    """.trimIndent()

    fun read(db: AnylineService<*>, resultId: Long): Map<String, Any?>? = RecruitmentDb.query(db,
        source + " where r.tenant_id=? and r.application_id=? and r.id=?", RecruitmentDb.scope + resultId)
        .firstOrNull()?.let { snapshot(it) }

    fun collect(db: AnylineService<*>, run: Map<String, Any?>): Boolean {
        val rows = RecruitmentDb.query(db, source + """
            where r.tenant_id=? and r.application_id=? and (r.submitted_at,r.id)>(?,?) and r.submitted_at<=?
            order by r.submitted_at,r.id limit 100
        """, RecruitmentDb.scope + listOf(RecruitmentDb.instant(run["cursorAt"]), run["cursorId"].toString().toLong(), RecruitmentDb.instant(run["cutoffAt"])))
        for (row in rows) {
            val data = snapshot(row)
            val result = JobRules.positiveId(row["resultId"])
            val old = RecruitmentDb.query(db, "select id from hr_screening_evolution_case where tenant_id=? and application_id=? and agent_id=? and result_id=?",
                RecruitmentDb.scope + listOf(run["agentId"], result)).firstOrNull()
            val changes = mapOf("snapshot" to RecruitmentDb.encode(data), "fingerprint" to ScreeningEvolutionRules.fingerprint(data),
                "screenExecutionId" to row["screenExecutionId"]?.let { JobRules.positiveId(it) }, "jobId" to data["jobId"]?.let { JobRules.positiveId(it) })
            if (old == null) RecruitmentDb.insert(db, "hr_screening_evolution_case", changes + mapOf(
                "agentId" to run["agentId"], "candidateId" to row["candidateId"], "applicationRecordId" to row["applicationRecordId"], "resultId" to result), RecruitmentDb.system)
            else RecruitmentDb.update(db, "hr_screening_evolution_case", JobRules.positiveId(old["id"]), changes, RecruitmentDb.system)
        }
        rows.lastOrNull()?.let { RecruitmentDb.update(db, "hr_screening_evolution_run", JobRules.positiveId(run["id"]),
            mapOf("cursorAt" to RecruitmentDb.instant(it["submittedAt"]), "cursorId" to it["resultId"]), RecruitmentDb.system) }
        return rows.size < 100
    }

    private fun snapshot(row: Map<String, Any?>): Map<String, Any?> {
        val payload = RecruitmentDb.jsonMap(row["screenPayload"])
        val input = RecruitmentDb.jsonMap(row["screenInput"])
        val job = RecruitmentDb.jsonMap(input["job"])
        val context = RecruitmentDb.jsonMap(job["_internalContext"])
        val jobId = context["jobId"]?.toString()?.toLongOrNull()?.takeIf { it > 0 }?.toString()
        val report = RecruitmentDb.jsonMap(row["screenReport"])
        val binding = RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(payload["agentBinding"])["versions"])["screen"]
        val issues = mutableListOf<String>()
        if (row["sourceType"] !in setOf("evaluation", "team_evaluation")) issues += "仅有AI反馈"
        if (row["conclusion"] !in setOf("pass", "next_round", "reject")) issues += "正式结论待核实"
        if (row["laterReject"] == true && row["conclusion"] != "reject") issues += "后续出现拒绝结论"
        if (ScreeningEvolutionRules.normalizedScore(row["interviewScore"], 100) == null) issues += "缺少有效面试分"
        if (ScreeningEvolutionRules.normalizedScore(report["score"], 100) == null) issues += "缺少AI原始分"
        if (input["resume"] == null || jobId == null || row["agentVersionId"] == null || binding.toString() != row["agentVersionId"].toString())
            issues += "初筛输入或岗位版本关联待核实"
        return linkedMapOf("resultId" to row["resultId"], "candidateId" to row["candidateId"],
            "applicationRecordId" to row["applicationRecordId"], "screenExecutionId" to row["screenExecutionId"],
            "agentVersionId" to row["agentVersionId"], "jobId" to jobId, "jobVersionId" to context["jobVersionId"],
            "submittedAt" to row["submittedAt"], "sourceType" to row["sourceType"],
            "screenScore" to report["score"], "interviewScore" to row["interviewScore"], "scoreScale" to 100,
            "conclusion" to row["conclusion"], "input" to input, "screenReport" to report,
            "interview" to mapOf("content" to row["content"], "evaluations" to RecruitmentDb.jsonList(row["evaluations"])),
            "adjustments" to RecruitmentDb.jsonList(row["adjustments"]), "eligible" to issues.isEmpty(), "issues" to issues)
    }

    fun select(db: AnylineService<*>, run: Map<String, Any?>, config: Map<String, Any?>): List<Map<String, Any?>> {
        // Previously analysed candidates can support later rules, but are never validation candidates.
        val rows = RecruitmentDb.query(db, """
            select distinct on (c.candidate_id) c.*,exists(select 1 from hr_screening_evolution_case trained
              where trained.tenant_id=c.tenant_id and trained.application_id=c.application_id
                and trained.candidate_id=c.candidate_id and trained.training_used=true) as ever_trained
            from hr_screening_evolution_case c
            where c.tenant_id=? and c.application_id=? and c.agent_id=? and c.snapshot->>'eligible'='true'
            order by c.candidate_id,c.update_time desc,c.id desc limit 2000
        """, RecruitmentDb.scope + run["agentId"]).map { it + ("snapshot" to RecruitmentDb.jsonMap(it["snapshot"])) }
        val threshold = ScreeningEvolutionRules.number(config, "interviewThreshold").toBigDecimal()
        val positive = rows.filter { row -> val s = RecruitmentDb.jsonMap(row["snapshot"])
            s["conclusion"] in setOf("pass", "next_round") && (ScreeningEvolutionRules.normalizedScore(s["interviewScore"], 100) ?: java.math.BigDecimal.ZERO) >= threshold }
        for ((job, group) in positive.groupBy { it["jobId"].toString() }) {
            val low = group.filter { ScreeningEvolutionRules.lowPositive(RecruitmentDb.jsonMap(it["snapshot"]), config) }
            val validationLow = low.filter { it["everTrained"] != true }.take(3)
            val training = low.filter { it !in validationLow }
            val high = group.filter { it !in low && it["everTrained"] != true }
            val negative = rows.filter { it["jobId"].toString() == job && it["everTrained"] != true && RecruitmentDb.jsonMap(it["snapshot"])["conclusion"] == "reject" }
            val outside = rows.filter { it["jobId"].toString() != job && it["everTrained"] != true }
            val minimum = ScreeningEvolutionRules.number(config, "minSupport")
            if (validationLow.size < 3 || training.size < minimum || high.size < 3 || negative.size < 3 || outside.size < 3) continue
            return training.take(ScreeningEvolutionRules.number(config, "sampleLimit")).map { it + ("role" to "training") } +
                validationLow.map { it + ("role" to "low") } + high.take(3).map { it + ("role" to "high") } +
                negative.take(3).map { it + ("role" to "negative") } + outside.take(3).map { it + ("role" to "outside") }
        }
        // Reports still explain low-score successes while independent validation data accumulates.
        return positive.filter { ScreeningEvolutionRules.lowPositive(RecruitmentDb.jsonMap(it["snapshot"]), config) }
            .take(ScreeningEvolutionRules.number(config, "sampleLimit")).map { it + ("role" to "training") }
    }

    fun current(db: AnylineService<*>, frozen: Map<String, Any?>): Boolean {
        val value = RecruitmentDb.jsonMap(frozen["snapshot"])
        val live = read(db, JobRules.positiveId(value["resultId"])) ?: return false
        return live["eligible"] == true && ScreeningEvolutionRules.fingerprint(live) == frozen["fingerprint"]
    }
}
