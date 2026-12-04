package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.interviewer.InterviewParticipantRules
import com.zz.platform.sd.hr.interviewer.InterviewParticipantService
import com.zz.platform.sd.hr.job.JobRules
import org.anyline.service.AnylineService

object InterviewEvaluationSummary {
    const val TABLE="hr_interview_evaluation_summary"
    fun freeze(db:AnylineService<*>,appointment:Map<String,Any?>,actor:RecruitmentDb.Actor) {
        val aid=JobRules.positiveId(appointment["id"])
        val current=RecruitmentDb.row(db,"hr_appointment",aid,"id,evaluation_frozen_at")
        if(current["evaluationFrozenAt"]!=null)return
        val roster=InterviewParticipantService.people(db,aid).filter{it["assignmentState"]=="active"&&it["confirmed"]==true}.map{mapOf("employeeId" to it["participantId"],"employeeName" to it["employeeName"])}
        if(roster.isEmpty())JobRules.fail("没有有效参评面试官",409)
        RecruitmentDb.update(db,"hr_appointment",aid,mapOf("evaluationRoster" to RecruitmentDb.encode(roster),"evaluationFrozenAt" to RecruitmentDb.now()),actor)
        InterviewParticipantService.expire(db,aid,actor)
        if(roster.size>1)RecruitmentDb.insert(db,TABLE,mapOf("appointmentId" to aid,"evaluationRoster" to RecruitmentDb.encode(roster),"state" to "collecting","revision" to 1),actor)
    }
    fun roster(db:AnylineService<*>,aid:Long):List<String> {
        val a=RecruitmentDb.row(db,"hr_appointment",aid,"id,evaluation_roster::text as evaluation_roster")
        return if(a["evaluationRoster"]!=null)RecruitmentDb.jsonList(a["evaluationRoster"]).map{it["employeeId"].toString()}else InterviewParticipantService.people(db,aid).filter{it["assignmentState"]=="active"&&it["confirmed"]==true}.map{it["participantId"].toString()}
    }
    fun submitted(db:AnylineService<*>,aid:Long)=RecruitmentDb.query(db,"select e.id,e.employee_id,e.state,e.revision,e.score,e.recommendation,e.content,e.submitted_at,e.evaluation_details::text as evaluation_details,coalesce(i.employee_name,e.founder_name) as employee_name from hr_evaluation e left join hr_interviewer i on i.employee_id=e.employee_id and i.tenant_id=e.tenant_id and i.application_id=e.application_id where e.tenant_id=? and e.application_id=? and e.appointment_id=? and e.state='submitted' order by e.employee_id",RecruitmentDb.scope+aid)
    fun publishIfComplete(db:AnylineService<*>,applications:ApplicationService,app:Map<String,Any?>,a:Map<String,Any?>,actor:RecruitmentDb.Actor) {
        val aid=JobRules.positiveId(a["id"]);val roster=roster(db,aid)
        if(roster.size<=1)return
        val summary=RecruitmentDb.query(db,"select id,state,revision from $TABLE where tenant_id=? and application_id=? and appointment_id=? for update",RecruitmentDb.scope+aid).single()
        if(summary["state"]!="collecting")return
        val evaluations=submitted(db,aid).filter{it["employeeId"].toString() in roster}
        if(evaluations.size!=roster.size)return
        val score=InterviewParticipantRules.average(evaluations.map{it["score"]?.toString()?.toBigDecimal()})
        val conclusions=evaluations.map{EvaluationTemplate.conclusion(it["recommendation"].toString())}.distinct()
        val id=JobRules.positiveId(summary["id"])
        RecruitmentDb.update(db,TABLE,id,mapOf("score" to score,"evaluationRoster" to RecruitmentDb.encode(evaluations),"state" to if(conclusions.size==1)"published"else"awaiting_conclusion","conclusion" to conclusions.singleOrNull(),"revision" to summary["revision"].toString().toInt()+1),actor)
        if(conclusions.size==1)InterviewFlow.publish(db,applications,app,a,"team_evaluation",id,"${roster.size}位面试官分别评价，最终得分取等权平均；个人评价见明细。",score.toDouble(),conclusions.single(),actor)
    }
    fun detail(db:AnylineService<*>,aid:Long,employee:Long?=null):Map<String,Any?> = details(db,listOf(aid),employee)[aid.toString()]?:emptyMap()
    /** Four scoped queries for an application's rounds, rather than queries per round or per evaluator. */
    fun details(db:AnylineService<*>,ids:List<Long>,employee:Long?=null):Map<String,Map<String,Any?>> {
        if(ids.isEmpty())return emptyMap()
        val marks=ids.joinToString{ "?" };val params=RecruitmentDb.scope+ids
        val appointments=RecruitmentDb.query(db,"select id,evaluation_roster::text as evaluation_roster from hr_appointment where tenant_id=? and application_id=? and id in ($marks)",params)
        val people=RecruitmentDb.query(db,"select appointment_id,participant_id from hr_appointment_participant where tenant_id=? and application_id=? and appointment_id in ($marks) and kind='employee' and assignment_state='active' and confirmed=true order by participant_id",params).groupBy{it["appointmentId"].toString()}
        val evaluations=RecruitmentDb.query(db,"select e.id,e.appointment_id,e.employee_id,e.state,e.revision,e.score,e.recommendation,e.content,e.submitted_at,e.evaluation_details::text as evaluation_details,coalesce(i.employee_name,e.founder_name) as employee_name from hr_evaluation e left join hr_interviewer i on i.employee_id=e.employee_id and i.tenant_id=e.tenant_id and i.application_id=e.application_id where e.tenant_id=? and e.application_id=? and e.appointment_id in ($marks) and e.state='submitted' order by e.employee_id",params).groupBy{it["appointmentId"].toString()}
        val summaries=RecruitmentDb.query(db,"select id,appointment_id,state,revision,score,conclusion,confirmed_at,reason from $TABLE where tenant_id=? and application_id=? and appointment_id in ($marks)",params).associateBy{it["appointmentId"].toString()}
        return appointments.associate{a->
            val aid=a["id"].toString()
            val roster=if(a["evaluationRoster"]!=null)RecruitmentDb.jsonList(a["evaluationRoster"]).map{it["employeeId"].toString()}else people[aid].orEmpty().map{it["participantId"].toString()}
            val rows=evaluations[aid].orEmpty().filter{it["employeeId"].toString() in roster};val all=rows.size==roster.size&&roster.isNotEmpty();val summary=summaries[aid]
            aid to mapOf("expectedCount" to roster.size,"submittedCount" to rows.size,"state" to (summary?.get("state")?:if(all)"published"else"collecting"),"score" to (summary?.get("score")?:if(roster.size==1&&all)rows.single()["score"]else null),"summaryId" to summary?.get("id"),"revision" to summary?.get("revision"),"conclusion" to summary?.get("conclusion"),"reason" to summary?.get("reason"),"evaluations" to if(employee==null||all)rows else rows.filter{it["employeeId"].toString()==employee.toString()},"progress" to roster.map{uid->mapOf("employeeId" to uid,"submitted" to rows.any{it["employeeId"].toString()==uid})})
        }
    }
    fun confirm(input:Map<String,Any?>,actor:RecruitmentDb.Actor,applications:ApplicationService,schedules:SchedulingService):Any {
        JobRules.rejectUnknown(input,setOf("appointmentId","summaryId","expectedRevision","conclusion","reason"))
        val conclusion=RecruitmentRules.text(input,"conclusion",20,true);if(conclusion !in (InterviewFlow.conclusions+"reserve"))JobRules.fail("请选择有效的本轮结论",400)
        val reason=RecruitmentRules.text(input,"reason",2000,true)
        return RecruitmentDb.tx{db->
            val a=schedules.row(JobRules.positiveId(input["appointmentId"]),actor,db,true)
            val app=applications.managed(db,JobRules.positiveId(a["applicationRecordId"]),actor,true)
            val summary=RecruitmentDb.row(db,TABLE,JobRules.positiveId(input["summaryId"]),"id,appointment_id,state,revision,score",true)
            if(summary["appointmentId"].toString()!=a["id"].toString())JobRules.fail("汇总不属于本场面试",403)
            RecruitmentRules.checkRevision(summary,input)
            if(summary["state"]!="awaiting_conclusion"||a["state"]!="completed")JobRules.fail("当前不需要确认本轮结论",409)
            val id=JobRules.positiveId(summary["id"])
            InterviewFlow.publish(db,applications,app,a,"team_evaluation",id,"多人评价结论由HR确认：$reason",summary["score"].toString().toDouble(),conclusion,actor)
            RecruitmentDb.update(db,TABLE,id,mapOf("state" to "published","conclusion" to conclusion,"confirmedBy" to actor.id,"confirmedAt" to RecruitmentDb.now(),"reason" to reason,"revision" to summary["revision"].toString().toInt()+1),actor)
            mapOf("ok" to true)
        }
    }
}
