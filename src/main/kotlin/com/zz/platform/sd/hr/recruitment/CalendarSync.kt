package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.hr.job.JobRules
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.ZoneOffset

/** One external calendar event per formal appointment; uncertainty never causes another create. */
object CalendarSync {
    const val TABLE="hr_calendar_sync"
    fun enqueue(db:AnylineService<*>,appointment:Long,actor:RecruitmentDb.Actor) {
        val appt=RecruitmentDb.row(db,"hr_appointment",appointment,"id,participant_revision,round_no,mode,state,revision,meeting_url,meeting_state,meeting_provider,meeting_mode,meeting_address")
        if(appt["mode"]!="human")return
        if(appt["state"] in setOf("cancelled","replaced","no_show"))MeetingArrangementDispatch.cancelCopies(db,appointment,actor)
        val action=when(appt["state"]){"confirmed"->"upsert";"cancelled","replaced","no_show"->"cancel";else->return}
        val approved=if(action=="upsert"&&appt["meetingProvider"] in setOf("wecom","livekit"))MeetingDispatch.approvedTask(db,appt)else null
        if(action=="upsert"&&(!MeetingArrangements.ready(appt)||appt["meetingProvider"] in setOf("wecom","livekit")&&approved==null))return
        val dispatchId=approved?.get("id")?.let{JobRules.positiveId(it)}
        val old=RecruitmentDb.query(db,"select id,desired_revision,desired_participant_revision,desired_dispatch_id,action,state from $TABLE where tenant_id=? and application_id=? and appointment_id=? for update",RecruitmentDb.scope+appointment).firstOrNull()
        if(old==null){
            if(action=="cancel")return
            RecruitmentDb.insert(db,TABLE,mapOf("appointmentId" to appointment,"desiredParticipantRevision" to appt["participantRevision"].toString().toInt(),"desiredRevision" to appt["revision"].toString().toInt(),"desiredDispatchId" to dispatchId,"action" to action,"state" to "pending","attempts" to 0),actor)
        }else if(old["desiredParticipantRevision"].toString()!=appt["participantRevision"].toString()||old["desiredRevision"].toString()!=appt["revision"].toString()||old["action"]!=action||action=="upsert"&&old["desiredDispatchId"]?.toString()!=dispatchId?.toString()){
            RecruitmentDb.update(db,TABLE,JobRules.positiveId(old["id"]),mapOf("desiredParticipantRevision" to appt["participantRevision"].toString().toInt(),"desiredRevision" to appt["revision"].toString().toInt(),"desiredDispatchId" to (if(action=="cancel")old["desiredDispatchId"]?.let{JobRules.positiveId(it)}else dispatchId),"action" to action,"state" to if(old["state"] in setOf("running","unknown"))old["state"] else "pending"),actor)
        }
    }
    fun applicationChanged(db:AnylineService<*>,app:Long,actor:RecruitmentDb.Actor){
        RecruitmentDb.query(db,"select id from hr_appointment where tenant_id=? and application_id=? and application_record_id=? and mode='human' order by id",RecruitmentDb.scope+app).forEach{enqueue(db,JobRules.positiveId(it["id"]),actor)}
    }
    fun info(db:AnylineService<*>,appointment:Long)=RecruitmentDb.query(db,"select id,state,action,desired_revision,synced_revision,desired_participant_revision,synced_participant_revision,attempts,error_message from $TABLE where tenant_id=? and application_id=? and appointment_id=?",RecruitmentDb.scope+appointment).firstOrNull()
    fun marker(id:Any?)="HR日程关联:$id"
    fun hrReminder(task:Map<String,Any?>)=task["provider"]=="wecom"&&RecruitmentDb.jsonMap(task["providerContext"])["calendarAudience"]=="organizer"
    fun reminderBody(record:Map<String,Any?>,appointment:Map<String,Any?>,member:String,entry:String):Map<String,Any?> = body(record,appointment,listOf(member),entry,"",true)
    fun body(record:Map<String,Any?>,appointment:Map<String,Any?>,member:String,entry:String,calendar:String):Map<String,Any?> = body(record,appointment,listOf(member),entry,calendar)
    fun body(record:Map<String,Any?>,appointment:Map<String,Any?>,members:List<String>,entry:String,calendar:String,reminderOnly:Boolean=false):Map<String,Any?> {
        if(members.isEmpty()||members.any{it.isBlank()||it.length>64||it=="@all"||it.contains('|')||it.any{c->c.isWhitespace()}})JobRules.fail("日程接收人企微身份未核实",503)
        val display=if(appointment["meetingProvider"]=="livekit")appointment+("meetingUrl" to entry)else appointment
        val app=RecruitmentDb.jsonMap(appointment["snapshot"])
        val job=RecruitmentDb.jsonMap(app["job"])["title"].toString().take(70)
        val name=RecruitmentDb.jsonMap(app["profile"])["name"].toString().take(20)
        val round=InterviewFlow.name(appointment["roundNo"].toString().toInt())
        val description=if(reminderOnly)"仅用于提醒 HR 跟进本次面试，无需参加会议。\n面试轮次：$round\n查看面试安排：$entry"else"${MeetingArrangements.description(display)}\n登录查看面试任务：$entry"
        val schedule=linkedMapOf<String,Any?>("start_time" to RecruitmentDb.instant(appointment["startAt"]).toEpochSecond(ZoneOffset.UTC),"end_time" to RecruitmentDb.instant(appointment["endAt"]).toEpochSecond(ZoneOffset.UTC),"is_whole_day" to 0,"attendees" to members.distinct().map{mapOf("userid" to it)},"summary" to (if(reminderOnly)"HR面试跟进提醒 · $round · $job · $name"else"人工$round · $job · $name"),"description" to "${marker(record["id"])}\n$description","reminders" to mapOf("is_remind" to 1,"remind_before_event_secs" to 900,"is_repeat" to 0,"timezone" to 8))
        record["externalId"]?.let{schedule["schedule_id"]=it}
        if(record["externalId"]==null&&calendar.isNotBlank())schedule["cal_id"]=calendar
        return mapOf("schedule" to schedule)
    }
}

@Component
class CalendarWorker(private val platformWecom:PlatformWecom,private val dispatch:MeetingDispatch,private val copies:MeetingCopyCalendar) {
    private val http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build()
    private val cols="desired_send_id,synced_send_id,id,appointment_id,desired_revision,synced_revision,desired_participant_revision,synced_participant_revision,desired_dispatch_id,synced_dispatch_id,action,state,external_id,attempts,lease_until,error_code,error_message"
    fun runOnce(onlyAppointment:Long?=null){
        if(!WecomEnvironment.enabled())return
        val tasks=RecruitmentDb.tx{db->
            val rows=RecruitmentDb.query(db,"select $cols from hr_calendar_sync where tenant_id=? and application_id=? and (state='pending' or state='running' and lease_until<=?)"+(if(onlyAppointment!=null)" and appointment_id=?"else"")+" order by update_time,id limit 10 for update skip locked",RecruitmentDb.scope+listOf(RecruitmentDb.now())+(onlyAppointment?.let{listOf(it)}?:emptyList()))
            rows.mapNotNull{row->val id=JobRules.positiveId(row["id"])
                if(row["state"]=="running"){row["desiredSendId"]?.let{MeetingArrangementDispatch.finishCalendar(db,JobRules.positiveId(it),id,"unknown","LEASE_EXPIRED","日程调用结果未知，请先核查")};RecruitmentDb.update(db,CalendarSync.TABLE,id,mapOf("state" to "unknown","leaseUntil" to null,"errorCode" to "LEASE_EXPIRED","errorMessage" to "日程调用结果未知，请先核对外部记录"),RecruitmentDb.system);null}
                else{row["desiredSendId"]?.let{RecruitmentDb.updateWhere(db,MeetingArrangementDispatch.DELIVERY,mapOf("state" to "running","attempts" to row["attempts"].toString().toInt()+1),"send_id=? and calendar_sync_id=? and state='pending'",listOf(JobRules.positiveId(it),id),RecruitmentDb.system)};RecruitmentDb.update(db,CalendarSync.TABLE,id,mapOf("state" to "running","attempts" to row["attempts"].toString().toInt()+1,"leaseUntil" to RecruitmentDb.now().plusMinutes(2)),RecruitmentDb.system);row}}
        }
        tasks.forEach{task->process(task)}
    }
    private fun request(operation:String,body:Map<String,Any?>,token:String):Map<String,Any?>{
        val req=HttpRequest.newBuilder(URI("https://qyapi.weixin.qq.com/cgi-bin/oa/schedule/$operation?access_token="+URLEncoder.encode(token,"UTF-8"))).timeout(Duration.ofSeconds(12)).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(RecruitmentDb.encode(body))).build()
        return ProviderHttp.json(http.send(req,HttpResponse.BodyHandlers.ofInputStream()),65536,15)
    }
    private fun finish(task:Map<String,Any?>,state:String,code:String?=null,externalId:String?=null){
        RecruitmentDb.tx{db->val row=RecruitmentDb.row(db,CalendarSync.TABLE,JobRules.positiveId(task["id"]),cols,true)
            if(row["attempts"].toString().toInt()!=task["attempts"].toString().toInt()+1)return@tx
            val changed=row["desiredSendId"]!=task["desiredSendId"]||row["desiredParticipantRevision"]!=task["desiredParticipantRevision"]||row["desiredRevision"].toString()!=task["desiredRevision"].toString()||row["action"]!=task["action"]||row["desiredDispatchId"]!=task["desiredDispatchId"]
            task["desiredSendId"]?.let{MeetingArrangementDispatch.finishCalendar(db,JobRules.positiveId(it),JobRules.positiveId(task["id"]),state,code,when(state){"failed"->"企微拒绝日程请求：$code";"blocked"->"企微日程配置或授权未就绪";"unknown"->"外部结果未知，请先核查";else->null},externalId)}
            RecruitmentDb.update(db,CalendarSync.TABLE,JobRules.positiveId(row["id"]),mapOf("syncedSendId" to if(state=="synced")task["desiredSendId"]?.let{JobRules.positiveId(it)}else row["syncedSendId"]?.let{JobRules.positiveId(it)},"state" to if(changed&&state!="unknown")"pending"else state,"leaseUntil" to null,"externalId" to (externalId?:row["externalId"]),"syncedParticipantRevision" to if(state in setOf("synced","cancelled"))task["desiredParticipantRevision"]?.toString()?.toInt()else row["syncedParticipantRevision"],"syncedRevision" to if(state in setOf("synced","cancelled"))task["desiredRevision"].toString().toInt()else row["syncedRevision"],"syncedDispatchId" to (if(state in setOf("synced","cancelled"))task["desiredDispatchId"]else row["syncedDispatchId"])?.let{JobRules.positiveId(it)},"errorCode" to code,"errorMessage" to when(state){"blocked"->if(code=="APPOINTMENT_CHANGED")"预约已结束或版本变化，请核对最新同步任务"else"企微日程权限、凭据、正式入口或成员映射未就绪";"unknown"->"日程结果未知，请对账后再处理";"failed"->"企微拒绝日程请求，请核对应用权限和成员范围";else->null}),RecruitmentDb.system)
        }
    }
    private fun process(task:Map<String,Any?>){
        val id=JobRules.positiveId(task["appointmentId"])
        if(task["action"]=="cancel"&&task["externalId"]==null){finish(task,"cancelled");return}
        if(!platformWecom.ready("SCHEDULE")){finish(task,"blocked","CALENDAR_NOT_CONFIGURED");return}
        val appointment=RecruitmentDb.query("select a.id,a.participant_revision,a.application_record_id,a.start_at,a.end_at,a.round_no,a.mode,a.state,a.revision,a.meeting_url,a.meeting_state,a.meeting_provider,a.meeting_mode,a.meeting_address,r.snapshot::text as snapshot from hr_appointment a join hr_application r on r.id=a.application_record_id and r.tenant_id=a.tenant_id and r.application_id=a.application_id where a.tenant_id=? and a.application_id=? and a.id=?",RecruitmentDb.scope+id).singleOrNull()
        if(appointment==null){finish(task,"blocked","PARTICIPANT_UNAVAILABLE");return}
        if(appointment["participantRevision"].toString()!=task["desiredParticipantRevision"].toString()||appointment["revision"].toString()!=task["desiredRevision"].toString()||task["action"]=="upsert"&&appointment["state"]!="confirmed"){
            RecruitmentDb.tx{db->CalendarSync.enqueue(db,id,RecruitmentDb.system)}
            val current=RecruitmentDb.row(RecruitmentDb.db(),CalendarSync.TABLE,JobRules.positiveId(task["id"]),"id,desired_revision,desired_participant_revision,action")
            finish(task,if(current["desiredParticipantRevision"]!=task["desiredParticipantRevision"]||current["desiredRevision"]!=task["desiredRevision"]||current["action"]!=task["action"])"pending"else"blocked","APPOINTMENT_CHANGED");return
        }
        if(task["action"]=="upsert"&&task["desiredSendId"]!=null&&!MeetingArrangementDispatch.authorized(RecruitmentDb.db(),MeetingArrangementDispatch.send(RecruitmentDb.db(),JobRules.positiveId(task["desiredSendId"])),appointment)){finish(task,"blocked","ARRANGEMENT_AUTH_CHANGED");return}
        val meetingTask=task["desiredDispatchId"]?.let{RecruitmentDb.row(RecruitmentDb.db(),"hr_meeting_task",JobRules.positiveId(it),MeetingDispatch.COLUMNS)}
        if(task["action"]=="upsert"&&(!MeetingArrangements.ready(appointment)||appointment["meetingProvider"] in setOf("wecom","livekit")&&(meetingTask==null||!dispatch.authorized(RecruitmentDb.db(),appointment,meetingTask)))){finish(task,"blocked","MEETING_SEND_NOT_CONFIRMED");return}
        val token:String;val body:Map<String,Any?>;val operation:String
        try{
            val app=platformWecom.application()
            if(meetingTask!=null){val content=RecruitmentDb.jsonMap(meetingTask["previewPayload"]);if(content["connectionId"].toString()!=app.connectionId.toString()||content["appId"].toString()!=app.appId.toString())JobRules.fail("日程所属企微应用已变化",503)}
            token=platformWecom.token(app,"SCHEDULE")
            operation=if(task["action"]=="cancel")"del"else if(task["externalId"]==null)"add"else"update"
            body=if(operation=="del")mapOf("schedule_id" to task["externalId"])else {
                if(meetingTask!=null&&CalendarSync.hrReminder(meetingTask)){
                    val context=RecruitmentDb.jsonMap(meetingTask["providerContext"])
                    val member=platformWecom.member(app,JobRules.positiveId(context["organizerEmployeeId"]))
                    if(member!=context["organizerUserid"])JobRules.fail("安排HR的企微关联已变化，请核查原提醒日程",503)
                    CalendarSync.reminderBody(task,appointment,member,EmployeeNotificationLinks.appointments(platformWecom.employeeEntry(app)))
                }else{
                    val members=com.zz.platform.sd.hr.interviewer.InterviewParticipantService.people(RecruitmentDb.db(),id).filter{it["assignmentState"]=="active"&&it["confirmed"]==true}.map{platformWecom.member(app,JobRules.positiveId(it["participantId"]))}
                    CalendarSync.body(task,appointment,members,EmployeeNotificationLinks.taskList(platformWecom.employeeEntry(app)),"")
                }
            }
        }catch(e:Exception){FailureLog.warn("calendar.prepare.failed",e,"taskId" to task["id"],"appointmentId" to id);finish(task,"blocked","CALENDAR_CONFIG_UNAVAILABLE");return}
        try{
            val result=request(operation,body,token)
            val code=result["errcode"]?.toString()?.toLongOrNull()
            if(code==null){FailureLog.state("calendar.response.invalid","taskId" to task["id"],"operation" to operation);finish(task,"unknown","CALENDAR_RESULT_UNCONFIRMED");return}
            if(code!=0L){FailureLog.state("calendar.request.rejected","taskId" to task["id"],"operation" to operation,"providerCode" to code);finish(task,"failed","WECOM_CALENDAR_REJECTED_$code");return}
            val external=if(operation=="add")result["schedule_id"]?.toString()?.takeIf{it.length in 1..200}else task["externalId"]?.toString()
            if(external==null){finish(task,"unknown","CALENDAR_ID_MISSING");return}
            finish(task,if(operation=="del")"cancelled"else"synced",externalId=external)
        }catch(e:Exception){FailureLog.warn("calendar.request.failed",e,"taskId" to task["id"],"appointmentId" to id,"operation" to operation);finish(task,"unknown","CALENDAR_RESULT_UNKNOWN")}
    }
    private fun authorize(record:Map<String,Any?>,actor:RecruitmentDb.Actor,db:org.anyline.service.AnylineService<*>){
        val appt=RecruitmentDb.row(db,"hr_appointment",JobRules.positiveId(record["appointmentId"]),"id,application_record_id")
        val app=RecruitmentDb.row(db,"hr_application",JobRules.positiveId(appt["applicationRecordId"]),"id,job_id")
        com.zz.platform.sd.hr.security.HrAccess.requireEmployee(actor)
    }
    fun retry(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?>{
        if(input["taskType"]=="copy")return copies.retry(input,actor)
        JobRules.rejectUnknown(input,setOf("id","expectedAttempts","taskType"))
        return RecruitmentDb.tx{db->val row=RecruitmentDb.row(db,CalendarSync.TABLE,JobRules.positiveId(input["id"]),cols,true)
            authorize(row,actor,db)
            if(row["state"] !in setOf("blocked","failed")||row["attempts"].toString()!=input["expectedAttempts"].toString())JobRules.fail("仅明确失败或未配置任务可重试；未知结果须先对账",409)
            RecruitmentDb.update(db,CalendarSync.TABLE,JobRules.positiveId(row["id"]),mapOf("state" to "pending","errorCode" to null,"errorMessage" to null),actor);mapOf("ok" to true)}
    }
    fun reconcile(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?>{
        if(input["taskType"]=="copy")return copies.reconcile(input,actor)
        JobRules.rejectUnknown(input,setOf("id","externalId","taskType"));val id=JobRules.positiveId(input["id"])
        val row=RecruitmentDb.row(RecruitmentDb.db(),CalendarSync.TABLE,id,cols)
        authorize(row,actor,RecruitmentDb.db())
        if(row["state"]!="unknown")JobRules.fail("当前日程无需未知结果对账",409)
        val external=row["externalId"]?.toString()?:RecruitmentRules.text(input,"externalId",200,true)
        if(!platformWecom.ready("SCHEDULE"))JobRules.fail("企微日程尚未配置，不能验证外部ID",503)
        val result=try{request("get",mapOf("schedule_id_list" to listOf(external)),platformWecom.token(capability="SCHEDULE"))}catch(e:Exception){FailureLog.warn("calendar.reconcile.failed",e,"taskId" to id);JobRules.fail("企微详情未取得，请稍后重新核查",502)}
        val schedule=(result["schedule_list"] as? List<*>)?.filterIsInstance<Map<*,*>>()?.singleOrNull()
        if(result["errcode"].toString()!="0"||schedule?.get("schedule_id")!=external||schedule["description"]?.toString()?.lineSequence()?.any{it.trim()==CalendarSync.marker(id)}!=true)JobRules.fail("外部日程与本任务关联未核实",409)
        val cancelled=schedule?.get("status")?.toString()=="1"
        if(schedule?.get("status")?.toString() !in setOf("0","1")||cancelled&&row["action"]!="cancel")JobRules.fail("外部日程已取消或状态无法核实，请由HR处理",409)
        RecruitmentDb.tx{db->val current=RecruitmentDb.row(db,CalendarSync.TABLE,id,cols,true)
            if(current["state"]!="unknown"||current["attempts"]!=row["attempts"])JobRules.fail("任务已变化，请刷新",409)
            RecruitmentDb.update(db,CalendarSync.TABLE,id,mapOf("state" to if(cancelled)"cancelled"else"pending","externalId" to external,"syncedRevision" to if(cancelled)current["desiredRevision"]else current["syncedRevision"],"errorCode" to null,"errorMessage" to null),actor)
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "calendar","entityId" to id,"operation" to "reconcile","reason" to "已通过官方日程详情核实业务标识","metadata" to RecruitmentDb.encode(mapOf("externalId" to external))),actor)}
        return mapOf("ok" to true,"state" to if(cancelled)"cancelled"else"pending")
    }
}
