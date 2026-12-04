package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.anyline.service.AnylineService
import java.math.BigDecimal

/** Original AI reports remain immutable; adjustments belong to one screening cycle. */
object ScreeningScores {
    const val EVENT = "screen_score_adjusted"
    val resets = setOf("screen_requested", "recommended_job_selected", "offline_withdrawn")
    private val active = setOf("pending", "running", "retry_wait", "unknown")

    fun score(value: Any?): BigDecimal {
        val number = valid(value)
        if (number == null || number.stripTrailingZeros().scale() > 1)
            JobRules.fail("评分须为0–100分，最多1位小数", 400)
        return number
    }

    private fun valid(value: Any?): BigDecimal? {
        if (value !is Number && value !is String) return null
        val raw = value.toString()
        val number = raw.takeIf { it.length <= 40 }?.toBigDecimalOrNull() ?: return null
        return number.takeIf { it >= BigDecimal.ZERO && it <= BigDecimal(100) }
    }

    fun summary(executions: List<Map<String, Any?>>, events: List<Map<String, Any?>>): Map<String, Any?> {
        val latest = executions.firstOrNull { it["kind"] == "screen" }
        val reset = events.lastOrNull { it["eventType"] in resets }?.get("id")?.toString()?.toLongOrNull() ?: 0L
        val initial = if (latest?.get("state") in setOf("succeeded", "needs_review"))
            valid(RecruitmentDb.jsonMap(latest?.get("report"))["score"]) else null
        val history = events.filter { it["eventType"] == EVENT }
        val current = history.lastOrNull {
            it["id"].toString().toLong() > reset &&
                RecruitmentDb.jsonMap(it["payload"])["screenExecutionId"]?.toString() == latest?.get("id")?.toString()
        }
        return mapOf("initialScore" to initial,
            "finalScore" to (valid(RecruitmentDb.jsonMap(current?.get("payload"))["score"]) ?: initial),
            "screenExecutionId" to latest?.get("id"), "history" to history,
            "screenState" to latest?.get("state"))
    }

    fun read(db: AnylineService<*>, id: Long): Map<String, Any?> {
        val executions = RecruitmentDb.query(db, "select id,kind,state,report::text as report from hr_ai_execution where tenant_id=? and application_id=? and application_record_id=? and kind='screen' order by found_time desc,id desc limit 1", RecruitmentDb.scope + id)
        val events = RecruitmentDb.query(db, "select id,event_type,reason,founder_name,found_time,payload::text as payload from hr_application_event where tenant_id=? and application_id=? and application_record_id=? and event_type in ('screen_score_adjusted','screen_requested','recommended_job_selected','offline_withdrawn') order by found_time,id", RecruitmentDb.scope + id)
            .map { it + ("payload" to RecruitmentDb.jsonMap(it["payload"])) }
        return summary(executions, events)
    }

    fun arranged(db: AnylineService<*>, id: Long): Boolean = RecruitmentDb.query(db, """
        select (exists(select 1 from hr_schedule_proposal p where p.tenant_id=app.tenant_id and p.application_id=app.application_id and p.application_record_id=app.id and p.id>coalesce((select max(e.id) from hr_application_event e where e.application_record_id=app.id and e.event_type='recommended_job_selected'),0))
          or exists(select 1 from hr_appointment a where a.tenant_id=app.tenant_id and a.application_id=app.application_id and a.application_record_id=app.id and a.id>coalesce((select max(e.id) from hr_application_event e where e.application_record_id=app.id and e.event_type='recommended_job_selected'),0))
          or exists(select 1 from hr_interview i where i.tenant_id=app.tenant_id and i.application_id=app.application_id and i.application_record_id=app.id and i.id>coalesce((select max(e.id) from hr_application_event e where e.application_record_id=app.id and e.event_type='recommended_job_selected'),0))
          or exists(select 1 from hr_interview_result r where r.tenant_id=app.tenant_id and r.application_id=app.application_id and r.application_record_id=app.id and r.id>coalesce((select max(e.id) from hr_application_event e where e.application_record_id=app.id and e.event_type='recommended_job_selected'),0))) as arranged
        from hr_application app where app.tenant_id=? and app.application_id=? and app.id=?
    """.trimIndent(), RecruitmentDb.scope + id).single()["arranged"] == true

    fun lockedReason(app: Map<String, Any?>, scores: Map<String, Any?>, arranged: Boolean): String? = when {
        arranged -> "已安排面试，评分已锁定"
        app["state"] in setOf("resume_pending", "resume_manual") || RecruitmentDb.jsonMap(app["snapshot"])["offlineReviewPending"] == true -> "请先完成简历资料核对"
        scores["screenState"] in active -> "初筛执行中或结果待核查，请稍后改分"
        else -> null
    }

    // Same expression is stored in recruitment.applications.json; a contract test prevents drift.
    fun finalSql(alias: String = "t1"): String {
        val execution = "select s.id::text from hr_ai_execution s where s.tenant_id=$alias.tenant_id and s.application_id=$alias.application_id and s.application_record_id=$alias.id and s.kind='screen' order by s.found_time desc,s.id desc limit 1"
        val manual = "select case when (e.payload->>'score') ~ '^[0-9]+([.][0-9]+)?$' then (e.payload->>'score')::numeric end from hr_application_event e where e.tenant_id=$alias.tenant_id and e.application_id=$alias.application_id and e.application_record_id=$alias.id and e.event_type='screen_score_adjusted' and coalesce(e.payload->>'screenExecutionId','')=coalesce(($execution),'') and e.id>coalesce((select max(b.id) from hr_application_event b where b.tenant_id=$alias.tenant_id and b.application_id=$alias.application_id and b.application_record_id=$alias.id and b.event_type in ('screen_requested','recommended_job_selected','offline_withdrawn')),0) order by e.found_time desc,e.id desc limit 1"
        val original = "select case when e.state in ('succeeded','needs_review') and (e.report->>'score') ~ '^[0-9]+([.][0-9]+)?$' then case when (e.report->>'score')::numeric between 0 and 100 then (e.report->>'score')::numeric end else null end from hr_ai_execution e where e.tenant_id=$alias.tenant_id and e.application_id=$alias.application_id and e.application_record_id=$alias.id and e.kind='screen' order by e.found_time desc,e.id desc limit 1"
        return "coalesce(($manual),($original))"
    }
}
