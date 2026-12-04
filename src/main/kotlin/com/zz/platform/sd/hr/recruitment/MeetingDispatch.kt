package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

internal object MeetingDispatchRules {
    fun hasEnded(appointment:Map<String,Any?>,now:java.time.LocalDateTime=RecruitmentDb.now()):Boolean =
        RecruitmentDb.instant(appointment["endAt"])<now
    fun same(first:Map<String,Any?>,second:Map<String,Any?>):Boolean = RecruitmentDb.json.readTree(RecruitmentDb.encode(first))==RecruitmentDb.json.readTree(RecruitmentDb.encode(second))
    fun valid(appointment:Map<String,Any?>,task:Map<String,Any?>):Boolean =
        appointment["state"]=="confirmed"&&appointment["mode"]=="human"&&task["state"]=="ready"&&
            task["provider"] in setOf("wecom","livekit")&&appointment["meetingProvider"]==task["provider"]&&
            task["appointmentRevision"].toString()==appointment["revision"].toString()&&
            !appointment["meetingUrl"].toString().let{it.isBlank()||it=="null"}&&task["meetingUrl"]==appointment["meetingUrl"]
    fun message(appointment:Map<String,Any?>,candidate:String,job:String,entry:String):String {
        val description="面试会议已准备：$job · ${InterviewFlow.name(appointment["roundNo"].toString().toInt())}，请按时参加。"
        return NotificationContent.text(description,NotificationContent.details(candidate,appointment=appointment,meetingUrl=appointment["meetingUrl"]))+"\n面试任务 查看详情 > $entry"
    }
    /** Already approved previews retain their original signature during an upgrade. */
    fun legacyMessage(appointment:Map<String,Any?>,candidate:String,job:String,entry:String):String {
        fun time(value:Any?)=RecruitmentDb.instant(value).atOffset(ZoneOffset.UTC).atZoneSameInstant(java.time.ZoneId.of("Asia/Shanghai")).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
        return "面试会议已准备\n职位：$job\n应聘者：$candidate\n轮次：${InterviewFlow.name(appointment["roundNo"].toString().toInt())}\n面试时间：${time(appointment["startAt"])} — ${time(appointment["endAt"])}（北京时间）\n进入会议：\n${appointment["meetingUrl"]}\n查看面试任务：\n$entry"
    }
}

/** Generation is not permission to send. Only an explicit, versioned HR command authorizes dispatch. */
@Component
class MeetingDispatch(private val applications:ApplicationService,private val schedules:SchedulingService,private val platform:PlatformWecom) {
    companion object {
        const val COLUMNS="id,appointment_id,appointment_revision,operation,state,revision,provider,provider_context::text as provider_context,preview_payload::text as preview_payload,send_state,send_confirmed_by,send_confirmed_at,external_meeting_id,meeting_url,request_marker,founder,founder_name"
        fun approvedTask(db:AnylineService<*>,appointment:Map<String,Any?>):Map<String,Any?>? =
            RecruitmentDb.query(db,"select $COLUMNS from hr_meeting_task where tenant_id=? and application_id=? and appointment_id=? and appointment_revision=? and operation='create' and provider in ('wecom','livekit') and state='ready' and send_state='submitted' order by found_time desc limit 1",RecruitmentDb.scope+listOf(JobRules.positiveId(appointment["id"]),appointment["revision"])).singleOrNull()?.takeIf{MeetingDispatchRules.valid(appointment,it)}
    }
    internal fun build(db:AnylineService<*>,appointment:Map<String,Any?>,task:Map<String,Any?>):Map<String,Any?> {
        val app=RecruitmentDb.row(db,"hr_application",JobRules.positiveId(appointment["applicationRecordId"]),"id,job_id,state,archived,snapshot::text as snapshot")
        if(app["archived"]==true||app["state"] in RecruitmentRules.terminal)JobRules.fail("投递已结束，不能发送会议安排",409)
        val people=com.zz.platform.sd.hr.interviewer.InterviewParticipantService.people(db,JobRules.positiveId(appointment["id"])).filter{it["assignmentState"]=="active"&&it["confirmed"]==true}
        if(people.isEmpty())JobRules.fail("本次面试官分配已变化，请重新安排",409)
        for(person in people){val employee=RecruitmentDb.Actor(JobRules.positiveId(person["participantId"]),person["employeeName"].toString(),"employee");if(!HrAccess.member(employee)||!HrAccess.hasButton(employee,"interviewTaskList","confirmSlots"))JobRules.fail("面试官账号或面试确认权限已失效",409)}
        val person=people.first()
        val connection=platform.application();val context=RecruitmentDb.jsonMap(task["providerContext"])
        if(task["provider"]=="wecom"&&(context["connectionId"].toString()!=connection.connectionId.toString()||context["appId"].toString()!=connection.appId.toString()))JobRules.fail("会议所属企微应用已变化",409)
        val employees=people.map{mapOf("employeeId" to it["participantId"],"employeeName" to it["employeeName"],"member" to platform.member(connection,JobRules.positiveId(it["participantId"])))}
        val member=employees.first()["member"].toString()
        val entry=EmployeeNotificationLinks.taskList(platform.employeeEntry(connection))
        val snapshot=RecruitmentDb.jsonMap(app["snapshot"])
        val candidate=RecruitmentDb.jsonMap(snapshot["profile"])["name"]?.toString().orEmpty().take(80)
        val job=RecruitmentDb.jsonMap(snapshot["job"])["title"]?.toString().orEmpty().take(200)
        val displayAppointment=if(task["provider"]=="livekit")appointment+("meetingUrl" to entry)else appointment
        val reminder=CalendarSync.hrReminder(task)
        val calendarRecipient=if(reminder){
            val id=JobRules.positiveId(context["organizerEmployeeId"])
            val hrMember=platform.member(connection,id)
            if(hrMember!=context["organizerUserid"])JobRules.fail("安排HR的企微关联已变化，请核查原提醒日程",409)
            mapOf("employeeId" to id.toString(),"employeeName" to (context["organizerName"]?:task["founderName"]?:"安排HR"),"member" to hrMember)
        }else emptyMap()
        val calendarEntry=if(reminder)EmployeeNotificationLinks.appointments(platform.employeeEntry(connection))else entry
        val calendar=if(reminder)CalendarSync.reminderBody(mapOf("id" to appointment["id"]),displayAppointment+("snapshot" to snapshot),calendarRecipient["member"].toString(),calendarEntry)
            else CalendarSync.body(mapOf("id" to appointment["id"]),displayAppointment+("snapshot" to snapshot),employees.map{it["member"].toString()},entry,"")
        val legacy=task["sendState"]=="submitted"&&RecruitmentDb.jsonMap(task["previewPayload"])["message"]?.toString()?.startsWith("面试会议已准备\n职位：")==true
        val message=if(legacy)MeetingDispatchRules.legacyMessage(displayAppointment,candidate,job,entry)else MeetingDispatchRules.message(displayAppointment,candidate,job,entry)
        val savedCopies=RecruitmentDb.jsonMap(task["previewPayload"])["copies"]
        val copyExtra=if(savedCopies!=null)mapOf("copies" to savedCopies)else emptyMap()
        return copyExtra+mapOf("employees" to employees,"appointmentRevision" to appointment["revision"].toString(),"jobId" to app["jobId"].toString(),"employeeId" to person["participantId"].toString(),"employeeName" to person["employeeName"],"member" to member,"connectionId" to connection.connectionId.toString(),"appId" to connection.appId.toString(),"calendar" to calendar,"message" to message,"meetingUrl" to appointment["meetingUrl"],"startAt" to appointment["startAt"],"endAt" to appointment["endAt"],"entry" to entry)+(if(reminder)mapOf("calendarPurpose" to "hr_reminder","calendarRecipient" to calendarRecipient,"calendarEntry" to calendarEntry)else emptyMap())+(if(context.containsKey("meetingWindow"))mapOf("externalMeetingWindow" to WecomMeetingWindows.expected(appointment,task).preview(appointment))else emptyMap())
    }
    fun preview(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","ccEmployeeIds"))
        return RecruitmentDb.tx{db->
            val appointment=schedules.row(JobRules.positiveId(input["id"]),actor,db,true)
            applications.managed(db,JobRules.positiveId(appointment["applicationRecordId"]),actor)
            val task=RecruitmentDb.query(db,"select $COLUMNS from hr_meeting_task where tenant_id=? and application_id=? and appointment_id=? and operation='create' and provider in ('wecom','livekit') order by found_time desc limit 1 for update",RecruitmentDb.scope+JobRules.positiveId(appointment["id"])).singleOrNull()?:JobRules.fail("尚无待发送的自动会议",409)
            if(!MeetingDispatchRules.valid(appointment,task))JobRules.fail("会议未生成或预约已变化，请刷新",409)
            val base=build(db,appointment,task)
            val copies=MeetingArrangementDispatch.copies(input["ccEmployeeIds"],RecruitmentDb.jsonList(RecruitmentDb.encode(base["employees"])).map{it["employeeId"].toString()}.toSet())
            val current=if(input.containsKey("ccEmployeeIds"))base+("copies" to copies)else base;val saved=RecruitmentDb.jsonMap(task["previewPayload"])
            var revision=task["revision"].toString().toInt()
            val stale=if(task["sendState"]=="submitted")!MeetingDispatchRules.same(current.filterKeys{it!="copies"},saved.filterKeys{it!="copies"})else !MeetingDispatchRules.same(current,saved)
            if(task["sendState"]!="submitted"&&stale){revision++;RecruitmentDb.update(db,"hr_meeting_task",JobRules.positiveId(task["id"]),mapOf("previewPayload" to RecruitmentDb.encode(current),"revision" to revision,"sendState" to "awaiting_confirmation"),actor)}
            mapOf("id" to task["id"],"appointmentId" to appointment["id"],"appointmentRevision" to appointment["revision"],"previewRevision" to revision,"sendState" to (task["sendState"]?:"awaiting_confirmation"),"confirmedAt" to task["sendConfirmedAt"],"stale" to (stale&&task["sendState"]=="submitted"),"content" to if(task["sendState"]=="submitted")saved else current,"calendar" to CalendarSync.info(db,JobRules.positiveId(appointment["id"])),"notifications" to RecruitmentDb.query(db,"select id,channel,state,error_code,error_message from hr_notification_task where tenant_id=? and application_id=? and payload->>'meetingTaskId'=? order by found_time,id",RecruitmentDb.scope+task["id"].toString()))
        }
    }
    fun confirm(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","previewRevision","requestId"))
        return RecruitmentDb.tx{db->
            val taskRef=RecruitmentDb.row(db,"hr_meeting_task",JobRules.positiveId(input["id"]),"id,appointment_id")
            val appointment=schedules.row(JobRules.positiveId(taskRef["appointmentId"]),actor,db,true)
            val app=applications.managed(db,JobRules.positiveId(appointment["applicationRecordId"]),actor)
            MeetingArrangementDispatch.replay(db,JobRules.positiveId(appointment["id"]),input)?.let{return@tx it}
            val task=RecruitmentDb.row(db,"hr_meeting_task",JobRules.positiveId(input["id"]),COLUMNS,true)
            confirmInside(db,input,actor,appointment,task,app,build(db,appointment,task))
        }
    }
    internal fun confirmInside(db:AnylineService<*>,input:Map<String,Any?>,actor:RecruitmentDb.Actor,appointment:Map<String,Any?>,task:Map<String,Any?>,app:Map<String,Any?>,current:Map<String,Any?>):Map<String,Any?> {
        HrAccess.requireEmployee(actor)
        if(app["archived"]==true||app["state"] in RecruitmentRules.terminal)JobRules.fail("投递已结束，不能发送会议安排",409)
        RecruitmentRules.checkRevision(appointment,input)
        if(task["revision"].toString()!=input["previewRevision"].toString()||!MeetingDispatchRules.valid(appointment,task))JobRules.fail("预览或面试安排已变化，请刷新",409)
        if(MeetingDispatchRules.hasEnded(appointment))JobRules.fail("已超过确认的面试结束时间，不能确认发送",409)
        val saved=RecruitmentDb.jsonMap(task["previewPayload"])
        if(saved.isEmpty()||!MeetingDispatchRules.same(saved,current))JobRules.fail("收件人或发送内容已变化，请重新预览后确认",409)
        if(task["sendState"]=="submitted")return mapOf("ok" to true,"duplicate" to true)
        if(saved["copies"]!=null){
            val selected=RecruitmentDb.jsonList(RecruitmentDb.encode(saved["copies"]))
            val resolved=MeetingArrangementDispatch.copies(selected.map{it["employeeId"]},RecruitmentDb.jsonList(RecruitmentDb.encode(saved["employees"]?:emptyList<Any>())).map{it["employeeId"].toString()}.toSet())
            if(!MeetingDispatchRules.same(mapOf("copies" to selected),mapOf("copies" to resolved)))JobRules.fail("抄送人关联已变化，请重新预览",409)
            if(selected.isNotEmpty()&&!input.containsKey("requestId"))JobRules.fail("请刷新页面后确认抄送发送",400)
        }
        if(task["sendState"]!="awaiting_confirmation")JobRules.fail("当前会议不能确认发送",409)
        val id=JobRules.positiveId(task["id"]);val aid=JobRules.positiveId(appointment["id"])
        RecruitmentDb.update(db,"hr_meeting_task",id,mapOf("sendState" to "submitted","sendConfirmedBy" to actor.id,"sendConfirmedAt" to RecruitmentDb.now()),actor)
        val payload=mapOf("title" to "面试会议已准备","text" to saved["message"],"meetingTaskId" to id.toString(),"meetingUrl" to saved["meetingUrl"],"message" to saved["message"],"member" to saved["member"],"connectionId" to saved["connectionId"],"appId" to saved["appId"])
        val recipients=RecruitmentDb.jsonList(RecruitmentDb.encode(saved["employees"]?:listOf(mapOf("employeeId" to saved["employeeId"],"member" to saved["member"]))))
        if(!input.containsKey("requestId"))for(person in recipients)schedules.notify(db,app,aid,appointment["revision"].toString().toInt(),"meeting_ready",JobRules.positiveId(person["employeeId"]),"employee",RecruitmentDb.now(),actor,payload+mapOf("member" to person["member"]))
        CalendarSync.enqueue(db,aid,actor)
        // Reminders created while waiting for approval may have been blocked. Only future, unsent reminders are resumed.
        RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "pending","errorCode" to null,"errorMessage" to null),"appointment_id=? and appointment_revision=? and event_type like 'reminder_%' and state='blocked' and error_code in ('MEETING_NOT_READY','MEETING_SEND_NOT_CONFIRMED') and available_at>?",listOf(aid,appointment["revision"],RecruitmentDb.now()),actor)
        RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "meeting_dispatch","entityId" to id,"operation" to "confirm_send","reason" to "HR确认日程及企微通知预览后发送","metadata" to RecruitmentDb.encode(mapOf("previewRevision" to task["revision"],"appointmentId" to aid.toString(),"recipientId" to saved["employeeId"]))),actor)
        if(input.containsKey("requestId"))return MeetingArrangementDispatch.enqueue(db,appointment,app,input+("ccEmployeeIds" to RecruitmentDb.jsonList(RecruitmentDb.encode(saved["copies"]?:emptyList<Any>())).map{it["employeeId"]}),actor,saved)
        return mapOf("ok" to true,"duplicate" to false)
    }
    /** Revalidate current content, sender permissions and platform bindings before each external effect. */
    fun authorized(db:AnylineService<*>,appointment:Map<String,Any?>,task:Map<String,Any?>):Boolean = try {
        if(task["sendState"]!="submitted"||!MeetingDispatchRules.valid(appointment,task))false else {
            val preview=RecruitmentDb.jsonMap(task["previewPayload"])
            HrAccess.requireEmployee(RecruitmentDb.Actor(JobRules.positiveId(task["sendConfirmedBy"]),"会议发送确认人","employee"))
            val current=build(db,appointment,task)
            fun core(value:Map<String,Any?>):Map<String,Any?> {
                val schedule=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(value["calendar"])["schedule"]).filterKeys{it!="attendees"}
                return value.filterKeys{it !in setOf("employees","employeeId","employeeName","member","calendar")}+mapOf("calendar" to mapOf("schedule" to schedule))
            }
            val original=RecruitmentDb.jsonList(RecruitmentDb.encode(preview["employees"]?:listOf(mapOf("employeeId" to preview["employeeId"])))) .map{it["employeeId"].toString()}.toSet()
            val authorizedPeople=com.zz.platform.sd.hr.interviewer.InterviewParticipantService.people(db,JobRules.positiveId(appointment["id"])).filter{it["assignmentState"]=="active"}.all{person->
                if(person["participantId"].toString() in original)true else person["sourceInvitationId"]?.let{vid->
                    val invitation=RecruitmentDb.row(db,com.zz.platform.sd.hr.interviewer.InterviewParticipantService.TABLE,JobRules.positiveId(vid),"id,state,recipient_id,appointment_id")
                    invitation["state"]=="accepted"&&invitation["recipientId"]==person["participantId"]&&invitation["appointmentId"].toString()==appointment["id"].toString()
                }?:false
            }
            authorizedPeople&&MeetingDispatchRules.same(core(preview),core(current))
        }
    }catch(e:com.zz.platform.sd.core.exception.ZZException){false}
}
