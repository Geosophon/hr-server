package com.zz.platform.sd.hr.report

import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.hr.recruitment.MeetingArrangementDispatch
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.recruitment.ScreeningScores
import org.anyline.data.prepare.text.init.DefaultTextPrepare
import org.anyline.service.AnylineService

internal class RecruitmentSummaryQuery(
    private val db: AnylineService<*>,
    private val filter: RecruitmentSummary.Filter,
    sendHistoryAvailable: Boolean = MeetingArrangementDispatch.installed(db),
) {
    private val parameters = RecruitmentDb.scope + filter.values
    private val applications = """
        from hr_application a
        join hr_candidate c on c.id=a.candidate_id and c.tenant_id=a.tenant_id and c.application_id=a.application_id
    """.trimIndent()
    private val visibleApplications = """
        a.tenant_id=? and a.application_id=? and a.archived=false
        and coalesce(a.snapshot->>'offlineReviewPending','false')='false'
    """.trimIndent()
    private val contactNameSql = "coalesce(collector.name, sender.name)"
    private val sourceDescriptionSql = """
        coalesce(nullif(btrim(a.snapshot->>'sourceDescription'), ''), (
            select nullif(btrim(r.source), '') from hr_offline_resume r
            where r.tenant_id=a.tenant_id and r.application_id=a.application_id
              and r.application_record_id=a.id and r.archived=false and btrim(r.source)<>''
            order by (r.id::text is not distinct from a.snapshot->>'offlineResumeId') desc, r.found_time, r.id limit 1
        ))
    """.trimIndent()

    private val senderJoin = if (sendHistoryAvailable) """
        left join lateral (
            select coalesce(nullif(btrim(s.snapshot->'originalHr'->>'employeeName'), ''), nullif(btrim(s.founder_name), '')) as name
            from hr_appointment sa join hr_meeting_arrangement_send s
              on s.appointment_id=sa.id and s.tenant_id=sa.tenant_id and s.application_id=sa.application_id
            where sa.tenant_id=a.tenant_id and sa.application_id=a.application_id and sa.application_record_id=a.id
              and s.founder>0 and s.actor_type='employee'
            order by s.confirmed_at, s.id limit 1
        ) sender on collector.name is null
    """ else "left join lateral (select null::text as name) sender on true"

    private val contactJoins = """
        left join lateral (
          select nullif(btrim(r.founder_name),'') as name from hr_offline_resume r
          where r.tenant_id=a.tenant_id and r.application_id=a.application_id and r.founder>0 and btrim(r.founder_name)<>''
            and (r.id::text=a.snapshot->>'offlineResumeId' or (r.application_record_id=a.id and r.archived=false))
          order by (r.id::text is not distinct from a.snapshot->>'offlineResumeId') desc, r.found_time, r.id limit 1
        ) collector on true
        $senderJoin
    """.trimIndent()

    private val base = """
        with report as (
          select a.id as application_record_id, ap.id as appointment_id, a.job_id, a.state, a.current_round_no,
                 a.found_time as applied_time, a.update_time as updated_at,
                 coalesce(nullif(a.snapshot->'profile'->>'name',''), nullif(c.name,''), '未提供姓名') as candidate_name,
                 nullif(a.snapshot->'job'->>'title','') as job_title,
                 $sourceDescriptionSql as source_description,
                 case when a.snapshot->>'sourceType' in ('offline','email','wechat') then a.snapshot->>'sourceType'
                      when a.snapshot->'intakeMetadata'->>'collectionChannel'='email' then 'email'
                      when a.snapshot->>'source'='offline' or a.snapshot->>'offlineResumeId' is not null then 'offline'
                      else 'wechat' end as source_type,
                 $contactNameSql as contact_name,
                 coalesce(nullif(rv.gender,''), nullif(a.snapshot->'profile'->>'gender','')) as gender,
                 coalesce(nullif(rv.education_level,''), nullif(a.snapshot->'profile'->>'education','')) as education,
                 coalesce(nullif(rv.school,''), nullif(rv.profile->>'school','')) as school,
                 coalesce(nullif(rv.major,''), nullif(rv.profile->>'major','')) as major,
                 case when jsonb_typeof(rv.education_history)='array' then rv.education_history else '[]'::jsonb end as education_history,
                 ${ScreeningScores.finalSql("a")} as screen_score,
                 case when a.state='screening_manual' then
                        case when screening.state in ('pending','running','retry_wait') then 'screening_running' else 'screening_review' end
                      when a.state='decision_pending' and latest.conclusion='reserve' then 'reserve'
                      when a.state in ('waiting_first','first_manual_pending','waiting_second') then 'waiting_interview'
                      when a.state in ('first_scheduled','second_scheduled') then 'interview_scheduled'
                      when a.state='first_active' then 'interview_active'
                      when a.state in ('first_evaluation','first_review','second_evaluation') then 'interview_evaluation'
                      else a.state end as stage,
                 latest.conclusion as latest_conclusion,
                 people.names as interviewers, people.ids as interviewer_ids, ap.start_at as interview_time,
                 ir.score as interview_score,
                 coalesce(ir.conclusion, case when ap.state='no_show' then 'no_show' when ap.id is not null then 'pending' end) as interview_result,
                 coalesce(o.state,'none') as offer_state,
                 nullif(ov.snapshot->>'startDate','') as expected_start_date
          $applications
          left join hr_resume_version rv on rv.id=a.resume_version_id and rv.tenant_id=a.tenant_id and rv.application_id=a.application_id
          left join hr_interview_result latest on latest.id=a.latest_interview_result_id and latest.application_record_id=a.id
            and latest.tenant_id=a.tenant_id and latest.application_id=a.application_id
          left join lateral (
            select e.state from hr_ai_execution e where e.tenant_id=a.tenant_id and e.application_id=a.application_id
              and e.application_record_id=a.id and e.kind='screen' order by e.found_time desc,e.id desc limit 1
          ) screening on a.state='screening_manual'
          $contactJoins
          left join hr_appointment ap on ap.application_record_id=a.id and ap.tenant_id=a.tenant_id and ap.application_id=a.application_id
            and ap.state not in ('proposed','cancelled','replaced','expired')
            and ap.id>coalesce((select max(e.id) from hr_application_event e where e.tenant_id=a.tenant_id
                and e.application_id=a.application_id and e.application_record_id=a.id and e.event_type='recommended_job_selected'),0)
          left join lateral (
            select array_agg(p.participant_id) as ids, string_agg(i.employee_name,'、' order by p.id) as names
            from hr_appointment_participant p
            left join hr_interviewer i on i.employee_id=p.participant_id and i.tenant_id=p.tenant_id and i.application_id=p.application_id
            where p.appointment_id=ap.id and p.tenant_id=ap.tenant_id and p.application_id=ap.application_id
              and p.kind='employee' and p.assignment_state='active' and p.confirmed=true
          ) people on true
          left join hr_interview_result ir on ir.appointment_id=ap.id and ir.application_record_id=a.id
            and ir.tenant_id=ap.tenant_id and ir.application_id=ap.application_id
          left join hr_offer o on o.application_record_id=a.id and o.tenant_id=a.tenant_id and o.application_id=a.application_id
          left join hr_offer_version ov on ov.id=o.current_version_id and ov.offer_id=o.id
            and ov.tenant_id=o.tenant_id and ov.application_id=o.application_id
          where $visibleApplications
        )
    """.trimIndent()

    fun rows(offset: Long, limit: Int, includeTotal: Boolean = false): List<Map<String, Any?>> {
        val total = if (includeTotal) ", count(*) over() as matched_count" else ""
        return select(db, """
            $base
            select application_record_id, appointment_id, candidate_name, job_title, source_description, source_type, contact_name, gender,
                   education, school, major, education_history::text as education_history, screen_score, state, stage,
                   current_round_no, latest_conclusion, interviewers, interview_time, interview_score, interview_result,
                   offer_state, expected_start_date$total
            from report where ${filter.clauses} order by ${filter.order} limit ? offset ?
        """.trimIndent(), parameters + listOf(limit, offset))
    }

    fun count(): Long = select(db, "$base select count(*) as matched_count from report where ${filter.clauses}", parameters)
        .single()["matchedCount"].toString().toLong()

    fun config(): Map<String, Any?> {
        val jobs = select(db, """
            select distinct on (job_id) job_id as value, snapshot->'job'->>'title' as label
            from hr_application where tenant_id=? and application_id=? and archived=false
            and coalesce(snapshot->>'offlineReviewPending','false')='false'
            and nullif(snapshot->'job'->>'title','') is not null order by job_id,update_time desc,id desc
        """.trimIndent(), RecruitmentDb.scope).sortedBy { it["label"].toString() }
        val interviewers = select(db, """
            select employee_id as value, employee_name as label from hr_interviewer
            where tenant_id=? and application_id=? order by employee_name, employee_id
        """.trimIndent(), RecruitmentDb.scope)
        val sources = select(db, """
            select distinct source_description as value, source_description as label
            from (
                select $sourceDescriptionSql as source_description
                $applications
                where $visibleApplications
            ) sources
            where source_description is not null
            order by label
        """.trimIndent(), RecruitmentDb.scope)
        val contacts = select(db, """
            select distinct $contactNameSql as value, $contactNameSql as label
            $applications
            $contactJoins
            where $visibleApplications and $contactNameSql is not null
            order by label
        """.trimIndent(), RecruitmentDb.scope)
        fun select(field: String, title: String, options: List<Map<String, Any?>>) = mapOf("field" to field, "title" to title, "kind" to "select", "options" to options)
        fun field(field: String, title: String, kind: String) = mapOf("field" to field, "title" to title, "kind" to kind)
        return mapOf("columns" to RecruitmentSummary.columns, "sortOptions" to RecruitmentSummary.options(RecruitmentSummary.sortOptions), "filters" to listOf(
            field("candidateName", "姓名", "search"), select("jobId", "职位", jobs),
            field("school", "院校", "search"), field("major", "专业", "search"),
            select("sourceDescription", "来源", sources),
            select("sourceType", "招聘渠道", RecruitmentSummary.options(RecruitmentSummary.channels)),
            select("contactName", "对接人", contacts),
            select("education", "学历", RecruitmentSummary.options(RecruitmentSummary.degrees)),
            select("stage", "简历进度", RecruitmentSummary.options(RecruitmentSummary.stages)),
            select("interviewerId", "面试官", interviewers),
            select("interviewResult", "面试结果", RecruitmentSummary.options(RecruitmentSummary.interviewResults)),
            select("offerState", "Offer 状态", RecruitmentSummary.options(RecruitmentSummary.offerStates + ("none" to "暂无 Offer"))),
            field("appliedDateRange", "投递日期", "dates"), field("interviewDateRange", "面试日期", "dates"),
        ))
    }

    companion object {
        private val camelBoundary = Regex("_([a-z])")

        private fun select(db: AnylineService<*>, sql: String, values: List<Any?>): List<Map<String, Any?>> {
            // This is complete SQL. Keep its positional parameters in their original order.
            val query = DefaultTextPrepare(sql, false)
            return db.selects(query, configs { addStaticValue(values) }).map { row ->
                row.entries.associate { (key, value) ->
                    val column = key.lowercase()
                    val timeColumn = if (column == "interview_time") "start_at" else column
                    camelBoundary.replace(column) { it.groupValues[1].uppercase() } to RecruitmentDb.normalizeValue(timeColumn, value)
                }
            }
        }
    }
}
