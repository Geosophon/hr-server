package com.zz.platform.sd.hr.recruitment

import org.anyline.service.AnylineService
import java.time.LocalDateTime

/** Aggregate documents and formal results without multiplying them by versions or interview rounds. */
object RecruitmentDashboard {
    private fun filter(column:String,ids:List<Long>?):String =
        if(ids==null) "" else " and $column in (${ids.ifEmpty{listOf(-1L)}.joinToString{"?"}})"
    private fun values(ids:List<Long>?) = ids?.ifEmpty{listOf(-1L)}.orEmpty()
    fun dayStart(now:LocalDateTime):LocalDateTime = now.plusHours(8).toLocalDate().atStartOfDay().minusHours(8)
    fun monthStart(now:LocalDateTime):LocalDateTime = now.plusHours(8).toLocalDate().withDayOfMonth(1).atStartOfDay().minusHours(8)

    fun summary(jobIds:List<Long>?,offlineJobIds:List<Long>?,now:LocalDateTime,db:AnylineService<*> = RecruitmentDb.db()):Map<String,Any?> {
        val activeJobs=RecruitmentDb.query(db,
            "select count(*) as count from hr_job j where j.tenant_id=? and j.application_id=? and j.archived=false and j.status='published'"+filter("j.id",jobIds),
            RecruitmentDb.scope+values(jobIds)).single()["count"]
        val month=monthStart(now)
        val nextMonth=month.plusHours(8).plusMonths(1).minusHours(8)
        val received=RecruitmentDb.query(db,"""
            with received as (
                select s.id,s.found_time from hr_application a
                join hr_resume_version v on v.id=a.resume_version_id and v.tenant_id=a.tenant_id and v.application_id=a.application_id
                join hr_asset s on s.id=v.asset_id and s.tenant_id=a.tenant_id and s.application_id=a.application_id
                where a.tenant_id=? and a.application_id=? and a.archived=false and s.kind='resume' and s.status='validated'
                ${filter("a.job_id",jobIds)}
                union
                select s.id,s.found_time from hr_offline_resume o
                join hr_asset s on s.id=o.asset_id and s.tenant_id=o.tenant_id and s.application_id=o.application_id
                where o.tenant_id=? and o.application_id=? and o.archived=false and s.kind='resume' and s.status='validated'
                ${filter("o.job_id",offlineJobIds)}
            )
            select count(*) as received_resumes,
                count(case when found_time>=? and found_time<? then 1 end) as received_this_month from received
        """.trimIndent(),RecruitmentDb.scope+values(jobIds)+RecruitmentDb.scope+values(offlineJobIds)+listOf(month,nextMonth)).single()
        val passed=RecruitmentDb.query(db,"""
            select count(distinct a.id) as count from hr_application a
            join hr_interview_result r on r.application_record_id=a.id and r.tenant_id=a.tenant_id and r.application_id=a.application_id
            where a.tenant_id=? and a.application_id=? and a.archived=false
                and r.conclusion='pass' and r.submitted_at>=? and r.submitted_at<?
                ${filter("a.job_id",jobIds)}
        """.trimIndent(),RecruitmentDb.scope+listOf(month,nextMonth)+values(jobIds)).single()["count"]
        val offerCount=RecruitmentDb.query(db,"select count(distinct o.id) as count from hr_offer o join hr_application a on a.id=o.application_record_id and a.tenant_id=o.tenant_id and a.application_id=o.application_id where o.tenant_id=? and o.application_id=? and a.archived=false and o.current_version_id is not null"+filter("a.job_id",jobIds),RecruitmentDb.scope+values(jobIds)).single()["count"]
        return received+mapOf("activeJobs" to activeJobs,"passedThisMonth" to passed,"offerCount" to offerCount)
    }

    fun today(jobIds:List<Long>?,now:LocalDateTime,db:AnylineService<*> = RecruitmentDb.db()):List<Map<String,Any?>> {
        val start=dayStart(now)
        return RecruitmentDb.query(db,"""
            select p.id,p.round_no,p.mode,p.start_at,p.end_at,p.state from hr_appointment p
            join hr_application a on a.id=p.application_record_id and a.tenant_id=p.tenant_id and a.application_id=p.application_id
            where p.tenant_id=? and p.application_id=? and a.archived=false and p.start_at>=? and p.start_at<?
                and p.state in ('confirmed','completed','no_show') ${filter("a.job_id",jobIds)} order by p.start_at,p.id
        """.trimIndent(),RecruitmentDb.scope+listOf(start,start.plusDays(1))+values(jobIds))
    }

    fun todos(jobIds:List<Long>?,db:AnylineService<*> = RecruitmentDb.db()):Map<String,Any?> {
        val counts=RecruitmentDb.query(db,"""
            select
                count(case when a.state in ('screening_pending','screening_manual') then 1 end) as pending_screening,
                count(case when a.state in ('waiting_first','first_manual_pending','waiting_second','waiting_interview','interview_confirming') then 1 end) as pending_scheduling,
                count(case when a.state in ('first_scheduled','second_scheduled','interview_scheduled','first_active','interview_active') then 1 end) as pending_interview,
                count(case when a.state in ('first_evaluation','first_review','second_evaluation','interview_evaluation') then 1 end) as pending_evaluation,
                count(case when a.state='offer_pending' then 1 end) as pending_offer
            from hr_application a where a.tenant_id=? and a.application_id=? and a.archived=false ${filter("a.job_id",jobIds)}
        """.trimIndent(),RecruitmentDb.scope+values(jobIds)).single()
        return counts
    }
}
