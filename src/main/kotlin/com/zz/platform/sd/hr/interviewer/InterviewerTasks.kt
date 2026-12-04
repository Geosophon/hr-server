package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.hr.recruitment.RecruitmentDashboard
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.service.AnylineService
import java.time.LocalDateTime

/** The task list and personal workbench share assignment, tenant and archive filters. */
object InterviewerTasks {
    fun visibility(showAll:Any?):String? = when(showAll){
        null,false,0->"task.state not in ('cancelled','replaced') and task.phase not in ('transferred','transfer_declined','addition_declined','expired')"
        true,1->null
        else->com.zz.platform.sd.hr.job.JobRules.fail("显示所有须为开关值",400)
    }
    val phase="case when t.record_kind='participant_invitation' then case when v.state='pending' and (v.expires_at<=task_clock.now or not exists(select 1 from hr_appointment va where va.id=v.appointment_id and va.state='confirmed' and va.evaluation_frozen_at is null) or not exists(select 1 from hr_appointment_participant vp where vp.appointment_id=v.appointment_id and vp.kind='employee' and vp.participant_id=v.sender_id and vp.assignment_state='active')) then 'expired' when v.state='pending' then case when v.kind='transfer' then 'transfer_pending' else 'addition_pending' end when v.state='declined' then case when v.kind='transfer' then 'transfer_declined' else 'addition_declined' end else v.state end when own.assignment_state='transferred' then 'transferred' when t.record_kind='proposal' and ((t.state in ('awaiting_interviewer','awaiting_candidate') and sp.expires_at<=task_clock.now) or t.state='expired') then case when t.state='awaiting_candidate' or t.state='expired' and sp.staff_confirmed_at is not null then 'candidate_confirmation_timeout' else 'interviewer_confirmation_timeout' end when t.record_kind='proposal' and t.state='declined' and sp.confirmation_details->'staffResponse'->>'type' in ('reject','recommend') then 'returned_'||(sp.confirmation_details->'staffResponse'->>'type') when t.record_kind='appointment' and t.state='completed' then case when e.state='submitted' then 'evaluated' else 'awaiting_evaluation' end else t.state end"
    fun proposalPhase(proposal:Map<String,Any?>,now:LocalDateTime=RecruitmentDb.now()):String {
        val state=proposal["state"].toString()
        val overdue=state in setOf("awaiting_interviewer","awaiting_candidate")&&RecruitmentDb.instant(proposal["expiresAt"])<=now
        if(overdue||state=="expired")return if(state=="awaiting_candidate"||state=="expired"&&proposal["staffConfirmedAt"]!=null)"candidate_confirmation_timeout"else"interviewer_confirmation_timeout"
        val response=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(proposal["confirmationDetails"])["staffResponse"])["type"]
        return if(state=="declined"&&response in setOf("reject","recommend"))"returned_$response"else state
    }
    fun source(employeeId:Long):String ="""select t.id,t.application_record_id,t.record_kind,t.round_no,t.mode,t.state,t.revision,t.start_at,t.end_at,t.meeting_state,t.meeting_mode,t.update_time,coalesce(v.expires_at,sp.expires_at) as expires_at,
            a.snapshot->'job'->>'title' as job_title,coalesce(nullif(a.snapshot->'profile'->>'name',''),nullif(c.name,''),'未提供姓名') as candidate_name,
            e.state as evaluation_state,e.score as score,
            (ma.id is not null and exists (select 1 from hr_notification_task nt where nt.tenant_id=ma.tenant_id and nt.application_id=ma.application_id and nt.appointment_id=ma.id and (nt.appointment_revision=ma.revision or (ma.state in ('completed','no_show','cancelled','replaced') and nt.appointment_revision=ma.revision-1)) and nt.event_type in ('meeting_ready','meeting_arrangement_sent'))) as arrangement_submitted,
            ${phase} as phase
            from hr_interview_task_schedule t join hr_application a on a.id=t.application_record_id and a.tenant_id=t.tenant_id and a.application_id=t.application_id
            join hr_candidate c on c.id=t.candidate_id and c.tenant_id=t.tenant_id and c.application_id=t.application_id
            left join hr_interview_participant_invitation v on t.record_kind='participant_invitation' and v.id=t.id and v.tenant_id=t.tenant_id and v.application_id=t.application_id
            left join hr_appointment ma on ma.id=case when t.record_kind='appointment' then t.id when t.record_kind='participant_invitation' then v.appointment_id end and ma.tenant_id=t.tenant_id and ma.application_id=t.application_id
            left join hr_schedule_proposal sp on t.record_kind='proposal' and sp.id=t.id and sp.tenant_id=t.tenant_id and sp.application_id=t.application_id
            left join hr_interviewer i on i.id=sp.interviewer_id and i.tenant_id=t.tenant_id and i.application_id=t.application_id
            left join (select appointment_id,tenant_id,application_id,case when bool_or(assignment_state='active') then 'active' else 'transferred' end as assignment_state from hr_appointment_participant where kind='employee' and participant_id=${employeeId} group by appointment_id,tenant_id,application_id) own on t.record_kind='appointment' and own.appointment_id=t.id and own.tenant_id=t.tenant_id and own.application_id=t.application_id
            left join hr_evaluation e on t.record_kind='appointment' and e.appointment_id=t.id and e.employee_id=${employeeId} and e.tenant_id=t.tenant_id and e.application_id=t.application_id
            cross join (select cast(? as timestamp) as now) task_clock
            where t.tenant_id=? and t.application_id=? and a.archived=false and
            ((t.record_kind='participant_invitation' and v.recipient_id=${employeeId}) or (t.record_kind='proposal' and i.employee_id=?) or (t.record_kind='appointment' and exists
            (select 1 from hr_appointment_participant p where p.appointment_id=t.id and p.tenant_id=t.tenant_id and p.application_id=t.application_id and p.kind='employee' and p.participant_id=?)))""".trimIndent()

    fun dashboard(employeeId:Long,now:LocalDateTime,db:AnylineService<*> = RecruitmentDb.db()):Map<String,Any?> {
        val values=listOf(now)+RecruitmentDb.scope+listOf(employeeId,employeeId)
        val source=source(employeeId)
        val summary=RecruitmentDb.query(db,"""
            select count(case when phase in ('awaiting_interviewer','transfer_pending','addition_pending') and expires_at>? then 1 end) as pending_confirmation,
                count(case when phase='awaiting_candidate' and expires_at>? then 1 end) as awaiting_candidate,
                count(case when phase='confirmed' then 1 end) as pending_interview,
                count(case when phase='awaiting_evaluation' then 1 end) as pending_evaluation
            from ($source) task
        """.trimIndent(),listOf(now,now)+values).single()
        val start=RecruitmentDashboard.dayStart(now)
        val today=RecruitmentDb.query(db,"select * from ($source) task where record_kind='appointment' and phase<>'transferred' and state in ('confirmed','completed','no_show') and start_at>=? and start_at<? order by start_at,id",values+listOf(start,start.plusDays(1)))
        return mapOf("enabled" to true,"scope" to "本人面试任务","personalSummary" to summary,"today" to today,"stages" to emptyList<Any>())
    }
}
