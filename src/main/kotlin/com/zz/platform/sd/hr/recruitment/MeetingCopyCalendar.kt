package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.logging.FailureLog
import org.noear.solon.annotation.Component
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.ZoneOffset

internal object MeetingCopyCalendarRules {
    fun marker(id:Any?)="HR抄送日程关联:$id"
    fun hrReminder(task:Map<String,Any?>,snapshot:Map<String,Any?>):Boolean =
        task["recipientId"]!=null&&RecruitmentDb.jsonMap(snapshot["hrCalendarRecipient"])["employeeId"]?.toString()==task["recipientId"].toString()
    fun body(task:Map<String,Any?>,snapshot:Map<String,Any?>,member:String,entry:String):Map<String,Any?> {
        if(member.isBlank()||member=="@all"||member.contains('|')||member.any{it.isWhitespace()})JobRules.fail("抄送日程成员无效",503)
        if(hrReminder(task,snapshot)){
            val appointment=snapshot+("snapshot" to mapOf("job" to mapOf("title" to snapshot["jobTitle"]),"profile" to mapOf("name" to snapshot["candidateName"])))
            val schedule=RecruitmentDb.jsonMap(CalendarSync.reminderBody(task,appointment,member,entry)["schedule"]).toMutableMap()
            // Keep the existing per-recipient identity so reconciliation also works after a role change.
            schedule["description"]=schedule["description"].toString().replace(CalendarSync.marker(task["id"]),marker(task["id"]))
            return mapOf("schedule" to schedule)
        }
        val text=if(snapshot["meetingProvider"]=="livekit")snapshot["text"].toString().replace(snapshot["meetingUrl"]?.toString().orEmpty().takeIf{it.isNotBlank()}?:"__missing__","系统视频面试（只读安排）")else snapshot["text"]
        val schedule=linkedMapOf<String,Any?>("start_time" to RecruitmentDb.instant(snapshot["startAt"]).toEpochSecond(ZoneOffset.UTC),"end_time" to RecruitmentDb.instant(snapshot["endAt"]).toEpochSecond(ZoneOffset.UTC),"is_whole_day" to 0,"attendees" to listOf(mapOf("userid" to member)),"summary" to MeetingArrangementDispatchRules.title(snapshot["calendarTitle"]),"description" to "${marker(task["id"])}\n$text\n查看抄送安排：$entry","reminders" to mapOf("is_remind" to 1,"remind_before_event_secs" to 900,"is_repeat" to 0,"timezone" to 8))
        task["externalId"]?.let{schedule["schedule_id"]=it}
        return mapOf("schedule" to schedule)
    }
}

/** Same application credentials and official API; results never trigger a blind second create. */
@Component
open class MeetingCopyCalendar(private val platform:PlatformWecom,private val dispatch:MeetingDispatch) {
    private val cols="connection_id,app_id,member,id,appointment_id,recipient_id,desired_send_id,synced_send_id,desired_revision,action,state,external_id,attempts,lease_until,error_code,error_message"
    private val http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build()
    internal open fun request(operation:String,body:Map<String,Any?>,token:String):Map<String,Any?> {
        val req=HttpRequest.newBuilder(URI("https://qyapi.weixin.qq.com/cgi-bin/oa/schedule/$operation?access_token="+URLEncoder.encode(token,"UTF-8"))).timeout(Duration.ofSeconds(12)).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(RecruitmentDb.encode(body))).build()
        return ProviderHttp.json(http.send(req,HttpResponse.BodyHandlers.ofInputStream()),65536,15)
    }
    fun runOnce() {
        if(!WecomEnvironment.enabled())return
        val db=RecruitmentDb.db();if(!MeetingArrangementDispatch.installed(db))return
        val tasks=RecruitmentDb.tx{tx->
            val rows=RecruitmentDb.query(tx,"select $cols from hr_meeting_copy_calendar where tenant_id=? and application_id=? and (state='pending' or state='running' and lease_until<=?) order by update_time,id limit 10 for update skip locked",RecruitmentDb.scope+RecruitmentDb.now())
            rows.mapNotNull{row->
                val expired=row["state"]=="running"
                RecruitmentDb.update(tx,MeetingArrangementDispatch.COPY,JobRules.positiveId(row["id"]),mapOf("state" to if(expired)"unknown"else"running","attempts" to if(expired)row["attempts"].toString().toInt()else row["attempts"].toString().toInt()+1,"leaseUntil" to if(expired)null else RecruitmentDb.now().plusMinutes(2),"errorCode" to if(expired)"LEASE_EXPIRED"else null,"errorMessage" to if(expired)"日程调用结果未知，请先核查"else null),RecruitmentDb.system)
                if(expired){MeetingArrangementDispatch.finishCalendar(tx,JobRules.positiveId(row["desiredSendId"]),JobRules.positiveId(row["id"]),"unknown","LEASE_EXPIRED","日程调用结果未知，请先核查");null}else row
            }
        }
        tasks.forEach{process(it)}
    }
    private fun finish(task:Map<String,Any?>,state:String,code:String?=null,message:String?=null,external:String?=null) {
        RecruitmentDb.tx{db->
            val current=RecruitmentDb.row(db,MeetingArrangementDispatch.COPY,JobRules.positiveId(task["id"]),cols,true)
            if(current["attempts"].toString().toInt()!=task["attempts"].toString().toInt()+1)return@tx
            val changed=current["desiredSendId"]!=task["desiredSendId"]||current["action"]!=task["action"]
            RecruitmentDb.update(db,MeetingArrangementDispatch.COPY,JobRules.positiveId(task["id"]),mapOf("state" to if(changed&&state!="unknown")"pending"else state,"externalId" to (external?:current["externalId"]),"syncedSendId" to if(state=="synced")JobRules.positiveId(task["desiredSendId"])else current["syncedSendId"]?.let{JobRules.positiveId(it)},"errorCode" to code,"errorMessage" to message,"leaseUntil" to null),RecruitmentDb.system)
            MeetingArrangementDispatch.finishCalendar(db,JobRules.positiveId(task["desiredSendId"]),JobRules.positiveId(task["id"]),state,code,message,external)
        }
    }
    private fun process(task:Map<String,Any?>) {
        if(task["action"]=="cancel"&&task["externalId"]==null){finish(task,"cancelled");return}
        val send=MeetingArrangementDispatch.send(RecruitmentDb.db(),JobRules.positiveId(task["desiredSendId"]))
        val a=RecruitmentDb.row(RecruitmentDb.db(),"hr_appointment",JobRules.positiveId(task["appointmentId"]),"id,state,revision,application_record_id,participant_revision,mode,start_at,end_at,meeting_mode,meeting_address,meeting_state,meeting_url,meeting_provider")
        val snapshot=RecruitmentDb.jsonMap(send["snapshot"])
        if(task["action"]!="cancel"&&!MeetingArrangementDispatch.authorized(RecruitmentDb.db(),send,a)) {
            if(task["externalId"]==null){finish(task,"cancelled","STALE_APPOINTMENT","面试安排已变化");return}
            RecruitmentDb.tx{db->RecruitmentDb.update(db,MeetingArrangementDispatch.COPY,JobRules.positiveId(task["id"]),mapOf("action" to "cancel"),RecruitmentDb.system)}
            finish(task,"cancelled","STALE_APPOINTMENT","安排已变化，正在清理原日程");return
        }
        val operation=if(task["action"]=="cancel")"del"else if(task["externalId"]==null)"add"else"update"
        val prepared=try{prepare(task,a,snapshot,operation)}catch(e:Exception){FailureLog.warn("calendar.copy.prepare.failed",e,"taskId" to task["id"]);finish(task,"blocked","COPY_CALENDAR_CONFIG","日程接收人、应用日程权限或发送授权未就绪");return}
        try {
            val response=request(operation,prepared.body,prepared.token);val code=response["errcode"]?.toString()?.toLongOrNull()
            if(code==null){finish(task,"unknown","CALENDAR_RESULT_UNCONFIRMED","日程返回结果不明确，请先核查");return}
            if(code!=0L){finish(task,"failed","WECOM_CALENDAR_REJECTED_$code","企微拒绝日程请求，错误码：$code");return}
            val external=if(operation=="add")response["schedule_id"]?.toString()?.takeIf{it.isNotBlank()&&it.length<=200}else task["externalId"]?.toString()
            if(external==null){finish(task,"unknown","CALENDAR_ID_MISSING","企微未返回日程编号，请先核查");return}
            finish(task,if(operation=="del")"cancelled"else"synced",external=external)
        }catch(e:Exception){FailureLog.warn("calendar.copy.request.failed",e,"taskId" to task["id"]);finish(task,"unknown","CALENDAR_RESULT_UNKNOWN","日程调用结果未知，请先核查")}
    }
    internal data class Prepared(val body:Map<String,Any?>,val token:String)
    internal open fun prepare(task:Map<String,Any?>,a:Map<String,Any?>,snapshot:Map<String,Any?>,operation:String):Prepared {
        val send=MeetingArrangementDispatch.send(RecruitmentDb.db(),JobRules.positiveId(task["desiredSendId"]))
            val app=platform.requireApi("SCHEDULE")
            if(task["connectionId"]!=null&&(task["connectionId"].toString()!=app.connectionId.toString()||task["appId"].toString()!=app.appId.toString()))JobRules.fail("日程所属企微应用已变化",503)
            if(operation!="del"&&snapshot["automatic"]==true){val approved=MeetingDispatch.approvedTask(RecruitmentDb.db(),a)?:JobRules.fail("会议发送授权已失效",409);if(!dispatch.authorized(RecruitmentDb.db(),a,approved))JobRules.fail("会议发送授权已失效",409)}
            val recipient=JobRules.positiveId(task["recipientId"])
            if(operation!="del"&&!com.zz.platform.sd.hr.security.HrAccess.member(RecruitmentDb.Actor(recipient,"抄送人","employee")))JobRules.fail("抄送员工已失效",403)
            val member=if(operation=="del")""else platform.member(app,recipient)
            if(operation!="del"&&task["member"]!=null&&task["member"]!=member)JobRules.fail("抄送成员关联已变化，请重新确认发送",409)
            val reminder=MeetingCopyCalendarRules.hrReminder(task,snapshot)
            if(operation!="del"&&reminder&&!com.zz.platform.sd.hr.security.HrAccess.hasButton(RecruitmentDb.Actor(recipient,"安排HR","employee"),"appointmentList","detail"))JobRules.fail("安排HR查看权限已失效",403)
            val entry=if(reminder)EmployeeNotificationLinks.appointments(platform.employeeEntry(app))+"?recordId=${task["appointmentId"]}"else platform.employeeEntry(app).substringBefore('#')+"#/meeting-copies/${send["id"]}"
            val body=if(operation=="del")mapOf("schedule_id" to task["externalId"])else MeetingCopyCalendarRules.body(task,snapshot,member,entry)
            return Prepared(body,platform.token(app,"SCHEDULE"))
    }
    fun retry(p:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(p,setOf("id","expectedAttempts","taskType"));HrAccessCheck(actor)
        return RecruitmentDb.tx{db->val row=RecruitmentDb.row(db,MeetingArrangementDispatch.COPY,JobRules.positiveId(p["id"]),cols,true)
            if(row["state"] !in setOf("blocked","failed")||row["attempts"].toString()!=p["expectedAttempts"].toString())JobRules.fail("仅明确失败的日程可重试，未知结果须先核查",409)
            RecruitmentDb.update(db,MeetingArrangementDispatch.COPY,JobRules.positiveId(row["id"]),mapOf("state" to "pending","errorCode" to null,"errorMessage" to null),actor)
            mapOf("ok" to true)}
    }
    fun reconcile(p:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(p,setOf("id","externalId","taskType"));HrAccessCheck(actor)
        val row=RecruitmentDb.row(RecruitmentDb.db(),MeetingArrangementDispatch.COPY,JobRules.positiveId(p["id"]),cols)
        if(row["state"]!="unknown")JobRules.fail("当前日程无需核查",409)
        val external=row["externalId"]?.toString()?:RecruitmentRules.text(p,"externalId",200,true)
        val result=request("get",mapOf("schedule_id_list" to listOf(external)),platform.token(capability="SCHEDULE"))
        val schedule=(result["schedule_list"] as? List<*>)?.filterIsInstance<Map<*,*>>()?.singleOrNull()
        if(result["errcode"].toString()!="0"||schedule?.get("schedule_id")!=external||schedule["description"]?.toString()?.lineSequence()?.any{it==MeetingCopyCalendarRules.marker(row["id"])}!=true)JobRules.fail("日程归属未核实",409)
        val cancelled=schedule["status"].toString()=="1"
        if(schedule["status"].toString() !in setOf("0","1")||cancelled&&row["action"]!="cancel")JobRules.fail("日程状态无法核实",409)
        RecruitmentDb.tx{db->val current=RecruitmentDb.row(db,MeetingArrangementDispatch.COPY,JobRules.positiveId(row["id"]),cols,true)
            if(current["state"]!="unknown"||current["attempts"]!=row["attempts"])JobRules.fail("任务已变化，请刷新",409)
            RecruitmentDb.update(db,MeetingArrangementDispatch.COPY,JobRules.positiveId(row["id"]),mapOf("state" to if(cancelled)"cancelled"else"pending","externalId" to external,"errorCode" to null,"errorMessage" to null),actor)
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "copy_calendar","entityId" to JobRules.positiveId(row["id"]),"operation" to "reconcile","reason" to "官方详情已验证抄送日程标识","metadata" to "{}"),actor)
        }
        return mapOf("ok" to true)
    }
    private fun HrAccessCheck(actor:RecruitmentDb.Actor)=com.zz.platform.sd.hr.security.HrAccess.requireEmployee(actor)
}
