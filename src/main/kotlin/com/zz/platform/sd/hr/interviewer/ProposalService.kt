package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.settings.CategoryService
import com.zz.platform.sd.hr.ai.InternalAgents
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import java.time.LocalDateTime

@Component
class ProposalService(private val applications:ApplicationService,private val interviewers:InterviewerService,private val slots:AvailableSlotService,private val categories:CategoryService,private val schedules:SchedulingService,private val agents:InternalAgents,private val participants:InterviewParticipantService){
    private val columns="id,mode,application_record_id,interviewer_id,round_no,parent_appointment_id,final_appointment_id,chosen_option_id,source_revision,interviewer_revision,duration_minutes,category_id,range_start,range_end,expires_at,state,revision,staff_confirmed_at,candidate_confirmed_at,reason,confirmation_details::text as confirmation_details"
    fun row(id:Long,db:AnylineService<*> = RecruitmentDb.db(),lock:Boolean=false):Map<String,Any?> {
        val result=RecruitmentDb.row(db,"hr_schedule_proposal",id,columns,lock)
        return result+mapOf("confirmationDetails" to RecruitmentDb.jsonMap(result["confirmationDetails"]))
    }
    private fun options(id:Long,db:AnylineService<*> = RecruitmentDb.db())=RecruitmentDb.query(db,"select id,start_at,end_at,staff_state from hr_schedule_option where tenant_id=? and application_id=? and proposal_id=? order by start_at,id",RecruitmentDb.scope+id)
    fun tasks(actor:RecruitmentDb.Actor,input:Map<String,Any?> = emptyMap()):Map<String,Any?> {
        com.zz.platform.sd.hr.security.HrAccess.requireEmployee(actor)
        JobRules.rejectUnknown(input,setOf("keyword","state","roundNo","page","pageSize","showAll"))
        val visibility=InterviewerTasks.visibility(input["showAll"])
        val keyword=RecruitmentRules.text(input,"keyword",120);val state=RecruitmentRules.text(input,"state",60)
        if(state.isNotEmpty()&&state !in setOf("transfer_pending","addition_pending","transferred","transfer_declined","addition_declined","withdrawn","awaiting_interviewer","awaiting_candidate","proposed","confirmed","awaiting_evaluation","evaluated","declined","returned_reject","returned_recommend","cancelled","expired","candidate_confirmation_timeout","interviewer_confirmation_timeout","replaced","no_show"))JobRules.fail("面试任务状态无效",400)
        val round=input["roundNo"]?.toString()?.takeIf{it.isNotBlank()}?.let{JobRules.integer(it,"面试轮次",1,10000)}
        val page=JobRules.integer(input["page"]?:1,"页码",1,10000);val pageSize=JobRules.integer(input["pageSize"]?:20,"每页条数",1,100)
        // The schedule view excludes proposals after booking, keeping one row per task stage.
        val source=InterviewerTasks.source(actor.id)
        val conditions=mutableListOf<String>();val values=mutableListOf<Any?>().apply{add(RecruitmentDb.now());addAll(RecruitmentDb.scope);add(actor.id);add(actor.id)}
        if(visibility!=null)conditions+=visibility
        if(keyword.isNotBlank()){conditions+="(task.candidate_name ilike ? or task.job_title ilike ?)";values+="%$keyword%";values+="%$keyword%"}
        if(state=="expired")conditions+="task.phase in ('expired','candidate_confirmation_timeout','interviewer_confirmation_timeout')"else if(state.isNotBlank()){conditions+="task.phase=?";values+=state}
        if(round!=null){conditions+="task.round_no=?";values+=round}
        val filtered="select * from ($source) task"+if(conditions.isEmpty())""else" where "+conditions.joinToString(" and ")
        val total=RecruitmentDb.query("select count(*) as n from ($filtered) counted",values).single()["n"].toString().toLong()
        val navi=org.anyline.entity.DefaultPageNavi().apply{scope(((page-1)*pageSize).toLong(),(page*pageSize-1).toLong())}
        val rows=RecruitmentDb.db().selects("$filtered order by task.update_time desc,task.id desc",configs{params(*values.toTypedArray());setPageNavi(navi)}).map{row->row.entries.associate{(key,value)->
            val field=Regex("_([a-z])").replace(key.lowercase()){it.groupValues[1].uppercase()}
            field to RecruitmentDb.normalizeValue(key.lowercase(),value)
        }}
        return mapOf("rows" to rows,"total" to total,"page" to page,"pageSize" to pageSize,"proposals" to rows.filter{it["recordKind"]=="proposal"},"appointments" to rows.filter{it["recordKind"]=="appointment"})
    }
    fun adminList(actor:RecruitmentDb.Actor):List<Map<String,Any?>> {
        val ids=com.zz.platform.sd.hr.security.HrAccess.jobIds(actor,setOf(com.zz.platform.sd.hr.security.HrAccess.RECRUITER));val filter=if(ids==null)""else" and a.job_id in (${ids.ifEmpty{listOf(-1L)}.joinToString{"?"}})"
        return RecruitmentDb.query("select p.id,p.application_record_id,p.round_no,p.mode,p.state,p.revision,p.expires_at,i.employee_name,final.state as appointment_state,a.snapshot::text as snapshot from hr_schedule_proposal p left join hr_interviewer i on i.id=p.interviewer_id and i.tenant_id=p.tenant_id and i.application_id=p.application_id join hr_application a on a.id=p.application_record_id left join hr_appointment final on final.id=p.final_appointment_id and final.tenant_id=p.tenant_id and final.application_id=p.application_id where p.tenant_id=? and p.application_id=? and a.archived=false "+filter+" order by p.found_time desc limit 200",RecruitmentDb.scope+ids?.ifEmpty{listOf(-1L)}.orEmpty()).map{row->val snapshot=RecruitmentDb.jsonMap(row["snapshot"]);row.filterKeys{it!="snapshot"}+mapOf("jobTitle" to RecruitmentDb.jsonMap(snapshot["job"])["title"],"candidateName" to RecruitmentDb.jsonMap(snapshot["profile"])["name"])}
    }
    fun staffDetail(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("kind","id"));val id=JobRules.positiveId(input["id"])
        com.zz.platform.sd.hr.security.HrAccess.requireEmployee(actor)
        val db=RecruitmentDb.db()
        if(input["kind"]=="participant_invitation")return participants.invitationDetail(id,actor)
        val historical=if(input["kind"]=="appointment")InterviewParticipantService.people(db,id).firstOrNull{it["participantId"].toString()==actor.id.toString()&&it["assignmentState"]=="transferred"}else null
        if(input["kind"]=="proposal"){
            val proposal=row(id,db);assigned(proposal,actor,db)
            if(proposal["finalAppointmentId"]!=null&&!InterviewParticipantService.active(db,JobRules.positiveId(proposal["finalAppointmentId"]),actor.id))return staffDetail(mapOf("kind" to "appointment","id" to proposal["finalAppointmentId"]),actor)+mapOf("id" to id.toString(),"appointmentId" to proposal["finalAppointmentId"])
            val feedback=RecruitmentDb.jsonMap(proposal["confirmationDetails"])["staffResponse"]
            // A finished assignment retains its feedback receipt, not continuing access to the resume.
            if(feedback!=null&&proposal["state"] in setOf("declined","cancelled")){
                val summary=RecruitmentDb.query(db,"select snapshot->'job'->>'title' as title,snapshot->'profile'->>'name' as name from hr_application where tenant_id=? and application_id=? and id=? and archived=false",RecruitmentDb.scope+JobRules.positiveId(proposal["applicationRecordId"])).firstOrNull()?:JobRules.fail("投递记录不存在",404)
                return proposal.filterKeys{it!="confirmationDetails"}+mapOf("staffResponse" to feedback,"job" to mapOf("title" to summary["title"]),"profile" to mapOf("name" to summary["name"]))
            }
        }
        val record=when(input["kind"]){
            "proposal"->detail(id,actor,true)
            "appointment"->{val found=RecruitmentDb.query(db,"select a.id,a.application_record_id,a.participant_revision,a.evaluation_frozen_at,a.round_no,a.mode,a.state,a.revision,a.start_at,a.end_at,a.meeting_url,a.meeting_state,a.meeting_provider,a.meeting_mode,a.meeting_address,a.interview_id from hr_appointment a join hr_appointment_participant p on p.appointment_id=a.id and p.tenant_id=a.tenant_id and p.application_id=a.application_id where a.tenant_id=? and a.application_id=? and a.id=? and p.kind='employee' and p.assignment_state in ('active','transferred') and p.participant_id=?",RecruitmentDb.scope+listOf(id,actor.id)).firstOrNull()?:JobRules.fail("不是本次面试的参与者",403)
                (if(historical==null)found else found.filterKeys{it !in setOf("meetingUrl","interviewId")}+mapOf("appointmentState" to found["state"],"state" to "transferred","phase" to "transferred"))+("evaluation" to RecruitmentDb.query(db,"select id,state,revision,score,recommendation,content,evaluation_details::text as evaluation_details from hr_evaluation where tenant_id=? and application_id=? and appointment_id=? and employee_id=?",RecruitmentDb.scope+listOf(id,actor.id)).firstOrNull())}
            else->JobRules.fail("任务类型无效",400)
        }
        val app=applications.owned(db,JobRules.positiveId(record["applicationRecordId"]),actor);val snapshot=RecruitmentDb.jsonMap(app["snapshot"])
        val team=if(input["kind"]=="appointment")mapOf("myEmployeeId" to actor.id.toString(),"interviewers" to InterviewParticipantService.people(db,id),"participantInvitations" to InterviewParticipantService.invitations(db,id),"evaluationSummary" to InterviewEvaluationSummary.detail(db,id,actor.id),"canChangeParticipants" to (InterviewParticipantRules.mutable(record)&&!InterviewParticipantService.hasPendingTransfer(db,id,actor.id)))else emptyMap()
        return record+team+InterviewTaskContext.read(db,app,actor.id)+mapOf("calendar" to if(input["kind"]=="appointment")CalendarSync.info(db,id)else null,"profile" to snapshot["profile"],"job" to snapshot["job"],"resumeData" to snapshot["resumeData"],"evaluatorName" to actor.name,"resumeText" to snapshot["resumeText"],"assetId" to snapshot["assetId"])+(if(historical==null)emptyMap()else mapOf("historicalAssignment" to true,"readOnly" to true,"appointmentId" to id.toString(),"transferredAt" to historical["transferredAt"],"canChangeParticipants" to false,"message" to "本场面试已转交，仅可查看详情。"))
    }
    fun staffDownload(input:Map<String,Any?>,actor:RecruitmentDb.Actor,assets:AssetService):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("kind","id","assetId"))
        val record=staffDetail(input.filterKeys{it!="assetId"},actor)
        if(input["kind"]=="participant_invitation"&&record["assetId"]==null)JobRules.fail("邀请已处理或失效，简历访问已结束",403)
        val root=JobRules.positiveId(record["assetId"])
        val target=ResumePreviewFiles.select(root,assets.resumeFiles(root),input["assetId"])
        return assets.downloadTicket(target,actor,interviewAppointmentId=when(input["kind"]){"appointment"->JobRules.positiveId(record["id"]);"participant_invitation"->JobRules.positiveId(record["appointmentId"]);else->record["appointmentId"]?.let{JobRules.positiveId(it)}})
    }
    private fun assigned(proposal:Map<String,Any?>,actor:RecruitmentDb.Actor,db:AnylineService<*>,lock:Boolean=false):Map<String,Any?> {
        val profile=interviewers.row(JobRules.positiveId(proposal["interviewerId"]),db,lock)
        if(actor.type!="employee"||profile["employeeId"].toString()!=actor.id.toString())JobRules.fail("不是本次排期的面试官",403)
        return profile
    }
    fun detail(id:Long,actor:RecruitmentDb.Actor,staff:Boolean=false):Map<String,Any?> {
        val db=RecruitmentDb.db();val proposal=row(id,db)
        if(staff)assigned(proposal,actor,db)
        val app=applications.owned(db,JobRules.positiveId(proposal["applicationRecordId"]),actor)
        val profile=proposal["interviewerId"]?.let{interviewers.row(JobRules.positiveId(it),db)}
        val job=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(app["snapshot"])["job"])
        val choices=options(id,db)
        val ranges=ScheduleMath.merge(choices.filter{it["staffState"]=="offered"}.map{ScheduleMath.Interval(RecruitmentDb.instant(it["startAt"]),RecruitmentDb.instant(it["endAt"]))})
        val facts=RecruitmentDb.jsonMap(proposal["confirmationDetails"])
        val visible=if(staff)proposal.filterKeys{it!="confirmationDetails"}else proposal
        val history=if(staff)emptyList()else RecruitmentDb.query(db,"select operation,metadata::text as metadata,founder_name,found_time from hr_audit where tenant_id=? and application_id=? and entity_type='schedule_confirmation' and entity_id=? order by found_time,id",RecruitmentDb.scope+id).map{it+mapOf("metadata" to RecruitmentDb.jsonMap(it["metadata"]))}
        return visible+mapOf("canResendCandidateConfirmation" to (proposal["sourceRevision"].toString()==app["revision"].toString()&&app["state"] !in RecruitmentRules.terminal&&SchedulingRules.canResendCandidateConfirmation(proposal,choices,RecruitmentDb.now())),"phase" to InterviewerTasks.proposalPhase(proposal),"candidateSelection" to ConfirmationRules.publicCandidate(facts),"staffResponse" to facts["staffResponse"],"recommendationOptions" to if(staff&&proposal["state"]=="awaiting_interviewer")recommendationOptions(db,actor)else emptyList<Map<String,Any?>>(),"confirmationHistory" to history,"candidateName" to RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(app["snapshot"])["profile"])["name"],"employeeName" to profile?.get("employeeName"),"jobTitle" to job["title"],"options" to choices,"interviewerAvailability" to profile?.let{interviewers.timeSettings(JobRules.positiveId(it["id"]),db)},"availableRanges" to ranges.map{mapOf("startAt" to it.start.toString()+"Z","endAt" to it.end.toString()+"Z")},"defaultDurationMinutes" to SchedulingRules.duration(proposal["durationMinutes"]),"minimumDurationMinutes" to 1)
    }
    private fun cancelNotices(db:AnylineService<*>,id:Long,actor:RecruitmentDb.Actor){RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled","leaseUntil" to null),"proposal_id=? and state in ('pending','blocked','running','retry_wait')",listOf(id),actor)}
    private fun notice(db:AnylineService<*>,proposalId:Long,revision:Int,appId:Long,uid:Long,kind:String,event:String,actor:RecruitmentDb.Actor){
        for(channel in listOf("in_app",if(kind=="employee")"wecom"else"wechat"))RecruitmentDb.insert(db,"hr_notification_task",mapOf("applicationRecordId" to appId,"proposalId" to proposalId,"proposalRevision" to revision,"eventType" to event,"recipientKind" to kind,"recipientId" to uid,"channel" to channel,"state" to "pending","dedupeKey" to "proposal:$proposalId:$revision:$event:$kind:$uid:$channel","payload" to RecruitmentDb.encode(mapOf("title" to "面试时间待确认","text" to if(kind=="employee")"请查看本次排期及应聘者确认进度，确认具体面试时间。"else"已提供可选时间，请选择一个面试时段。","proposalId" to proposalId.toString())),"availableAt" to RecruitmentDb.now()),actor)
    }
    fun fallback(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","reason"))
        val id=JobRules.positiveId(input["id"]);val reason=RecruitmentRules.text(input,"reason",1000,true)
        if(reason.length<5)JobRules.fail("请具体说明数字人不可用及转人工原因",400)
        val initial=RecruitmentDb.row(RecruitmentDb.db(),"hr_appointment",id,"id,application_record_id")
        return RecruitmentDb.tx{db->
            val app=applications.managed(db,JobRules.positiveId(initial["applicationRecordId"]),actor,true)
            val candidate=RecruitmentDb.row(db,"hr_appointment",id,"id,interview_id")
            val iid=JobRules.positiveId(candidate["interviewId"])
            val interview=RecruitmentDb.row(db,"hr_interview",iid,"id,application_record_id,state,mode,quality::text as quality",true)
            val old=RecruitmentDb.row(db,"hr_appointment",id,"id,application_record_id,round_no,state,mode,revision",true)
            RecruitmentRules.checkRevision(old,input)
            if(old["mode"]=="human"||old["state"] !in setOf("confirmed","proposed")||app["state"] !in (InterviewFlow.scheduled+setOf("first_review","interview_evaluation")))JobRules.fail("仅未完成数字人面试可转人工",409)
            if(interview["applicationRecordId"].toString()!=app["id"].toString()||interview["state"] !in setOf("await_provider","ready","technical_interrupted"))JobRules.fail("当前会话仍在进行或已完成，需先核实技术终止",409)
            RecruitmentDb.update(db,"hr_interview",iid,mapOf("state" to "cancelled","leaseHash" to null,"leaseUntil" to null,"quality" to RecruitmentDb.encode(RecruitmentDb.jsonMap(interview["quality"])+mapOf("fallbackReason" to reason,"complete" to false,"externalStopConfirmed" to false))),actor)
            RecruitmentDb.updateWhere(db,"hr_appointment",mapOf("state" to "cancelled"),"application_record_id=? and round_no=? and state in ('confirmed','proposed')",listOf(JobRules.positiveId(app["id"]),old["roundNo"]),actor,true)
            RecruitmentDb.updateWhere(db,"hr_interview",mapOf("state" to "cancelled","leaseHash" to null,"leaseUntil" to null),"application_record_id=? and state in ('await_provider','ready')",listOf(JobRules.positiveId(app["id"])),actor,true)
            RecruitmentDb.updateWhere(db,"hr_ai_execution",mapOf("state" to "cancelled","leaseUntil" to null),"application_record_id=? and kind in ('questions','score','report') and state in ('pending','blocked','running','retry_wait','unknown')",listOf(JobRules.positiveId(app["id"])),actor)
            RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled","leaseUntil" to null),"application_record_id=? and state in ('pending','blocked','running','retry_wait')",listOf(JobRules.positiveId(app["id"])),actor)
            RecruitmentDb.update(db,"hr_application",JobRules.positiveId(app["id"]),mapOf("currentRoundNo" to old["roundNo"],"currentAppointmentId" to null),actor)
            applications.event(db,app,"digital_fallback","waiting_interview",reason,actor,mapOf("oldInterviewId" to iid.toString(),"oldAppointmentId" to id.toString(),"mode" to "human","externalStopConfirmed" to false))
            mapOf("ok" to true,"state" to "waiting_interview","applicationId" to app["id"])
        }
    }
    fun offer(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("applicationId","expectedRevision","interviewerId","interviewerRevision","from","to","reason","parentAppointmentId","durationMinutes","manualSlots","expiresAt"))
        val appId=JobRules.positiveId(input["applicationId"]);val iid=JobRules.positiveId(input["interviewerId"])
        val duration=SchedulingRules.duration(input["durationMinutes"])
        val manual=input["manualSlots"]?.let{SchedulingRules.manualSlots(it,duration)}
        val from=manual?.first()?.start?:RecruitmentDb.instant(input["from"]);val to=manual?.last()?.end?:RecruitmentDb.instant(input["to"])
        SchedulingRules.range(from,to)
        val reason=RecruitmentRules.text(input,"reason",1000)
        val parent=input["parentAppointmentId"]?.let{JobRules.positiveId(it)}
        val eligible=interviewers.eligibleEmployeeIds()
        val id=RecruitmentDb.tx{db->
            val app=applications.managed(db,appId,actor,true);RecruitmentRules.checkRevision(app,input);com.zz.platform.sd.hr.offer.OfferLifecycle.guardInterview(db,appId)
            val round=if(parent!=null)InterviewFlow.round(app)else InterviewFlow.nextRound(app)
            if(app["state"] !in (if(parent==null)InterviewFlow.waiting else InterviewFlow.scheduled))JobRules.fail("当前阶段不能提交人工排期",409)
            if(parent==null&&RecruitmentDb.query(db,"select id from hr_appointment where tenant_id=? and application_id=? and application_record_id=? and round_no=? and (state='confirmed' or state='proposed' and expires_at>?)",RecruitmentDb.scope+listOf(appId,round,RecruitmentDb.now())).isNotEmpty())JobRules.fail("本轮已有待确认或正式安排，请先处理原安排",409)
            if(parent!=null){val old=RecruitmentDb.row(db,"hr_appointment",parent,"id,application_record_id,round_no,state,mode",true)
                if(old["applicationRecordId"].toString()!=appId.toString()||old["roundNo"].toString()!=round.toString()||old["state"]!="confirmed"||old["mode"]!="human")JobRules.fail("仅有效的同轮人工安排可通过此入口改期",409)}
            categories.lock(db);val profile=interviewers.row(iid,db,true)
            if(profile["enabled"]!=true||JobRules.positiveId(profile["employeeId"]) !in eligible||profile["revision"].toString()!=input["interviewerRevision"]?.toString())JobRules.fail("面试官资格或时间配置已变化，请重新生成",409)
            val jobId=slots.job(app)
            if(!InterviewerRules.allowsRound(profile,round))JobRules.fail("面试官不参加${InterviewFlow.name(round)}，请重新选择面试官",409)
            if(!slots.matched(db,iid,jobId))JobRules.fail("面试官未配置为该职位的可面试官",409)
            val job=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(app["snapshot"])["job"])
            val previous=RecruitmentDb.query(db,"select id,expires_at from hr_schedule_proposal where tenant_id=? and application_id=? and application_record_id=? and state in ('awaiting_interviewer','awaiting_candidate') for update",RecruitmentDb.scope+appId)
            for(old in previous){if(RecruitmentDb.instant(old["expiresAt"])>RecruitmentDb.now())JobRules.fail("已有有效排期方案，请先处理或取消",409);RecruitmentDb.update(db,"hr_schedule_proposal",JobRules.positiveId(old["id"]),mapOf("state" to "expired"),actor);cancelNotices(db,JobRules.positiveId(old["id"]),actor)}
            val free=slots.calculate(db,app,iid,from,to,parent,if(manual==null)duration else 1,manual!=null)
            if(manual!=null&&manual.any{!ScheduleMath.contains(free,it)})slots.failUnavailable(db,app,iid,manual.filter{!ScheduleMath.contains(free,it)},parent,true)
            val historical=if(manual==null&&free.isEmpty())SchedulingRules.historicalRange(from,to,duration,RecruitmentDb.now())else null
            val available=manual?:historical?.let{listOf(it)}?:free
            if(available.isEmpty())JobRules.fail("没有可用时段，请调整范围或面试官设置",409)
            if(available.size>3000)JobRules.fail("候选时段过多，请缩小范围",413)
            val source=when {
                manual!=null->mapOf("timeSource" to "manual","manualSlots" to manual.map{ConfirmationRules.slot(it)})
                historical!=null->mapOf("timeSource" to "historical","historicalRanges" to listOf(ConfirmationRules.slot(historical)))
                else->emptyMap<String,Any?>()
            }
            val saved=RecruitmentDb.insert(db,"hr_schedule_proposal",mapOf("applicationRecordId" to appId,"interviewerId" to iid,"roundNo" to round,"mode" to "human","parentAppointmentId" to parent,"sourceRevision" to app["revision"].toString().toInt()+1,"interviewerRevision" to profile["revision"].toString().toInt(),"durationMinutes" to duration,"categoryId" to job["categoryId"]?.let{JobRules.positiveId(it,"历史职位分类")},"rangeStart" to from,"rangeEnd" to to,"confirmationDetails" to RecruitmentDb.encode(source+if(input["expiresAt"]==null)emptyMap()else mapOf("customConfirmationDeadline" to true)),"expiresAt" to SchedulingRules.expires(RecruitmentDb.now(),input["expiresAt"]),"state" to "awaiting_interviewer","revision" to 1,"reason" to reason),actor)
            available.forEach{RecruitmentDb.insert(db,"hr_schedule_option",mapOf("proposalId" to saved,"startAt" to it.start,"endAt" to it.end,"staffState" to "offered"),actor)}
            applications.event(db,app,"interview_proposed",if(parent==null)"interview_confirming"else app["state"].toString(),"",actor,mapOf("roundNo" to round))
            RecruitmentDb.update(db,"hr_application",appId,mapOf("currentRoundNo" to round),actor)
            notice(db,saved,1,appId,JobRules.positiveId(profile["employeeId"]),"employee","proposal_staff",actor);saved
        };return detail(id,actor)
    }
    fun digitalOffer(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("applicationId","expectedRevision","slots","reason","parentAppointmentId","expiresAt"))
        val raw=input["slots"] as? List<*>?:JobRules.fail("请选择备选时段",400)
        if(raw.size !in 1..12)JobRules.fail("请选择1至12个备选时段",400)
        val choices=raw.map{entry->val item=(entry as? Map<*,*>)?.entries?.associate{it.key.toString() to it.value}?:JobRules.fail("时段格式无效",400);JobRules.rejectUnknown(item,setOf("startAt","endAt"));val start=RecruitmentDb.instant(item["startAt"]);val end=RecruitmentDb.instant(item["endAt"]);RecruitmentRules.interval(start,end);if(start<RecruitmentDb.now().plusMinutes(2)||end>RecruitmentDb.now().plusDays(90))JobRules.fail("请选择未来90天内的时段",400);ScheduleMath.Interval(start,end)}.sortedBy{it.start}
        if(choices.zipWithNext().any{(a,b)->a.end>b.start})JobRules.fail("备选时段重复或重叠",400)
        val id=RecruitmentDb.tx{db->val app=applications.managed(db,JobRules.positiveId(input["applicationId"]),actor,true);RecruitmentRules.checkRevision(app,input);com.zz.platform.sd.hr.offer.OfferLifecycle.guardInterview(db,JobRules.positiveId(app["id"]))
            val parent=input["parentAppointmentId"]?.let{JobRules.positiveId(it)}
            if(app["state"] !in (if(parent==null)InterviewFlow.waiting else InterviewFlow.scheduled))JobRules.fail("当前不能安排数字人面试",409)
            val round=if(parent==null)InterviewFlow.nextRound(app)else InterviewFlow.round(app)
            if(parent!=null){val old=schedules.row(parent,actor,db,true);if(old["state"]!="confirmed"||old["mode"]!="digital"||old["applicationRecordId"].toString()!=app["id"].toString())JobRules.fail("原数字人安排已变化",409)}
            val appId=JobRules.positiveId(app["id"])
            val previous=RecruitmentDb.query(db,"select id,expires_at from hr_schedule_proposal where tenant_id=? and application_id=? and application_record_id=? and state in ('awaiting_interviewer','awaiting_candidate') for update",RecruitmentDb.scope+appId)
            previous.forEach{if(RecruitmentDb.instant(it["expiresAt"])>RecruitmentDb.now())JobRules.fail("已有有效方案，请先处理",409);RecruitmentDb.update(db,"hr_schedule_proposal",JobRules.positiveId(it["id"]),mapOf("state" to "expired"),actor);cancelNotices(db,JobRules.positiveId(it["id"]),actor)}
            if(parent==null&&RecruitmentDb.query(db,"select id from hr_appointment where tenant_id=? and application_id=? and application_record_id=? and state in ('confirmed','proposed')",RecruitmentDb.scope+appId).isNotEmpty())JobRules.fail("已有有效面试安排",409)
            val saved=RecruitmentDb.insert(db,"hr_schedule_proposal",mapOf("applicationRecordId" to appId,"roundNo" to round,"mode" to "digital","parentAppointmentId" to parent,"sourceRevision" to app["revision"].toString().toInt()+1,"durationMinutes" to 30,"rangeStart" to choices.first().start,"rangeEnd" to choices.last().end,"expiresAt" to SchedulingRules.expires(RecruitmentDb.now(),input["expiresAt"],choices.first().start.minusMinutes(2)),"state" to "awaiting_candidate","reason" to RecruitmentRules.text(input,"reason",1000)),actor)
            choices.forEach{RecruitmentDb.insert(db,"hr_schedule_option",mapOf("proposalId" to saved,"startAt" to it.start,"endAt" to it.end,"staffState" to "accepted"),actor)}
            applications.event(db,app,"interview_proposed",if(parent==null)"interview_confirming"else app["state"].toString(),"",actor,mapOf("roundNo" to round))
            RecruitmentDb.update(db,"hr_application",appId,mapOf("currentRoundNo" to round),actor)
            notice(db,saved,1,appId,JobRules.positiveId(app["candidateId"]),"candidate","proposal_candidate",actor);saved
        };return detail(id,actor)
    }
    private fun chooseDigital(db:AnylineService<*>,app:Map<String,Any?>,proposal:Map<String,Any?>,optionId:Long,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val id=JobRules.positiveId(proposal["id"])
        val option=RecruitmentDb.row(db,"hr_schedule_option",optionId,"id,proposal_id,start_at,end_at,staff_state",true)
        if(option["proposalId"].toString()!=id.toString()||option["staffState"]!="accepted")JobRules.fail("时段不属于本次邀约",409)
        if(ConfirmationRules.interval(RecruitmentDb.jsonMap(proposal["confirmationDetails"])["candidate"])!=ScheduleMath.Interval(RecruitmentDb.instant(option["startAt"]),RecruitmentDb.instant(option["endAt"])))JobRules.fail("应聘者尚未确认该具体时段",409)
        val appointment=schedules.create(db,app,proposal["roundNo"].toString().toInt(),RecruitmentDb.instant(option["startAt"]),RecruitmentDb.instant(option["endAt"]),0,actor,proposal["parentAppointmentId"]?.let{JobRules.positiveId(it)},notifyInvitation=false)
        val aid=JobRules.positiveId(appointment["id"])
        RecruitmentDb.update(db,"hr_appointment",aid,mapOf("proposalId" to id),actor)
        if(actor.type=="candidate")schedules.confirmInside(db,aid,1,actor)else schedules.confirmDigitalOnBehalf(db,aid,1,actor)
        RecruitmentDb.updateWhere(db,"hr_appointment_participant",mapOf("confirmedAt" to RecruitmentDb.instant(proposal["candidateConfirmedAt"])),"appointment_id=? and kind='candidate'",listOf(aid),actor)
        schedules.notify(db,app,aid,2,"confirmed",JobRules.positiveId(app["candidateId"]),"candidate",RecruitmentDb.now(),actor)
        RecruitmentDb.update(db,"hr_schedule_proposal",id,mapOf("state" to "booked","revision" to proposal["revision"].toString().toInt()+1,"chosenOptionId" to optionId,"finalAppointmentId" to aid,"candidateConfirmedAt" to RecruitmentDb.instant(proposal["candidateConfirmedAt"])),actor);cancelNotices(db,id,actor)
        InterviewNotifications.proposal(db,app,id,InterviewNotifications.BOOKED,actor)
        return mapOf("appointmentId" to aid.toString(),"state" to "confirmed","mode" to "digital","duplicate" to false)
    }
    private fun checkPending(proposal:Map<String,Any?>,app:Map<String,Any?>,db:AnylineService<*>,resend:Boolean=false) {
        if(proposal["state"] !in (if(resend)setOf("awaiting_candidate","expired")else setOf("awaiting_interviewer","awaiting_candidate"))||!resend&&RecruitmentDb.instant(proposal["expiresAt"])<=RecruitmentDb.now()||app["state"] in RecruitmentRules.terminal||proposal["sourceRevision"].toString()!=app["revision"].toString())JobRules.fail("排期方案或投递已变化，请刷新或重新安排",409)
        com.zz.platform.sd.hr.offer.OfferLifecycle.guardInterview(db,JobRules.positiveId(app["id"]))
        if(proposal["parentAppointmentId"]!=null){
            val old=RecruitmentDb.row(db,"hr_appointment",JobRules.positiveId(proposal["parentAppointmentId"]),"id,state,application_record_id,round_no,mode",true)
            if(old["state"]!="confirmed"||app["state"] !in InterviewFlow.scheduled||old["applicationRecordId"].toString()!=app["id"].toString()||old["roundNo"].toString()!=proposal["roundNo"].toString()||old["mode"]!=proposal["mode"])JobRules.fail("原面试安排已变化，请重新安排",409)
        }
    }
    private fun profile(db:AnylineService<*>,proposal:Map<String,Any?>):Map<String,Any?> {
        val profile=interviewers.row(JobRules.positiveId(proposal["interviewerId"]),db,true)
        if(JobRules.positiveId(profile["employeeId"]) !in interviewers.eligibleEmployeeIds())JobRules.fail("面试官账号或面试确认权限已停用，请联系 HR 核对",409)
        // Preferences govern new matching; an issued assignment remains valid until
        // explicitly cancelled. Account status and confirmation permission still apply.
        return profile
    }
    private fun manual(proposal:Map<String,Any?>)=RecruitmentDb.jsonMap(proposal["confirmationDetails"])["timeSource"] in setOf("manual","historical")
    private fun validateSelections(db:AnylineService<*>,app:Map<String,Any?>,proposal:Map<String,Any?>,profile:Map<String,Any?>,selected:List<ScheduleMath.Interval>,allowAdditional:Boolean=false):List<ScheduleMath.Interval> {
        val ranges=ScheduleMath.merge(options(JobRules.positiveId(proposal["id"]),db).filter{it["staffState"]=="offered"}.map{ScheduleMath.Interval(RecruitmentDb.instant(it["startAt"]),RecruitmentDb.instant(it["endAt"]))})
        val additional=ConfirmationRules.additionalStaffSlots(ranges,selected)
        if(additional.isNotEmpty()&&!allowAdditional)JobRules.fail("面试时间须在方案提供的时段内",409)
        val ordered=selected.sortedBy{it.start}
        if(ordered.zipWithNext().any{(a,b)->a.end>b.start})JobRules.fail("时间段发生重叠，请调整开始时间或面试时长",400)
        slots.requireNoConflicts(db,app,profile,selected,proposal["parentAppointmentId"]?.let{JobRules.positiveId(it)})
        return additional
    }
    private fun writeCandidate(db:AnylineService<*>,proposal:Map<String,Any?>,slot:ScheduleMath.Interval,fact:Map<String,Any?>,actor:RecruitmentDb.Actor,increment:Boolean=false) {
        val facts=RecruitmentDb.jsonMap(proposal["confirmationDetails"])+mapOf("candidate" to (fact+ConfirmationRules.slot(slot)))
        val values=mapOf("confirmationDetails" to RecruitmentDb.encode(facts),"candidateConfirmedAt" to RecruitmentDb.instant(fact["communicatedAt"]))+
            if(increment)mapOf("revision" to proposal["revision"].toString().toInt()+1,"expiresAt" to if(proposal["mode"]=="human")RecruitmentDb.instant(proposal["expiresAt"])else minOf(RecruitmentDb.instant(proposal["expiresAt"]),slot.start.minusMinutes(2)))else emptyMap()
        RecruitmentDb.update(db,"hr_schedule_proposal",JobRules.positiveId(proposal["id"]),values,actor)
    }
    private fun confirmStaffInside(db:AnylineService<*>,app:Map<String,Any?>,proposal:Map<String,Any?>,selected:List<ScheduleMath.Interval>,fact:Map<String,Any?>,actor:RecruitmentDb.Actor,invalidate:Boolean=false,allowAdditional:Boolean=false) {
        if(proposal["mode"]!="human"||proposal["state"]!="awaiting_interviewer")JobRules.fail("当前无需登记面试官确认",409)
        val profile=profile(db,proposal)
        val additional=validateSelections(db,app,proposal,profile,selected,allowAdditional)
        val id=JobRules.positiveId(proposal["id"])
        var facts=RecruitmentDb.jsonMap(proposal["confirmationDetails"])
        val candidateSlot=ConfirmationRules.interval(facts["candidate"])
        val changed=candidateSlot!=null&&candidateSlot !in selected
        if(changed&&!invalidate)JobRules.fail("应聘者已确认其他具体时间，请明确取消旧确认并重新征求应聘者确认",409)
        if(changed)facts=facts.filterKeys{it!="candidate"}
        facts=facts+mapOf("staff" to (fact+mapOf("slots" to selected.map{ConfirmationRules.slot(it)})),"staffAddedSlots" to additional.map{ConfirmationRules.slot(it)})
        val rows=options(id,db)
        rows.forEach{RecruitmentDb.update(db,"hr_schedule_option",JobRules.positiveId(it["id"]),mapOf("staffState" to "rejected"),actor)}
        selected.forEach{slot->
            val existing=rows.firstOrNull{RecruitmentDb.instant(it["startAt"])==slot.start&&RecruitmentDb.instant(it["endAt"])==slot.end}
            if(existing!=null)RecruitmentDb.update(db,"hr_schedule_option",JobRules.positiveId(existing["id"]),mapOf("staffState" to "accepted"),actor)
            else RecruitmentDb.insert(db,"hr_schedule_option",mapOf("proposalId" to id,"startAt" to slot.start,"endAt" to slot.end,"staffState" to "accepted"),actor)
        }
        val expires=if(facts["customConfirmationDeadline"]==true)RecruitmentDb.instant(proposal["expiresAt"])else SchedulingRules.expires(RecruitmentDb.now())
        RecruitmentDb.update(db,"hr_schedule_proposal",id,mapOf("state" to "awaiting_candidate","revision" to proposal["revision"].toString().toInt()+1,"confirmationDetails" to RecruitmentDb.encode(facts),"staffConfirmedAt" to RecruitmentDb.instant(fact["communicatedAt"]),"candidateConfirmedAt" to if(changed)null else proposal["candidateConfirmedAt"]?.let{RecruitmentDb.instant(it)},"expiresAt" to expires),actor)
        cancelNotices(db,id,actor)
        InterviewNotifications.proposal(db,app,id,InterviewNotifications.STAFF_CONFIRMED,actor)
    }
    private fun settleStaff(db:AnylineService<*>,app:Map<String,Any?>,id:Long,actor:RecruitmentDb.Actor) {
        val proposal=row(id,db)
        val agreed=ConfirmationRules.interval(RecruitmentDb.jsonMap(proposal["confirmationDetails"])["candidate"])
        if(agreed!=null){
            val option=options(id,db).single{it["staffState"]=="accepted"&&RecruitmentDb.instant(it["startAt"])==agreed.start&&RecruitmentDb.instant(it["endAt"])==agreed.end}
            chooseInside(db,app,proposal,JobRules.positiveId(option["id"]),actor)
        }else notice(db,id,proposal["revision"].toString().toInt(),JobRules.positiveId(app["id"]),JobRules.positiveId(app["candidateId"]),"candidate","proposal_candidate",actor)
    }
    private fun auditConfirmation(db:AnylineService<*>,before:Map<String,Any?>,actor:RecruitmentDb.Actor,operation:String) {
        val after=row(JobRules.positiveId(before["id"]),db)
        RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "schedule_confirmation","entityId" to JobRules.positiveId(before["id"]),"operation" to operation,"reason" to if(operation=="hr_offline")"HR登记线下沟通确认"else"本人线上确认面试时间","metadata" to RecruitmentDb.encode(mapOf("before" to RecruitmentDb.jsonMap(before["confirmationDetails"]).filterKeys{it!="lastRegistration"},"after" to RecruitmentDb.jsonMap(after["confirmationDetails"]).filterKeys{it!="lastRegistration"},"fromRevision" to before["revision"],"toRevision" to after["revision"]))),actor)
    }
    fun confirmStaff(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","selections","optionIds","invalidateCandidateConfirmation"));val id=JobRules.positiveId(input["id"])
        if(input.containsKey("selections")&&input.containsKey("optionIds"))JobRules.fail("请提交一组明确的面试时间",400)
        com.zz.platform.sd.hr.security.HrAccess.requireEmployee(actor)
        RecruitmentDb.tx{db->
            val preliminary=row(id,db);val app=applications.owned(db,JobRules.positiveId(preliminary["applicationRecordId"]),actor,true);val proposal=row(id,db,true)
            assigned(proposal,actor,db);RecruitmentRules.checkRevision(proposal,input);checkPending(proposal,app,db)
            val selected=if(input.containsKey("selections"))ConfirmationRules.selections(input["selections"])else{
                val ids=(input["optionIds"] as? List<*>)?.map{JobRules.positiveId(it)}?:JobRules.fail("请确定面试时间",400)
                if(ids.isEmpty()||ids.size>3000||ids.distinct().size!=ids.size)JobRules.fail("面试时间数量无效或重复",400)
                val rows=options(id,db)
                ids.map{oid->val option=rows.firstOrNull{JobRules.positiveId(it["id"])==oid&&it["staffState"]=="offered"}?:JobRules.fail("时段不属于该方案",409);ScheduleMath.interview(RecruitmentDb.instant(option["startAt"]),proposal["durationMinutes"])}
            }
            confirmStaffInside(db,app,proposal,selected,ConfirmationRules.online(actor,RecruitmentDb.now()),actor,input["invalidateCandidateConfirmation"]==true,allowAdditional=true)
            settleStaff(db,app,id,actor);auditConfirmation(db,proposal,actor,"online_staff")
        }
        return detail(id,actor,true)
    }
    fun resendCandidateConfirmation(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","action"))
        if(actor.type!="employee"||actor.id<=0)JobRules.fail("仅招聘HR可重新发送确认",403)
        val id=JobRules.positiveId(input["id"])
        return RecruitmentDb.tx{db->
            val initial=row(id,db);val app=applications.managed(db,JobRules.positiveId(initial["applicationRecordId"]),actor,true)
            val before=row(id,db,true);RecruitmentRules.checkRevision(before,input);checkPending(before,app,db,resend=true)
            val now=RecruitmentDb.now();val choices=options(id,db)
            if(!SchedulingRules.canResendCandidateConfirmation(before,choices,now))JobRules.fail("仅应聘者确认超时且面试官确认时段尚未全部结束的方案可重新发送",409)
            val expires=SchedulingRules.candidateResendExpires(now,choices)
            val facts=RecruitmentDb.jsonMap(before["confirmationDetails"])+mapOf("candidateConfirmationResentAt" to (now.toString()+"Z"))
            val revision=before["revision"].toString().toInt()+1
            RecruitmentDb.update(db,"hr_schedule_proposal",id,mapOf("state" to "awaiting_candidate","revision" to revision,"expiresAt" to expires,"confirmationDetails" to RecruitmentDb.encode(facts)),actor)
            cancelNotices(db,id,actor)
            notice(db,id,revision,JobRules.positiveId(app["id"]),JobRules.positiveId(app["candidateId"]),"candidate","proposal_candidate",actor)
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "schedule_confirmation","entityId" to id,"operation" to "resend_candidate","reason" to "应聘者确认超时，重新发送确认","metadata" to RecruitmentDb.encode(mapOf("fromRevision" to before["revision"],"toRevision" to revision,"previousExpiresAt" to before["expiresAt"],"expiresAt" to (expires.toString()+"Z")))),actor)
            registrationResult(row(id,db),false)
        }
    }
    fun registerConfirmation(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        // Reuse the existing confirmation button and its exact framework permission.
        if(input["action"]=="resend")return resendCandidateConfirmation(input,actor)
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","target","selections","selection","optionId","communications","verified","invalidateCandidateConfirmation"))
        if(actor.type!="employee")JobRules.fail("仅招聘HR可登记线下确认",403)
        val id=JobRules.positiveId(input["id"]);val expected=JobRules.revision(input)
        val target=RecruitmentRules.text(input,"target",20,true)
        if(target !in setOf("staff","candidate","both")||input["verified"]!=true)JobRules.fail("请选择确认对象，并确认已与所选人员沟通",400)
        val communication=ConfirmationRules.communications(input["communications"],target,actor,RecruitmentDb.now())
        val signature=ConfirmationRules.signature(input)
        return RecruitmentDb.tx{db->
            val initial=row(id,db);val app=applications.managed(db,JobRules.positiveId(initial["applicationRecordId"]),actor,true);val before=row(id,db,true)
            val last=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(before["confirmationDetails"])["lastRegistration"])
            if(last["actorId"]==actor.id.toString()&&last["signature"]==signature&&before["state"] in setOf("awaiting_interviewer","awaiting_candidate","booked")){
                val active=if(before["state"]=="booked")RecruitmentDb.row(db,"hr_appointment",JobRules.positiveId(before["finalAppointmentId"]),"id,state")["state"]=="confirmed"else RecruitmentDb.instant(before["expiresAt"])>RecruitmentDb.now()&&before["sourceRevision"].toString()==app["revision"].toString()
                if(active&&app["state"] !in RecruitmentRules.terminal)return@tx registrationResult(before,true)
            }
            RecruitmentRules.checkRevision(before,input);checkPending(before,app,db)
            if(before["mode"]=="digital"&&target!="candidate")JobRules.fail("数字人面试只需应聘者确认",400)
            val timeKeys=listOf("selections","selection","optionId").filter{input.containsKey(it)}
            if(timeKeys.size!=1)JobRules.fail("请选择一组明确的面试时间",400)
            when(target){
                "staff"->{
                    if(timeKeys.single()!="selections")JobRules.fail("请登记面试官确认的具体备选时间",400)
                    confirmStaffInside(db,app,before,ConfirmationRules.selections(input["selections"]),communication.getValue("staff"),actor,input["invalidateCandidateConfirmation"]==true)
                    settleStaff(db,app,id,actor)
                }
                else->{
                    if(timeKeys.single()=="selections")JobRules.fail("应聘者或双方确认须选定唯一时间",400)
                    if(before["state"]=="awaiting_candidate"){
                        if(timeKeys.single()!="optionId")JobRules.fail("请选择面试官已确认的具体时段",400)
                        val option=options(id,db).firstOrNull{it["id"].toString()==input["optionId"].toString()&&it["staffState"]=="accepted"}?:JobRules.fail("时段不属于本次已确认选项",409)
                        val slot=ScheduleMath.Interval(RecruitmentDb.instant(option["startAt"]),RecruitmentDb.instant(option["endAt"]))
                        if(target=="both"){
                            val facts=RecruitmentDb.jsonMap(before["confirmationDetails"])+mapOf("staff" to (communication.getValue("staff")+mapOf("slots" to listOf(ConfirmationRules.slot(slot)))))
                            RecruitmentDb.update(db,"hr_schedule_proposal",id,mapOf("confirmationDetails" to RecruitmentDb.encode(facts),"staffConfirmedAt" to RecruitmentDb.instant(communication.getValue("staff")["communicatedAt"])),actor)
                        }
                        writeCandidate(db,row(id,db),slot,communication.getValue("candidate"),actor)
                        chooseInside(db,app,row(id,db),JobRules.positiveId(option["id"]),actor)
                    }else{
                        if(before["mode"]!="human"||timeKeys.single()!="selection")JobRules.fail("请登记唯一的具体面试时间",400)
                        val slot=ConfirmationRules.selection(input["selection"])
                        val old=ConfirmationRules.interval(RecruitmentDb.jsonMap(before["confirmationDetails"])["candidate"])
                        if(old!=null&&old!=slot&&target!="both")JobRules.fail("应聘者已经确认其他时间，请取消原方案后重新安排",409)
                        validateSelections(db,app,before,profile(db,before),listOf(slot))
                        writeCandidate(db,before,slot,communication.getValue("candidate"),actor,target=="candidate")
                        if(target=="both"){
                            confirmStaffInside(db,app,row(id,db),listOf(slot),communication.getValue("staff"),actor)
                            settleStaff(db,app,id,actor)
                        }else{
                            cancelNotices(db,id,actor)
                            val next=row(id,db);val interviewer=interviewers.row(JobRules.positiveId(before["interviewerId"]),db)
                            notice(db,id,next["revision"].toString().toInt(),JobRules.positiveId(app["id"]),JobRules.positiveId(interviewer["employeeId"]),"employee","proposal_staff",actor)
                        }
                    }
                }
            }
            val after=row(id,db)
            val facts=RecruitmentDb.jsonMap(after["confirmationDetails"])+mapOf("lastRegistration" to mapOf("signature" to signature,"actorId" to actor.id.toString(),"expectedRevision" to expected))
            RecruitmentDb.update(db,"hr_schedule_proposal",id,mapOf("confirmationDetails" to RecruitmentDb.encode(facts)),actor)
            auditConfirmation(db,before,actor,"hr_offline")
            registrationResult(row(id,db),false)
        }
    }
    private fun registrationResult(proposal:Map<String,Any?>,duplicate:Boolean)=mapOf("proposalId" to proposal["id"],"state" to proposal["state"],"revision" to proposal["revision"],"appointmentId" to proposal["finalAppointmentId"],"duplicate" to duplicate)
    fun candidateOptions(appId:Long,actor:RecruitmentDb.Actor):List<Map<String,Any?>> {
        val db=RecruitmentDb.db();applications.owned(db,appId,actor)
        return RecruitmentDb.query(db,"select $columns from hr_schedule_proposal where tenant_id=? and application_id=? and application_record_id=? and (state='awaiting_candidate' or state='awaiting_interviewer' and candidate_confirmed_at is not null) and expires_at>?",RecruitmentDb.scope+listOf(appId,RecruitmentDb.now())).map{proposal->
            mapOf("id" to proposal["id"],"roundNo" to proposal["roundNo"],"mode" to proposal["mode"],"state" to proposal["state"],"revision" to proposal["revision"],"expiresAt" to proposal["expiresAt"],"candidateSelection" to ConfirmationRules.publicCandidate(RecruitmentDb.jsonMap(proposal["confirmationDetails"])),"options" to if(proposal["state"]=="awaiting_candidate")options(JobRules.positiveId(proposal["id"]),db).filter{it["staffState"]=="accepted"&&(proposal["mode"]=="human"||RecruitmentDb.instant(it["startAt"])>RecruitmentDb.now().plusMinutes(2))&&(RecruitmentDb.jsonMap(proposal["confirmationDetails"])["candidateConfirmationResentAt"]==null||RecruitmentDb.instant(it["endAt"])>RecruitmentDb.now())}else emptyList())
        }
    }
    private fun resourceLocks(db:AnylineService<*>,candidate:Long,employee:Long,start:LocalDateTime,end:LocalDateTime){
        val dates=generateSequence(start.toLocalDate()){it.plusDays(1)}.takeWhile{it<=end.minusNanos(1).toLocalDate()}.toList()
        listOf("candidate" to candidate,"employee" to employee).flatMap{(kind,uid)->dates.map{"hr:${RecruitmentDb.scope[0]}:$kind:$uid:$it"}}.sorted().forEach{RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf(it))}
        RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("hr:${RecruitmentDb.scope[0]}:employee-week:$employee:${ScheduleMath.week(start)}"))
    }
    fun choose(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","optionId"));if(actor.type!="candidate")JobRules.fail("请由应聘者本人选择时间",403)
        val id=JobRules.positiveId(input["id"]);val optionId=JobRules.positiveId(input["optionId"])
        return RecruitmentDb.tx{db->
            val preliminary=row(id,db);val app=applications.owned(db,JobRules.positiveId(preliminary["applicationRecordId"]),actor,true);val proposal=row(id,db,true)
            if(proposal["state"]=="booked"&&proposal["chosenOptionId"].toString()==optionId.toString()){
                val current=RecruitmentDb.row(db,"hr_appointment",JobRules.positiveId(proposal["finalAppointmentId"]),"id,state")
                if(current["state"]!="confirmed"||app["state"] in RecruitmentRules.terminal)JobRules.fail("面试安排已结束或变化，请刷新",409)
                return@tx mapOf("appointmentId" to proposal["finalAppointmentId"],"duplicate" to true)
            }
            RecruitmentRules.checkRevision(proposal,input);checkPending(proposal,app,db)
            if(proposal["state"]!="awaiting_candidate")JobRules.fail("请等待面试官确定具体时间",409)
            val option=options(id,db).firstOrNull{it["id"].toString()==optionId.toString()&&it["staffState"]=="accepted"}?:JobRules.fail("该时段尚未由面试官确认",409)
            writeCandidate(db,proposal,ScheduleMath.Interval(RecruitmentDb.instant(option["startAt"]),RecruitmentDb.instant(option["endAt"])),ConfirmationRules.online(actor,RecruitmentDb.now()),actor)
            val result=chooseInside(db,app,row(id,db),optionId,actor)
            auditConfirmation(db,proposal,actor,"online_candidate");result
        }
    }
    private fun chooseInside(db:AnylineService<*>,app:Map<String,Any?>,proposal:Map<String,Any?>,optionId:Long,actor:RecruitmentDb.Actor):Map<String,Any?> {
        checkPending(proposal,app,db)
        val id=JobRules.positiveId(proposal["id"])
        if(proposal["state"]!="awaiting_candidate"||proposal["candidateConfirmedAt"]==null)JobRules.fail("双方尚未确认具体时间",409)
        if(proposal["mode"]=="digital")return chooseDigital(db,app,proposal,optionId,actor)
        val profile=profile(db,proposal)
        val option=RecruitmentDb.row(db,"hr_schedule_option",optionId,"id,proposal_id,start_at,end_at,staff_state",true)
        if(option["proposalId"].toString()!=id.toString()||option["staffState"]!="accepted")JobRules.fail("该时段尚未由面试官确认",409)
        val start=RecruitmentDb.instant(option["startAt"]);val end=RecruitmentDb.instant(option["endAt"])
        if(RecruitmentDb.jsonMap(proposal["confirmationDetails"])["candidateConfirmationResentAt"]!=null&&end<=RecruitmentDb.now())JobRules.fail("该面试时段已结束，请选择尚未结束的时段",409)
        if(ConfirmationRules.interval(RecruitmentDb.jsonMap(proposal["confirmationDetails"])["candidate"])!=ScheduleMath.Interval(start,end))JobRules.fail("应聘者尚未确认该具体时段",409)
        val interval=ScheduleMath.Interval(start,end)
        val staffAdded=ConfirmationRules.isStaffAddedSlot(RecruitmentDb.jsonMap(proposal["confirmationDetails"]),interval)
        if(!staffAdded&&(start<RecruitmentDb.instant(proposal["rangeStart"])||end>RecruitmentDb.instant(proposal["rangeEnd"]))||end<=start)JobRules.fail("时段不在本次方案范围内",409)
        if(!staffAdded&&manual(proposal)){
            val facts=RecruitmentDb.jsonMap(proposal["confirmationDetails"])
            val offered=(facts[if(facts["timeSource"]=="historical")"historicalRanges"else"manualSlots"] as? List<*>)?.mapNotNull{ConfirmationRules.interval(it)}?:emptyList()
            if(!ScheduleMath.contains(ScheduleMath.merge(offered),interval))JobRules.fail("时段不在本次指定范围内",409)
        }
        val uid=JobRules.positiveId(profile["employeeId"]);val cid=JobRules.positiveId(app["candidateId"]);val parent=proposal["parentAppointmentId"]?.let{JobRules.positiveId(it)}
        resourceLocks(db,cid,uid,start,end)
        slots.requireNoConflicts(db,app,profile,listOf(interval),parent)
        val round=proposal["roundNo"].toString().toInt()
        if(parent==null&&RecruitmentDb.query(db,"select id from hr_appointment where tenant_id=? and application_id=? and application_record_id=? and round_no=? and (state='confirmed' or state='proposed' and expires_at>?)",RecruitmentDb.scope+listOf(JobRules.positiveId(app["id"]),round,RecruitmentDb.now())).isNotEmpty())JobRules.fail("本轮已有有效安排",409)
        if(parent!=null){val old=RecruitmentDb.row(db,"hr_appointment",parent,"id,state,application_record_id",true);if(old["state"]!="confirmed"||old["applicationRecordId"].toString()!=app["id"].toString())JobRules.fail("原安排已变化",409);RecruitmentDb.update(db,"hr_appointment",parent,mapOf("state" to "replaced"),actor);schedules.cancelTasks(db,parent,actor);RecruitmentDb.updateWhere(db,"hr_interview",mapOf("state" to "cancelled","leaseHash" to null,"leaseUntil" to null),"id=(select interview_id from hr_appointment where tenant_id=? and application_id=? and id=?) and state in ('await_provider','ready')",RecruitmentDb.scope+parent,actor,true)}
        val interviewId:Long
        run{val policy=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(app["snapshot"])["policy"]);interviewId=RecruitmentDb.insert(db,"hr_interview",mapOf("applicationRecordId" to JobRules.positiveId(app["id"]),"candidateId" to cid,"roundNo" to round,"mode" to "human","state" to "await_provider","revision" to 1,"questions" to RecruitmentDb.encode(policy["questions"]?:emptyList<Any>()),"rubric" to RecruitmentDb.encode(policy["rubric"]?:emptyMap<String,Any>()),"quality" to RecruitmentDb.encode(mapOf("providerReady" to false,"source" to "human","complete" to false))),actor)}
        val appointment=RecruitmentDb.insert(db,"hr_appointment",mapOf("organizerEmployeeId" to JobRules.positiveId(RecruitmentDb.row(db,"hr_schedule_proposal",id,"id,founder")["founder"]),"applicationRecordId" to JobRules.positiveId(app["id"]),"candidateId" to cid,"roundNo" to round,"mode" to "human","interviewerId" to JobRules.positiveId(profile["id"]),"proposalId" to id,"interviewId" to interviewId,"parentAppointmentId" to parent,"startAt" to start,"endAt" to end,"expiresAt" to start,"state" to "confirmed","revision" to 1,"bufferMinutes" to 0,"meetingState" to "unprepared","note" to proposal["reason"]),actor)
        for((kind,person) in listOf("candidate" to cid,"employee" to uid))RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to appointment,"kind" to kind,"participantId" to person,"confirmed" to true,"confirmedAt" to RecruitmentDb.instant(proposal[if(kind=="candidate")"candidateConfirmedAt"else"staffConfirmedAt"])),actor)
        applications.event(db,app,"appointment_confirmed","interview_scheduled","双方已确认人工面试时间",actor,mapOf("appointmentId" to appointment.toString(),"proposalId" to id.toString(),"mode" to "human"))
        RecruitmentDb.update(db,"hr_application",JobRules.positiveId(app["id"]),mapOf("currentRoundNo" to round,"currentAppointmentId" to appointment),actor)
        RecruitmentDb.update(db,"hr_schedule_proposal",id,mapOf("state" to "booked","revision" to proposal["revision"].toString().toInt()+1,"chosenOptionId" to optionId,"finalAppointmentId" to appointment,"candidateConfirmedAt" to RecruitmentDb.instant(proposal["candidateConfirmedAt"])),actor);cancelNotices(db,id,actor)

        InterviewNotifications.proposal(db,app,id,InterviewNotifications.BOOKED,actor)
        for((kind,person) in listOf("candidate" to cid,"employee" to uid)){schedules.notify(db,app,appointment,1,"confirmed",person,kind,RecruitmentDb.now(),actor);for(minutes in listOf(1440L,60L,10L)){val due=start.minusMinutes(minutes);if(due>RecruitmentDb.now())schedules.notify(db,app,appointment,1,"reminder_$minutes",person,kind,due,actor)}}
        return mapOf("appointmentId" to appointment.toString(),"state" to "confirmed","mode" to "human","duplicate" to false)
    }
    private fun recommendationOptions(db:AnylineService<*>,actor:RecruitmentDb.Actor):List<Map<String,Any?>> {
        val eligible=interviewers.eligibleEmployeeIds()
        return RecruitmentDb.query(db,"select id,employee_id,employee_name from hr_interviewer where tenant_id=? and application_id=? and enabled=true order by employee_name,id",RecruitmentDb.scope)
            .filter{JobRules.positiveId(it["employeeId"]) in eligible&&it["employeeId"].toString()!=actor.id.toString()}
            .map{mapOf("value" to it["id"].toString(),"label" to it["employeeName"])}
    }
    /** Feedback ends only this proposal. HR decides the next step in interview arrangements. */
    fun respond(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val response=InterviewerResponseRules.validate(input);val id=JobRules.positiveId(input["id"])
        return RecruitmentDb.tx{db->
            val first=row(id,db);val app=applications.owned(db,JobRules.positiveId(first["applicationRecordId"]),actor,true)
            val proposal=row(id,db,true);assigned(proposal,actor,db);RecruitmentRules.checkRevision(proposal,input);checkPending(proposal,app,db)
            if(proposal["state"]!="awaiting_interviewer")JobRules.fail("当前任务已确认或结束，请刷新",409)
            val choices=recommendationOptions(db,actor).associateBy{it["value"].toString()}
            val recommended=response.recommendedIds.map{person->val choice=choices[person.toString()]?:JobRules.fail("推荐面试官已停用或不在可选范围，请重新选择",409);mapOf("id" to person.toString(),"name" to choice["label"])}
            val feedback=mapOf("type" to response.type,"reason" to response.reason,"recommendedInterviewers" to recommended,"actorId" to actor.id.toString(),"actorName" to actor.name,"respondedAt" to (RecruitmentDb.now().toString()+"Z"))
            RecruitmentDb.update(db,"hr_schedule_proposal",id,mapOf("state" to "declined","revision" to proposal["revision"].toString().toInt()+1,"confirmationDetails" to RecruitmentDb.encode(RecruitmentDb.jsonMap(proposal["confirmationDetails"])+("staffResponse" to feedback))),actor)
            cancelNotices(db,id,actor)
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "schedule_feedback","entityId" to id,"operation" to response.type,"reason" to response.reason,"metadata" to RecruitmentDb.encode(feedback+mapOf("applicationRecordId" to app["id"]))),actor)
            InterviewNotifications.proposal(db,app,id,InterviewNotifications.FEEDBACK,actor)
            mapOf("ok" to true,"state" to "declined","staffResponse" to feedback)
        }
    }
    fun cancel(input:Map<String,Any?>,actor:RecruitmentDb.Actor,staff:Boolean=false):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","reason"));val id=JobRules.positiveId(input["id"]);val reason=RecruitmentRules.text(input,"reason",1000,true)
        RecruitmentDb.tx{db->val first=row(id,db);val app=if(staff)applications.owned(db,JobRules.positiveId(first["applicationRecordId"]),actor,true)else applications.managed(db,JobRules.positiveId(first["applicationRecordId"]),actor,true);val proposal=row(id,db,true);if(staff)assigned(proposal,actor,db);RecruitmentRules.checkRevision(proposal,input)
            val facts=RecruitmentDb.jsonMap(proposal["confirmationDetails"]);val feedback=RecruitmentDb.jsonMap(facts["staffResponse"])
            val handling=!staff&&proposal["state"]=="declined"&&feedback["type"] in setOf("reject","recommend")&&feedback["resolution"]==null
            if(!handling&&proposal["state"] !in setOf("awaiting_interviewer","awaiting_candidate"))JobRules.fail("方案已结束，不能取消",409)
            if(handling){
                val resolution=mapOf("reason" to reason,"actorId" to actor.id.toString(),"actorName" to actor.name,"handledAt" to (RecruitmentDb.now().toString()+"Z"))
                val resolved=facts+("staffResponse" to (feedback+("resolution" to resolution)))
                RecruitmentDb.update(db,"hr_schedule_proposal",id,mapOf("confirmationDetails" to RecruitmentDb.encode(resolved)),actor)
                RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "schedule_feedback","entityId" to id,"operation" to "resolve","reason" to reason,"metadata" to RecruitmentDb.encode(resolution)),actor)
            }
            RecruitmentDb.update(db,"hr_schedule_proposal",id,mapOf("state" to if(staff)"declined"else"cancelled","revision" to proposal["revision"].toString().toInt()+1,"reason" to reason),actor);cancelNotices(db,id,actor)
            if(proposal["parentAppointmentId"]==null&&app["state"] !in RecruitmentRules.terminal&&(!handling||(app["state"]=="interview_confirming"&&proposal["sourceRevision"].toString()==app["revision"].toString())))applications.event(db,app,"proposal_cancelled","waiting_interview","",actor,mapOf("roundNo" to proposal["roundNo"]))}
        return mapOf("ok" to true)
    }
}
