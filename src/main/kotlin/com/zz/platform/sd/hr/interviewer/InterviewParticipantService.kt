package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component

@Component
class InterviewParticipantService(private val applications:ApplicationService,private val schedules:SchedulingService,private val interviewers:InterviewerService,private val slots:AvailableSlotService) {
    companion object {
        const val TABLE="hr_interview_participant_invitation"
        const val COLS="id,appointment_id,application_record_id,kind,sender_id,recipient_id,interviewer_id,state,revision,expires_at,responded_at,request_id,request_body::text as request_body,founder_name,found_time"
        fun active(db:AnylineService<*>,id:Long,employee:Long)=RecruitmentDb.query(db,"select id from hr_appointment_participant where tenant_id=? and application_id=? and appointment_id=? and kind='employee' and assignment_state='active' and confirmed=true and participant_id=?",RecruitmentDb.scope+listOf(id,employee)).isNotEmpty()
        fun people(db:AnylineService<*>,id:Long)=RecruitmentDb.query(db,"select p.id,p.participant_id,p.assignment_state,p.confirmed,p.confirmed_at,p.source_invitation_id,p.transferred_at,i.employee_name from hr_appointment_participant p left join hr_interviewer i on i.employee_id=p.participant_id and i.tenant_id=p.tenant_id and i.application_id=p.application_id where p.tenant_id=? and p.application_id=? and p.appointment_id=? and p.kind='employee' order by p.found_time,p.id",RecruitmentDb.scope+id)
        fun invitations(db:AnylineService<*>,id:Long)=RecruitmentDb.query(db,"select v.id,v.kind,v.sender_id,v.recipient_id,v.state,v.revision,v.expires_at,v.responded_at,v.founder_name,v.found_time,i.employee_name from $TABLE v join hr_interviewer i on i.id=v.interviewer_id and i.tenant_id=v.tenant_id and i.application_id=v.application_id where v.tenant_id=? and v.application_id=? and v.appointment_id=? order by v.found_time,v.id",RecruitmentDb.scope+id)
        fun hasPendingTransfer(db:AnylineService<*>,id:Long,employee:Long)=RecruitmentDb.query(db,"select id from $TABLE where tenant_id=? and application_id=? and appointment_id=? and sender_id=? and kind='transfer' and state='pending' limit 1",RecruitmentDb.scope+listOf(id,employee)).isNotEmpty()
        fun canReadResume(db:AnylineService<*>,id:Long,employee:Long):Boolean {
            if(active(db,id,employee))return true
            if(RecruitmentDb.query(db,"select p.id from hr_appointment_participant p join hr_appointment a on a.id=p.appointment_id and a.tenant_id=p.tenant_id and a.application_id=p.application_id join hr_application ap on ap.id=a.application_record_id and ap.tenant_id=a.tenant_id and ap.application_id=a.application_id where p.tenant_id=? and p.application_id=? and p.appointment_id=? and p.kind='employee' and p.assignment_state='transferred' and p.confirmed=true and p.participant_id=? and ap.archived=false",RecruitmentDb.scope+listOf(id,employee)).isNotEmpty())return true
            return pendingRecipient(db,id,employee)
        }
        fun pendingRecipient(db:AnylineService<*>,id:Long,employee:Long):Boolean {
            val row=RecruitmentDb.query(db,"select a.id,a.mode,a.state,a.start_at,a.evaluation_frozen_at,v.sender_id,v.expires_at,ap.archived,ap.state as application_state from $TABLE v join hr_appointment a on a.id=v.appointment_id and a.tenant_id=v.tenant_id and a.application_id=v.application_id join hr_application ap on ap.id=a.application_record_id and ap.tenant_id=a.tenant_id and ap.application_id=a.application_id where v.tenant_id=? and v.application_id=? and v.appointment_id=? and v.recipient_id=? and v.state='pending'",RecruitmentDb.scope+listOf(id,employee)).firstOrNull()?:return false
            return row["archived"]!=true&&row["applicationState"] !in RecruitmentRules.terminal&&!row["applicationState"].toString().startsWith("offer_")&&InterviewParticipantRules.mutable(row)&&RecruitmentDb.instant(row["expiresAt"])>RecruitmentDb.now()&&active(db,id,JobRules.positiveId(row["senderId"]))
        }
        fun expire(db:AnylineService<*>,appointment:Long,actor:RecruitmentDb.Actor) {
            RecruitmentDb.query(db,"select $COLS from $TABLE where tenant_id=? and application_id=? and appointment_id=? and state='pending' for update",RecruitmentDb.scope+appointment).forEach{v->
                RecruitmentDb.update(db,TABLE,JobRules.positiveId(v["id"]),mapOf("state" to "expired","revision" to v["revision"].toString().toInt()+1,"respondedAt" to RecruitmentDb.now()),actor)
                ParticipantNotifications.enqueue(db,v,"expired",listOf(JobRules.positiveId(v["senderId"]),JobRules.positiveId(v["recipientId"])),actor)
            }
        }
    }
    private fun locked(db:AnylineService<*>,id:Long,actor:RecruitmentDb.Actor):Map<String,Any?> {
        if(actor.type!="system")HrAccess.requireEmployee(actor)
        val a=schedules.row(id,actor,db,true)
        return a+mapOf("applicationState" to applications.owned(db,JobRules.positiveId(a["applicationRecordId"]),actor)["state"])
    }
    private fun requireMutable(a:Map<String,Any?>){if(!InterviewParticipantRules.mutable(a)||a["applicationState"] in RecruitmentRules.terminal||a["applicationState"].toString().startsWith("offer_"))JobRules.fail("面试已开始、进入评价或安排已变化，不能变更面试官",409)}
    private fun requireNoPendingTransfer(db:AnylineService<*>,id:Long,actor:RecruitmentDb.Actor){if(hasPendingTransfer(db,id,actor.id))JobRules.fail("转交待确认，暂不能再次转交或添加面试官",409)}
    private fun eligible(db:AnylineService<*>,a:Map<String,Any?>,profile:Map<String,Any?>) {
        val uid=JobRules.positiveId(profile["employeeId"])
        if(profile["enabled"]!=true||uid !in interviewers.eligibleEmployeeIds()||!InterviewerRules.allowsRound(profile,a["roundNo"].toString().toInt()))JobRules.fail("面试官资格或轮次设置已变化",409)
        val app=applications.owned(db,JobRules.positiveId(a["applicationRecordId"]),RecruitmentDb.system)
        val job=slots.job(app)
        if(!slots.matched(db,JobRules.positiveId(profile["id"]),job))JobRules.fail("面试官未配置为本次职位的可面试官",409)
        schedules.checkParticipantAvailability(db,a,uid)
        val start=RecruitmentDb.instant(a["startAt"]);val week=ScheduleMath.week(start)
        RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("hr:${RecruitmentDb.scope[0]}:employee-week:$uid:$week"))
        if(slots.quota(db,uid,ScheduleMath.midnight(week),ScheduleMath.midnight(week.plusDays(7)),JobRules.positiveId(a["id"])).values.sum()>=profile["weeklyLimit"].toString().toInt())JobRules.fail("面试官本周面试次数已满",409)
    }
    fun options(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("appointmentId","keyword","page","pageSize"))
        val db=RecruitmentDb.db();val id=JobRules.positiveId(input["appointmentId"]);val a=schedules.row(id,actor,db)
        if(!active(db,id,actor.id))JobRules.fail("仅本场有效面试官可选择人员",403)
        requireMutable(a)
        requireNoPendingTransfer(db,id,actor)
        val keyword=RecruitmentRules.text(input,"keyword",100);val page=JobRules.integer(input["page"]?:1,"页码",1,10000);val size=JobRules.integer(input["pageSize"]?:20,"每页人数",1,50)
        val eligible=interviewers.eligibleEmployeeIds().toSet()
        val rows=RecruitmentDb.query(db,"select i.id,i.employee_id,i.employee_name from hr_interviewer i where i.tenant_id=? and i.application_id=? and i.enabled=true and i.employee_name ilike ? and not exists(select 1 from hr_appointment_participant p where p.tenant_id=i.tenant_id and p.application_id=i.application_id and p.appointment_id=? and p.kind='employee' and p.assignment_state='active' and p.participant_id=i.employee_id) and not exists(select 1 from $TABLE v where v.tenant_id=i.tenant_id and v.application_id=i.application_id and v.appointment_id=? and v.recipient_id=i.employee_id and v.state='pending') order by i.employee_name,i.id limit ? offset ?",RecruitmentDb.scope+listOf("%$keyword%",id,id,size+1,(page-1)*size)).filter{JobRules.positiveId(it["employeeId"]) in eligible}
        return mapOf("rows" to rows.take(size),"hasMore" to (rows.size>size),"page" to page)
    }
    fun invite(input:Map<String,Any?>,actor:RecruitmentDb.Actor,transfer:Boolean):Any {
        JobRules.rejectUnknown(input,setOf("appointmentId","expectedParticipantRevision","targetInterviewerId","interviewerIds","requestId"))
        val id=JobRules.positiveId(input["appointmentId"]);val targets=InterviewParticipantRules.targets(if(transfer)listOf(input["targetInterviewerId"])else input["interviewerIds"],transfer)
        val request=RecruitmentRules.text(input,"requestId",80,true);if(!Regex("[a-zA-Z0-9_-]{8,80}").matches(request))JobRules.fail("请求标识无效",400)
        val body=RecruitmentDb.encode(mapOf("appointmentId" to id.toString(),"kind" to if(transfer)"transfer"else"add","interviewerIds" to targets.map{it.toString()}))
        return RecruitmentDb.tx{db->
            val a=locked(db,id,actor)
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("hr:${RecruitmentDb.scope[0]}:participant-request:${actor.id}:$request"))
            val previous=RecruitmentDb.query(db,"select $COLS from $TABLE where tenant_id=? and application_id=? and sender_id=? and request_id=? order by id",RecruitmentDb.scope+listOf(actor.id,request))
            if(previous.isNotEmpty()) {if(previous.any{RecruitmentDb.jsonMap(it["requestBody"])!=RecruitmentDb.jsonMap(body)})JobRules.fail("请求标识已用于其他操作",409);return@tx mapOf("invitations" to previous.map{mapOf("id" to it["id"],"state" to it["state"])} )}
            if(!active(db,id,actor.id))JobRules.fail("仅本场有效面试官可以转交或添加",403)
            requireMutable(a)
            requireNoPendingTransfer(db,id,actor)
            if(a["participantRevision"].toString()!=input["expectedParticipantRevision"].toString())JobRules.fail("面试官名单已变化，请刷新",409)
            val saved=targets.map{target->
                val profile=interviewers.row(target,db,true);eligible(db,a,profile);val uid=JobRules.positiveId(profile["employeeId"])
                if(uid==actor.id||active(db,id,uid)||RecruitmentDb.query(db,"select id from $TABLE where tenant_id=? and application_id=? and appointment_id=? and state='pending' and recipient_id=?",RecruitmentDb.scope+listOf(id,uid)).isNotEmpty())JobRules.fail("该面试官已参加或已受邀",409)
                val vid=RecruitmentDb.insert(db,TABLE,mapOf("appointmentId" to id,"applicationRecordId" to JobRules.positiveId(a["applicationRecordId"]),"kind" to if(transfer)"transfer"else"add","senderId" to actor.id,"recipientId" to uid,"interviewerId" to target,"state" to "pending","revision" to 1,"expiresAt" to RecruitmentDb.instant(a["startAt"]),"requestId" to request,"requestBody" to body),actor)
                val v=RecruitmentDb.row(db,TABLE,vid,COLS)
                ParticipantNotifications.enqueue(db,v,"invited",listOf(uid),actor)
                mapOf("id" to vid.toString(),"state" to "pending")
            }
            mapOf("invitations" to saved)
        }
    }
    fun respond(input:Map<String,Any?>,actor:RecruitmentDb.Actor,withdraw:Boolean=false):Any {
        JobRules.rejectUnknown(input,setOf("invitationId","expectedRevision","response"))
        val vid=JobRules.positiveId(input["invitationId"]);val initial=RecruitmentDb.row(RecruitmentDb.db(),TABLE,vid,COLS)
        val response=if(withdraw)"withdrawn"else when(input["response"]){"accept"->"accepted";"decline"->"declined";else->JobRules.fail("请选择接受或拒绝",400)}
        return RecruitmentDb.tx{db->
            val aid=JobRules.positiveId(initial["appointmentId"]);val a=locked(db,aid,actor);val v=RecruitmentDb.row(db,TABLE,vid,COLS,true)
            if(v[if(withdraw)"senderId"else"recipientId"].toString()!=actor.id.toString())JobRules.fail("无权处理他人的邀请",403)
            if(v["state"]==response)return@tx mapOf("state" to response)
            if(v["state"]!="pending"||v["revision"].toString()!=input["expectedRevision"].toString())JobRules.fail("邀请已处理或已失效，请刷新",409)
            requireMutable(a)
            if(response=="accepted"){
                if(!active(db,aid,JobRules.positiveId(v["senderId"])))JobRules.fail("发起人已退出本场，邀请不能继续接受",409)
                val profile=interviewers.row(JobRules.positiveId(v["interviewerId"]),db,true);eligible(db,a,profile)
                if(active(db,aid,actor.id))JobRules.fail("您已是本场面试官",409)
                if(v["kind"]=="transfer"){
                    RecruitmentDb.updateWhere(db,"hr_appointment_participant",mapOf("assignmentState" to "transferred","transferredAt" to RecruitmentDb.now()),"appointment_id=? and kind='employee' and participant_id=? and assignment_state='active'",listOf(aid,JobRules.positiveId(v["senderId"])),actor)
                    RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled","leaseUntil" to null),"appointment_id=? and recipient_kind='employee' and recipient_id=? and state in ('pending','blocked','retry_wait')",listOf(aid,JobRules.positiveId(v["senderId"])),actor)
                }
                val old=RecruitmentDb.query(db,"select id from hr_appointment_participant where tenant_id=? and application_id=? and appointment_id=? and kind='employee' and participant_id=?",RecruitmentDb.scope+listOf(aid,actor.id)).firstOrNull()
                val data=mapOf("assignmentState" to "active","sourceInvitationId" to vid,"confirmed" to true,"confirmedAt" to RecruitmentDb.now(),"transferredAt" to null)
                if(old==null)RecruitmentDb.insert(db,"hr_appointment_participant",data+mapOf("appointmentId" to aid,"kind" to "employee","participantId" to actor.id),actor)else RecruitmentDb.update(db,"hr_appointment_participant",JobRules.positiveId(old["id"]),data,actor)
                RecruitmentDb.update(db,"hr_appointment",aid,mapOf("participantRevision" to a["participantRevision"].toString().toInt()+1),actor)
            }
            RecruitmentDb.update(db,TABLE,vid,mapOf("state" to response,"revision" to v["revision"].toString().toInt()+1,"respondedAt" to RecruitmentDb.now()),actor)
            ParticipantNotifications.enqueue(db,v,if(response=="accepted")"accepted"else if(withdraw)"withdrawn"else"declined",listOf(JobRules.positiveId(v["senderId"]),JobRules.positiveId(v["recipientId"])),actor)
            if(response=="accepted"){
                ParticipantNotifications.changed(db,a,v,actor)
                CalendarSync.enqueue(db,aid,actor)
                val app=applications.owned(db,JobRules.positiveId(a["applicationRecordId"]),actor)
                for(minutes in listOf(1440L,60L,10L)){val due=RecruitmentDb.instant(a["startAt"]).minusMinutes(minutes);if(due>RecruitmentDb.now())schedules.notify(db,app,aid,a["revision"].toString().toInt(),"reminder_$minutes",actor.id,"employee",due,actor)}
            }
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "interview_participant","entityId" to vid,"operation" to response,"metadata" to RecruitmentDb.encode(mapOf("appointmentId" to aid.toString(),"kind" to v["kind"]))),actor)
            mapOf("state" to response)
        }
    }
    fun invitationDetail(id:Long,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val db=RecruitmentDb.db();val v=RecruitmentDb.row(db,TABLE,id,COLS)
        if(v["recipientId"].toString()!=actor.id.toString())JobRules.fail("不是本次邀请接收人",403)
        val a=schedules.row(JobRules.positiveId(v["appointmentId"]),actor,db)
        val app=applications.owned(db,JobRules.positiveId(a["applicationRecordId"]),actor)
        val snapshot=RecruitmentDb.jsonMap(app["snapshot"])
        val pending=pendingRecipient(db,JobRules.positiveId(a["id"]),actor.id)
        val readable=if(v["state"]=="pending")pending else v["state"]=="accepted"&&active(db,JobRules.positiveId(a["id"]),actor.id)
        val effective=if(v["state"]=="pending"&&!pending)"expired"else v["state"]
        val receipt=mapOf("id" to v["id"],"appointmentId" to a["id"],"invitation" to v.filterKeys{it!="requestBody"}+mapOf("state" to effective),"state" to effective,"startAt" to a["startAt"],"endAt" to a["endAt"],"roundNo" to a["roundNo"],"mode" to "human","meetingMode" to a["meetingMode"],"meetingAddress" to a["meetingAddress"],"job" to snapshot["job"],"profile" to mapOf("name" to RecruitmentDb.jsonMap(snapshot["profile"])["name"]))
        if(!readable||v["state"] !in setOf("pending","accepted"))return receipt
        return receipt+InterviewTaskContext.read(db,app,actor.id)+mapOf("profile" to snapshot["profile"],"resumeData" to snapshot["resumeData"],"resumeText" to snapshot["resumeText"],"assetId" to snapshot["assetId"])
    }
    fun expireDue(){
        val ids=RecruitmentDb.query("select distinct v.appointment_id from $TABLE v join hr_appointment a on a.id=v.appointment_id and a.tenant_id=v.tenant_id and a.application_id=v.application_id where v.tenant_id=? and v.application_id=? and v.state='pending' and (v.expires_at<=? or a.state<>'confirmed' or a.evaluation_frozen_at is not null or not exists(select 1 from hr_appointment_participant p where p.appointment_id=a.id and p.kind='employee' and p.participant_id=v.sender_id and p.assignment_state='active')) order by v.appointment_id limit 50",RecruitmentDb.scope+RecruitmentDb.now())
        ids.forEach{item->RecruitmentDb.tx{db->val a=locked(db,JobRules.positiveId(item["appointmentId"]),RecruitmentDb.system);if(!InterviewParticipantRules.mutable(a))expire(db,JobRules.positiveId(a["id"]),RecruitmentDb.system)else {
            val invalid=RecruitmentDb.query(db,"select $COLS from $TABLE where tenant_id=? and application_id=? and appointment_id=? and state='pending' for update",RecruitmentDb.scope+JobRules.positiveId(a["id"]))
            invalid.filter{!active(db,JobRules.positiveId(a["id"]),JobRules.positiveId(it["senderId"]))}.forEach{v->RecruitmentDb.update(db,TABLE,JobRules.positiveId(v["id"]),mapOf("state" to "expired","revision" to v["revision"].toString().toInt()+1),RecruitmentDb.system);ParticipantNotifications.enqueue(db,v,"expired",listOf(JobRules.positiveId(v["senderId"]),JobRules.positiveId(v["recipientId"])),RecruitmentDb.system)}
        }}}
    }
}
