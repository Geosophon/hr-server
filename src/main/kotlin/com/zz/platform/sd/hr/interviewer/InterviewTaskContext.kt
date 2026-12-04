package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.InterviewFlow
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.recruitment.ScreeningScores
import org.anyline.service.AnylineService

/** Read only after staffDetail has verified the task assignment and application access. */
object InterviewTaskContext {
    fun read(db: AnylineService<*>, app: Map<String, Any?>, employee:Long?=null): Map<String, Any?> {
        val id = JobRules.positiveId(app["id"])
        val executions = RecruitmentDb.query(db, "select id,kind,state,source_revision,report::text as report,payload->'job'->>'title' as job_title,error_message,found_time from hr_ai_execution where tenant_id=? and application_id=? and application_record_id=? and kind in ('screen','recommend') order by found_time desc,id desc", RecruitmentDb.scope + id)
            .map { it + ("report" to RecruitmentDb.jsonMap(it["report"])) }
        val events = RecruitmentDb.query(db, "select id,event_type,reason,founder_name,found_time,payload::text as payload from hr_application_event where tenant_id=? and application_id=? and application_record_id=? and event_type in ('human_screen','screen_requested','recommended_job_selected','screen_score_adjusted','offline_withdrawn') order by found_time,id", RecruitmentDb.scope + id)
            .map { it + ("payload" to RecruitmentDb.jsonMap(it["payload"])) }
        val intake = RecruitmentDb.query(db, "select p.id,(p.output->'jobRecommendation')::text as report,p.found_time from hr_offline_resume o join hr_resume_parse p on p.id=o.parse_id and p.tenant_id=o.tenant_id and p.application_id=o.application_id where o.tenant_id=? and o.application_id=? and o.application_record_id=? and o.archived=false and jsonb_typeof(p.output->'jobRecommendation')='object' order by p.found_time desc,p.id desc", RecruitmentDb.scope + id)
            .map { val report = RecruitmentDb.jsonMap(it["report"]); it + mapOf("id" to "intake-${it["id"]}", "kind" to "recommend", "state" to report["state"], "report" to report, "origin" to "offline") }
        return mapOf("ai" to executions + intake, "events" to events,
            "screeningScore" to ScreeningScores.summary(executions, events),
            "interviewRecords" to InterviewFlow.records(db, id, employee=employee).map { it.filterKeys { key -> key !in setOf("meetingUrl", "interviewId") } })
    }
}
