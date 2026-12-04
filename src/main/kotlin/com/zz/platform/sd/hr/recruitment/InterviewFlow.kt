package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.anyline.service.AnylineService

/** The application stage, appointment lifecycle and interview conclusion are independent. */
object InterviewFlow {
    val conclusions=setOf("pass","reject","next_round")
    val waiting=setOf("waiting_first","first_manual_pending","waiting_second","waiting_interview","interview_passed")
    val scheduled=setOf("first_scheduled","second_scheduled","interview_scheduled")
    fun round(app:Map<String,Any?>):Int=app["currentRoundNo"]?.toString()?.toIntOrNull() ?: if(app["state"]?.toString()?.startsWith("second")==true || app["state"] in setOf("waiting_second","decision_pending"))2 else 1
    fun nextRound(app:Map<String,Any?>):Int=round(app)+if(app["state"]=="interview_passed")1 else 0
    fun name(round:Int)=when(round){1->"初面";2->"二面";3->"三面";else->"第${round}轮面试"}
    fun conclusion(value:Any?)=when(value){"pass"->"通过";"reject"->"拒绝";"next_round"->"下一轮面试";"reserve"->"储备（待HR决定）";else->value?.toString().orEmpty()}
    fun label(app:Map<String,Any?>):String? {
        val n=name(round(app))
        return when(app["state"]){
            "waiting_interview"->"待${n}安排";"interview_confirming"->"${n}待确认";"interview_scheduled"->"${n}已预约"
            "interview_active"->"${n}进行中";"interview_evaluation"->"${n}待评价";"interview_passed"->"${n}通过"
            "closed"->if(app["latestConclusion"]=="reject")"${n}被拒绝" else null
            else->null
        }
    }
    fun publish(db:AnylineService<*>,applications:ApplicationService,app:Map<String,Any?>,appointment:Map<String,Any?>,source:String,sourceId:Long,content:String,score:Double?,conclusion:String,actor:RecruitmentDb.Actor):Long {
        if(conclusion !in (conclusions+"reserve") || score!=null&&(!score.isFinite() || score !in 0.0..100.0) || source!="evaluation"&&score==null || content.isBlank() || content.length>12000)JobRules.fail("面试结果无效",400)
        val aid=JobRules.positiveId(appointment["id"])
        val existing=RecruitmentDb.query(db,"select id,source_type,source_id from hr_interview_result where tenant_id=? and application_id=? and appointment_id=?",RecruitmentDb.scope+aid).firstOrNull()
        if(existing!=null){if(existing["sourceType"]==source&&existing["sourceId"].toString()==sourceId.toString())return JobRules.positiveId(existing["id"]);JobRules.fail("本场面试已有正式结果",409)}
        val n=appointment["roundNo"].toString().toInt()
        if(app["state"] in RecruitmentRules.terminal || app["state"].toString().startsWith("offer_") || round(app)!=n || app["currentAppointmentId"]!=null&&app["currentAppointmentId"].toString()!=aid.toString() || appointment["applicationRecordId"].toString()!=app["id"].toString())JobRules.fail("投递已变化，不能用旧轮次结果覆盖当前进度",409)
        val id=RecruitmentDb.insert(db,"hr_interview_result",mapOf("applicationRecordId" to JobRules.positiveId(app["id"]),"appointmentId" to aid,"interviewId" to appointment["interviewId"]?.let{JobRules.positiveId(it)},"roundNo" to n,"mode" to appointment["mode"],"sourceType" to source,"sourceId" to sourceId,"content" to content,"score" to score?.toBigDecimal(),"conclusion" to conclusion,"submittedAt" to RecruitmentDb.now()),actor)
        val target=when(conclusion){"pass"->"interview_passed";"reject"->"closed";"reserve"->"decision_pending";else->"waiting_interview"}
        val publicLabel=when(conclusion){"pass"->name(n)+"通过";"reject"->CandidateProgress.ENDED;"reserve"->"面试已完成，等待后续安排";else->"待${name(n+1)}安排"}
        applications.event(db,app,"interview_result",target,"",actor,mapOf("roundNo" to n,"conclusion" to conclusion,"source" to appointment["mode"],"resultId" to id.toString(),"publicLabel" to publicLabel))
        RecruitmentDb.update(db,"hr_application",JobRules.positiveId(app["id"]),mapOf("currentRoundNo" to if(conclusion=="next_round")n+1 else n,"latestInterviewResultId" to id,"currentAppointmentId" to null),actor)
        for(channel in listOf("in_app","wechat"))RecruitmentDb.insert(db,"hr_notification_task",mapOf("applicationRecordId" to JobRules.positiveId(app["id"]),"eventType" to "result_update","recipientKind" to "candidate","recipientId" to JobRules.positiveId(app["candidateId"]),"channel" to channel,"state" to "pending","dedupeKey" to "interview-result:$id:$channel","payload" to RecruitmentDb.encode(mapOf("title" to "面试结果更新","text" to if(conclusion=="reject")CandidateProgress.REJECTED else publicLabel,"appointmentId" to aid.toString())),"availableAt" to RecruitmentDb.now()),actor)
        return id
    }
    fun records(db:AnylineService<*>,id:Long,publicOnly:Boolean=false,employee:Long?=null):List<Map<String,Any?>> {
        val rows=RecruitmentDb.query(db,"select a.id,a.interview_id,a.round_no,a.mode,a.state,a.start_at,a.end_at,a.meeting_state,a.meeting_url,a.meeting_mode,a.meeting_address,coalesce((select string_agg(ip.employee_name,'、' order by ip.employee_name) from hr_appointment_participant pp join hr_interviewer ip on ip.employee_id=pp.participant_id and ip.tenant_id=pp.tenant_id and ip.application_id=pp.application_id where pp.appointment_id=a.id and pp.tenant_id=a.tenant_id and pp.application_id=a.application_id and pp.kind='employee' and pp.assignment_state='active'),i.employee_name) as employee_name,r.id as result_id,r.conclusion,r.score,r.content,r.source_type,r.submitted_at,coalesce(e.recommendation,x.report->'evaluation'->>'recommendation') as recommendation,coalesce(e.evaluation_details,x.report->'evaluation'->'evaluationDetails')::text as evaluation_details from hr_appointment a left join hr_interviewer i on i.id=a.interviewer_id and i.tenant_id=a.tenant_id and i.application_id=a.application_id left join hr_interview_result r on r.appointment_id=a.id and r.tenant_id=a.tenant_id and r.application_id=a.application_id left join hr_evaluation e on r.source_type='evaluation' and e.id=r.source_id and e.tenant_id=r.tenant_id and e.application_id=r.application_id left join hr_ai_execution x on r.source_type='ai' and x.id=r.source_id and x.tenant_id=r.tenant_id and x.application_id=r.application_id where a.tenant_id=? and a.application_id=? and a.application_record_id=? order by a.round_no,a.found_time,a.id",RecruitmentDb.scope+id)
        val legacy=if(publicOnly||rows.isEmpty())emptyMap()else RecruitmentDb.query(db,"select appointment_id,score,content,recommendation,submitted_at,evaluation_details::text as evaluation_details from hr_evaluation where tenant_id=? and application_id=? and state='submitted' and appointment_id in (${rows.joinToString{"?"}}) order by submitted_at",RecruitmentDb.scope+rows.map{JobRules.positiveId(it["id"])}).associateBy{it["appointmentId"].toString()}
        val teams=if(publicOnly)emptyMap()else InterviewEvaluationSummary.details(db,rows.filter{it["mode"]=="human"}.map{JobRules.positiveId(it["id"])},employee)
        return rows.map{original->
            val aid=JobRules.positiveId(original["id"])
            val team=teams[aid.toString()]
            val multi=team!=null&&team["expectedCount"].toString().toInt()>1
            val old=if(multi)null else legacy[original["id"].toString()]
            val row=if(original["resultId"]==null&&old!=null)original+mapOf("legacyEvaluation" to true,"score" to old["score"],"content" to old["content"],"submittedAt" to old["submittedAt"],"legacyRecommendation" to old["recommendation"],"evaluationDetails" to old["evaluationDetails"],"recommendation" to old["recommendation"])else original
            val public=row.filterKeys{key->(!publicOnly||key !in setOf("content","score","employeeName","sourceType","interviewId","evaluationDetails","recommendation"))&&(key!="meetingUrl"||row["state"]=="confirmed"&&row["meetingState"] in setOf("manual_ready","auto_ready"))}
            public+mapOf("roundLabel" to name(row["roundNo"].toString().toInt()),"conclusionLabel" to if(row["legacyEvaluation"]==true)when(row["legacyRecommendation"]){"hire"->"历史建议：录用";"hold"->"历史建议：待议";"review"->"历史建议：复核";"pass"->"历史建议：通过";"reject"->"历史建议：不通过";else->"历史评价"}else if(publicOnly&&row["conclusion"]=="reserve")"面试已完成，等待后续安排"else if(publicOnly)CandidateProgress.conclusion(row["conclusion"])else conclusion(row["conclusion"]))+(if(team!=null)mapOf("evaluationSummary" to team)else emptyMap())
        }
    }
}
