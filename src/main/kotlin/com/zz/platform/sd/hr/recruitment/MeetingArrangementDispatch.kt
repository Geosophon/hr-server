package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService
import org.noear.solon.Solon

internal object MeetingArrangementDispatchRules {
    fun ids(value:Any?):List<Long> {
        if(value==null)return emptyList()
        val ids=value as? List<*>?:JobRules.fail("抄送人须为员工数组",400)
        if(ids.size>50)JobRules.fail("每次最多选择50位抄送人",400)
        return ids.map{JobRules.positiveId(it,"抄送人")}.distinct()
    }
    fun request(input:Map<String,Any?>):String = RecruitmentRules.text(input,"requestId",100,true).also {
        if(!Regex("[A-Za-z0-9_-]{8,100}").matches(it))JobRules.fail("发送请求标识无效，请刷新重试",400)
    }
    fun title(title:Any?)=title.toString().removeSuffix("-抄送")+"-抄送"
    fun hrCalendar(originalHr:Map<String,Any?>,primary:List<Map<String,Any?>>,copies:List<Map<String,Any?>>,automatic:Map<String,Any?>?):Map<String,Any?> {
        // WeCom's organizer reminder already covers HR; participants and copies already have a calendar.
        if(RecruitmentDb.jsonMap(automatic?.get("calendarRecipient")).isNotEmpty())return emptyMap()
        return if((primary+copies).any{it["employeeId"].toString()==originalHr["employeeId"].toString()})emptyMap()else originalHr
    }
}

/** A dispatch is immutable; calendar identities survive successive dispatches. */
object MeetingArrangementDispatch {
    const val SEND="hr_meeting_arrangement_send"
    const val DELIVERY="hr_meeting_arrangement_delivery"
    const val COPY="hr_meeting_copy_calendar"
    const val EVENT="meeting_arrangement_sent"
    fun installed(db:AnylineService<*>)=RecruitmentDb.query(db,"select to_regclass(current_schema() || '.hr_meeting_arrangement_send') is not null as ready").single()["ready"]==true
    fun requireInstalled(db:AnylineService<*>) { if(!installed(db))JobRules.fail("会议安排发送功能尚未升级，请联系管理员执行兼容迁移",503) }
    fun replay(db:AnylineService<*>,aid:Long,input:Map<String,Any?>):Map<String,Any?>? {
        if(!input.containsKey("requestId"))return null
        requireInstalled(db)
        val request=MeetingArrangementDispatchRules.request(input)
        val row=RecruitmentDb.query(db,"select id,appointment_revision,founder from $SEND where tenant_id=? and application_id=? and appointment_id=? and request_id=?",RecruitmentDb.scope+listOf(aid,request)).singleOrNull()?:return null
        return mapOf("ok" to true,"duplicate" to true,"sendId" to row["id"],"revision" to row["appointmentRevision"])
    }
    private fun names(ids:List<Long>):Map<Long,String> {
        if(ids.isEmpty())return emptyMap()
        val rows=RecruitmentDb.query(getSysDb(),"select distinct u.id,u.name from zz_user u join zz_tenant_application_user m on m.user_id=u.id where u.status=1 and u.id>0 and m.tenant_id=? and m.application_id=? and u.id in (${ids.joinToString{"?"}})",RecruitmentDb.scope+ids)
        val result=rows.associate{JobRules.positiveId(it["id"]) to it["name"].toString()}
        if(ids.any{it !in result})JobRules.fail("抄送人已停用或不属于当前租户HR应用，请重新选择",400)
        return result
    }
    fun copies(value:Any?,primary:Set<String>):List<Map<String,Any?>> {
        val ids=MeetingArrangementDispatchRules.ids(value).filter{it.toString() !in primary}
        val names=names(ids)
        if(ids.isEmpty())return emptyList()
        val platform=Solon.context().getBean(PlatformWecom::class.java);val app=platform.application()
        return ids.map{mapOf("employeeId" to it.toString(),"employeeName" to names.getValue(it),"member" to platform.member(app,it))}
    }
    fun valid(db:AnylineService<*>,a:Map<String,Any?>,actor:RecruitmentDb.Actor) {
        HrAccess.requireEmployee(actor)
        if(a["state"]!="confirmed"||a["mode"]!="human"||MeetingDispatchRules.hasEnded(a))JobRules.fail("当前面试安排已失效或结束，不能发送",409)
        val app=RecruitmentDb.row(db,"hr_application",JobRules.positiveId(a["applicationRecordId"]),"id,state,archived")
        if(app["archived"]==true||app["state"] in RecruitmentRules.terminal)JobRules.fail("投递已结束，不能发送会议安排",409)
        if(!MeetingArrangements.ready(a))JobRules.fail("请先准备并确认面试安排",409)
    }
    fun enqueue(db:AnylineService<*>,a:Map<String,Any?>,app:Map<String,Any?>,input:Map<String,Any?>,actor:RecruitmentDb.Actor,automatic:Map<String,Any?>?=null,resend:Boolean=false,copyResolver:(Any?,Set<String>)->List<Map<String,Any?>> = ::copies,connectionResolver:()->PlatformWecom.Application? = {Solon.context().getBean(PlatformWecom::class.java).application()}):Map<String,Any?> {
        requireInstalled(db);valid(db,a,actor)
        val aid=JobRules.positiveId(a["id"])
        replay(db,aid,input)?.let{return it}
        val first=RecruitmentDb.query(db,"select founder,founder_name,snapshot::text as snapshot from $SEND where tenant_id=? and application_id=? and appointment_id=? order by id limit 1",RecruitmentDb.scope+aid).firstOrNull()
        val isResend=resend||first!=null
        // The current actor remains this batch's sender; the original sender never follows later operators.
        val savedHr=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(first?.get("snapshot"))["originalHr"])
        val originalHr=mapOf("employeeId" to (savedHr["employeeId"]?:first?.get("founder")?:actor.id).toString(),"employeeName" to (savedHr["employeeName"]?:first?.get("founderName")?:actor.name).toString())
        val people=com.zz.platform.sd.hr.interviewer.InterviewParticipantService.people(db,aid).filter{it["assignmentState"]=="active"&&it["confirmed"]==true}
        val primary=(automatic?.get("employees")?.let{RecruitmentDb.jsonList(RecruitmentDb.encode(it))}?:people.map{mapOf("employeeId" to it["participantId"],"employeeName" to it["employeeName"])})
        if(primary.isEmpty())JobRules.fail("没有有效面试官，请重新安排",409)
        val copy=copyResolver(input["ccEmployeeIds"],primary.map{it["employeeId"].toString()}.toSet())
        val hrCalendar=MeetingArrangementDispatchRules.hrCalendar(originalHr,primary,copy,automatic)
        val unknown=RecruitmentDb.query(db,"select id from hr_calendar_sync where tenant_id=? and application_id=? and appointment_id=? and state in ('running','unknown') union all select id from $COPY where tenant_id=? and application_id=? and appointment_id=? and state in ('running','unknown')",RecruitmentDb.scope+aid+RecruitmentDb.scope+aid)
        if(unknown.isNotEmpty())JobRules.fail("日程正在处理或结果未知，请完成核查后再次发送",409)
        val connection=if(automatic==null&&(copy.isNotEmpty()||hrCalendar.isNotEmpty()))connectionResolver()else null
        val snapshot=RecruitmentDb.jsonMap(app["snapshot"])
        val title=if(automatic!=null)"面试会议已准备"else"面试安排有更新"
        val display=if(a["meetingProvider"]=="livekit")a+("meetingUrl" to automatic?.get("entry"))else a
        val details=NotificationContent.details(RecruitmentDb.jsonMap(snapshot["profile"])["name"],primary.map{it["employeeName"]},display,meetingUrl=display["meetingUrl"])
        val text=NotificationContent.text(if(MeetingArrangements.offline(a))"线下面试安排已确认，请按已确认的面试时间到场。"else"面试会议已准备，请按时参加。",details)
        val calendarTitle=automatic?.let{RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(it["calendar"])["schedule"])["summary"]}?:"人工${InterviewFlow.name(a["roundNo"].toString().toInt())} · ${RecruitmentDb.jsonMap(snapshot["job"])["title"]} · ${RecruitmentDb.jsonMap(snapshot["profile"])["name"]}"
        val content=display.filterKeys{it in setOf("startAt","endAt","roundNo","meetingMode","meetingAddress","meetingUrl","meetingProvider","meetingInvitation")}+mapOf("title" to title,"text" to text,"calendarTitle" to calendarTitle,"primary" to primary,"copies" to copy,"originalHr" to originalHr,"candidateName" to RecruitmentDb.jsonMap(snapshot["profile"])["name"],"jobTitle" to RecruitmentDb.jsonMap(snapshot["job"])["title"],"automatic" to (automatic!=null),"connectionId" to (automatic?.get("connectionId")?:connection?.connectionId?.toString()),"appId" to (automatic?.get("appId")?:connection?.appId?.toString()))
        val send=RecruitmentDb.insert(db,SEND,mapOf("appointmentId" to aid,"appointmentRevision" to a["revision"].toString().toInt(),"participantRevision" to a["participantRevision"].toString().toInt(),"requestId" to MeetingArrangementDispatchRules.request(input),"sendKind" to if(isResend)"resend"else"initial","snapshot" to RecruitmentDb.encode(content+("hrCalendarRecipient" to hrCalendar)),"confirmedAt" to RecruitmentDb.now()),actor)
        val hrNotice=if(isResend&&(primary+copy).none{it["employeeId"].toString()==originalHr["employeeId"]})listOf(originalHr+mapOf("kind" to "employee","role" to "hr_reminder"))else emptyList()
        val recipients=primary.map{it+mapOf("kind" to "employee","role" to "primary")}+copy.map{it+mapOf("kind" to "employee","role" to "cc")}+hrNotice+(if(automatic==null)listOf(mapOf("employeeId" to a["candidateId"],"employeeName" to content["candidateName"],"kind" to "candidate","role" to "primary"))else emptyList())
        recipients.forEach{person->
            val recipient=JobRules.positiveId(person["employeeId"]);val kind=person["kind"].toString();val role=person["role"].toString()
            for(channel in listOf("in_app",if(kind=="candidate")"wechat"else"wecom")){
                val description=if(role=="hr_reminder")"会议安排已再次发送，请查看当前安排并跟进。"else text.lineSequence().first()
                val payload=mapOf("arrangementSendId" to send.toString(),"arrangementRole" to role,"title" to if(role=="cc")MeetingArrangementDispatchRules.title(title)else title,"text" to if(role=="hr_reminder")NotificationContent.text(description,details)else text,"noticeDetails" to (if(kind=="candidate")details+("people" to content["candidateName"])else if(role=="cc"&&a["meetingProvider"]=="livekit")details+("place" to "系统视频面试，请查看抄送安排")else details),"noticeDescription" to description,"member" to person["member"],"connectionId" to content["connectionId"],"appId" to content["appId"],"meetingMode" to a["meetingMode"],"meetingAddress" to a["meetingAddress"])
                val task=RecruitmentDb.insert(db,"hr_notification_task",mapOf("applicationRecordId" to JobRules.positiveId(app["id"]),"appointmentId" to aid,"appointmentRevision" to a["revision"].toString().toInt(),"eventType" to EVENT,"recipientKind" to kind,"recipientId" to recipient,"channel" to channel,"state" to "pending","dedupeKey" to "$EVENT:$send:$kind:$recipient:$channel","payload" to RecruitmentDb.encode(payload),"availableAt" to RecruitmentDb.now()),actor)
                delivery(db,send,recipient,person["employeeName"].toString(),kind,role,channel,task,null,actor)
            }
        }
        CalendarSync.enqueue(db,aid,actor)
        val calendar=RecruitmentDb.query(db,"select id,desired_send_id from hr_calendar_sync where tenant_id=? and application_id=? and appointment_id=? for update",RecruitmentDb.scope+aid).singleOrNull()
        if(calendar!=null){
            calendar["desiredSendId"]?.let{finishCalendar(db,JobRules.positiveId(it),JobRules.positiveId(calendar["id"]),"cancelled","SUPERSEDED","新的发送已替代尚未处理的日程")}
            RecruitmentDb.update(db,CalendarSync.TABLE,JobRules.positiveId(calendar["id"]),mapOf("desiredSendId" to send,"state" to "pending","errorCode" to null,"errorMessage" to null),actor)
            val hr=automatic?.get("calendarRecipient")?.let{RecruitmentDb.jsonMap(it)}?.takeIf{it.isNotEmpty()}
            (if(hr!=null)listOf(hr+("role" to "hr_reminder"))else primary.map{it+("role" to "primary")}).forEach{delivery(db,send,JobRules.positiveId(it["employeeId"]),it["employeeName"].toString(),"employee",it["role"].toString(),"calendar",null,JobRules.positiveId(calendar["id"]),actor)}
        }
        // Historical recipients keep receiving current arrangement updates, without another notice.
        val previous=RecruitmentDb.query(db,"select c.id,c.recipient_id,c.desired_send_id,(select d.recipient_name from $DELIVERY d where d.tenant_id=c.tenant_id and d.application_id=c.application_id and d.calendar_sync_id=c.id and d.channel='calendar' order by d.id desc limit 1) as recipient_name from $COPY c where tenant_id=? and application_id=? and appointment_id=?",RecruitmentDb.scope+aid)
        val mainHr=RecruitmentDb.jsonMap(automatic?.get("calendarRecipient"))
        val covered=if(mainHr.isNotEmpty())listOf(mainHr)else primary
        val coveredIds=covered.map{it["employeeId"].toString()}.toSet()
        // A former reminder/copy now covered by the main event must be retired, not duplicated.
        previous.filter{it["recipientId"].toString() in coveredIds}.forEach{old->
            RecruitmentDb.update(db,COPY,JobRules.positiveId(old["id"]),mapOf("action" to "cancel","state" to "pending"),actor)
        }
        val selected=copy+listOf(hrCalendar).filter{it.isNotEmpty()}
        val allCopies=(selected+previous.map{mapOf("employeeId" to it["recipientId"],"employeeName" to it["recipientName"])}).distinctBy{it["employeeId"].toString()}.filter{it["employeeId"].toString() !in coveredIds}
        for(person in allCopies){
            val recipient=JobRules.positiveId(person["employeeId"]);val old=previous.firstOrNull{it["recipientId"].toString()==recipient.toString()}
            if(old!=null)finishCalendar(db,JobRules.positiveId(old["desiredSendId"]),JobRules.positiveId(old["id"]),"cancelled","SUPERSEDED","新的安排已替代尚未处理的日程")
            val role=if(hrCalendar["employeeId"].toString()==recipient.toString())"hr_reminder"else"cc"
            val binding=(if(person["member"]!=null)mapOf("member" to person["member"])else emptyMap())+(if(person["member"]!=null||role=="hr_reminder")mapOf("connectionId" to content["connectionId"]?.let{JobRules.positiveId(it)},"appId" to content["appId"]?.let{JobRules.positiveId(it)})else emptyMap())
            val data=binding+mapOf("desiredSendId" to send,"desiredRevision" to a["revision"].toString().toInt(),"action" to "upsert","state" to "pending","errorCode" to null,"errorMessage" to null)
            val calendarId=if(old==null)RecruitmentDb.insert(db,COPY,data+mapOf("appointmentId" to aid,"recipientId" to recipient),actor)else JobRules.positiveId(old["id"]).also{RecruitmentDb.update(db,COPY,it,data,actor)}
            delivery(db,send,recipient,person["employeeName"].toString(),"employee",role,"calendar",null,calendarId,actor)
        }
        return mapOf("ok" to true,"sendId" to send.toString(),"revision" to a["revision"],"duplicate" to false)
    }
    private fun delivery(db:AnylineService<*>,send:Long,recipient:Long,name:String,kind:String,role:String,channel:String,task:Long?,calendar:Long?,actor:RecruitmentDb.Actor)=RecruitmentDb.insert(db,DELIVERY,mapOf("sendId" to send,"recipientId" to recipient,"recipientName" to name,"recipientKind" to kind,"recipientRole" to role,"channel" to channel,"notificationTaskId" to task,"calendarSyncId" to calendar,"state" to "pending"),actor)
    fun finishCalendar(db:AnylineService<*>,send:Long,id:Long,state:String,code:String?=null,message:String?=null,external:String?=null) {
        RecruitmentDb.updateWhere(db,DELIVERY,mapOf("state" to state,"errorCode" to code,"errorMessage" to message,"externalId" to external,"finishedAt" to RecruitmentDb.now()),"send_id=? and calendar_sync_id=? and channel='calendar' and state in ('pending','running')",listOf(send,id),RecruitmentDb.system)
    }
    fun cancelCopies(db:AnylineService<*>,aid:Long,actor:RecruitmentDb.Actor) {
        if(!installed(db))return
        RecruitmentDb.updateWhere(db,COPY,mapOf("action" to "cancel","state" to "pending"),"appointment_id=? and state not in ('running','unknown')",listOf(aid),actor)
        RecruitmentDb.updateWhere(db,COPY,mapOf("action" to "cancel"),"appointment_id=? and state in ('running','unknown')",listOf(aid),actor)
    }
    fun send(db:AnylineService<*>,id:Long)=RecruitmentDb.row(db,SEND,id,"id,appointment_id,appointment_revision,participant_revision,founder,request_id,snapshot::text as snapshot")
    fun authorized(db:AnylineService<*>,s:Map<String,Any?>,a:Map<String,Any?>):Boolean {
        val actor=RecruitmentDb.Actor(JobRules.positiveId(s["founder"]),"安排发送人","employee")
        val auto=RecruitmentDb.jsonMap(s["snapshot"])["automatic"]==true
        return HrAccess.hasButton(actor,"appointmentList",if(auto)"confirmMeetingSend"else"meeting")&&a["state"]=="confirmed"&&a["revision"].toString()==s["appointmentRevision"].toString()&&!MeetingDispatchRules.hasEnded(a)&&MeetingArrangements.ready(a)&&RecruitmentDb.row(db,"hr_application",JobRules.positiveId(a["applicationRecordId"]),"id,state,archived").let{it["archived"]!=true&&it["state"] !in RecruitmentRules.terminal}
    }
    fun validateNotice(db:AnylineService<*>,task:Map<String,Any?>):Boolean {
        val s=send(db,JobRules.positiveId(RecruitmentDb.jsonMap(task["payload"])["arrangementSendId"]))
        val a=RecruitmentDb.row(db,"hr_appointment",JobRules.positiveId(s["appointmentId"]),"id,application_record_id,state,revision,participant_revision,mode,start_at,end_at,meeting_state,meeting_url,meeting_mode,meeting_address,meeting_provider")
        if(!authorized(db,s,a)||a["participantRevision"].toString()!=s["participantRevision"].toString())return false
        val rows=RecruitmentDb.query(db,"select recipient_role from $DELIVERY where tenant_id=? and application_id=? and send_id=? and notification_task_id=? and recipient_id=?",RecruitmentDb.scope+listOf(JobRules.positiveId(s["id"]),JobRules.positiveId(task["id"]),JobRules.positiveId(task["recipientId"])))
        if(rows.isEmpty())return false
        if(task["recipientKind"]=="employee") {
            if(names(listOf(JobRules.positiveId(task["recipientId"]))).isEmpty())return false
            if(rows.single()["recipientRole"]=="primary"&&!com.zz.platform.sd.hr.interviewer.InterviewParticipantService.active(db,JobRules.positiveId(a["id"]),JobRules.positiveId(task["recipientId"])))return false
            if(rows.single()["recipientRole"]=="hr_reminder"){
                val original=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(s["snapshot"])["originalHr"])
                if(original["employeeId"].toString()!=task["recipientId"].toString()||!HrAccess.hasButton(RecruitmentDb.Actor(JobRules.positiveId(task["recipientId"]),"首次发送HR","employee"),"appointmentList","detail"))return false
            }
        }
        if(RecruitmentDb.jsonMap(s["snapshot"])["automatic"]==true){
            val approved=MeetingDispatch.approvedTask(db,a)?:return false
            if(!Solon.context().getBean(MeetingDispatch::class.java).authorized(db,a,approved))return false
        }
        return true
    }
}
