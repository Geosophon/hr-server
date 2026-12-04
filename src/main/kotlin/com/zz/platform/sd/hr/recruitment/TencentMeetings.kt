package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import java.net.URI
import java.net.URLEncoder
import java.net.http.*
import java.time.*
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object TencentMeetingRules {
    fun signature(key:String,secret:String,method:String,nonce:String,time:String,path:String,body:String):String {
        val value="$method\nX-TC-Key=$key&X-TC-Nonce=$nonce&X-TC-Timestamp=$time\n$path\n$body"
        val mac=Mac.getInstance("HmacSHA256");mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8),"HmacSHA256"))
        val hex=mac.doFinal(value.toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it.toInt() and 255)}
        return Base64.getEncoder().encodeToString(hex.toByteArray(Charsets.UTF_8))
    }
}
@Component
class TencentMeetings(private val applications:ApplicationService,private val schedules:SchedulingService,private val wecom:WecomMeetings) {
    private class Rejected(message:String):RuntimeException(message)
    private val client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()
    private val cols="id,appointment_id,appointment_revision,operation,state,revision,external_meeting_id,meeting_url,request_marker,attempts,lease_until,error_message,provider,provider_context::text as provider_context,send_state"
    private fun legacyReady()=Solon.cfg().getBool("hr.meeting.enabled",false)&&listOf("app-id","secret-id","secret-key","userid").all{!Solon.cfg().get("hr.meeting.$it").isNullOrBlank()}
    fun ready()=Solon.cfg().getBool("hr.meeting.enabled",false)&&wecom.ready()
    private fun preparation(actor:RecruitmentDb.Actor)=MeetingPreparationRules.check(Solon.cfg().getBool("hr.meeting.enabled",false)){wecom.context(actor)}
    fun setup(actor:RecruitmentDb.Actor,appointment:Map<String,Any?>?=null):Map<String,Any?> =
        if(appointment!=null&&MeetingDispatchRules.hasEnded(appointment))mapOf("ready" to false,"errorMessage" to WecomMeetingWindows.HISTORICAL)
        else preparation(actor).let{mapOf("ready" to it.ready,"errorMessage" to it.errorMessage)}
    fun info(id:Long)=RecruitmentDb.query("select $cols from hr_meeting_task where tenant_id=? and application_id=? and appointment_id=? order by found_time desc,id desc limit 1",RecruitmentDb.scope+id).firstOrNull()?.let{it.filterKeys{key->key!="providerContext"}+mapOf("title" to MeetingContent.expected(it)["title"],"autoRecovery" to MeetingRecovery.public(it))}
    fun recoveryDue(id:Long):Boolean = RecruitmentDb.query("select $cols from hr_meeting_task where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+id).firstOrNull()?.let{MeetingRecovery.due(it)}?:false
    fun request(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision"))
        return RecruitmentDb.tx{db->var appointment=schedules.row(JobRules.positiveId(input["id"]),actor,db,true);applications.managed(db,JobRules.positiveId(appointment["applicationRecordId"]),actor);RecruitmentRules.checkRevision(appointment,input)
            if(appointment["state"]!="confirmed"||appointment["mode"]!="human")JobRules.fail("请在人工面试时间确认后生成会议",409)
            if(MeetingDispatchRules.hasEnded(appointment))JobRules.fail(WecomMeetingWindows.HISTORICAL,409)
            if(appointment["meetingUrl"]!=null&&!appointment["meetingUrl"].toString().isBlank())JobRules.fail("本次安排已有会议链接",409)
            val aid=JobRules.positiveId(appointment["id"])
            if(MeetingArrangements.offline(appointment)){
                val revision=appointment["revision"].toString().toInt()+1
                RecruitmentDb.update(db,"hr_appointment",aid,mapOf("revision" to revision,"meetingAddress" to null),actor)
                RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled"),"appointment_id=? and event_type not like 'reminder_%' and state in ('pending','blocked','running','retry_wait')",listOf(aid),actor)
                RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("appointmentRevision" to revision,"state" to "blocked","errorCode" to "MEETING_NOT_READY","payload" to RecruitmentDb.encode(mapOf("title" to "面试即将开始","text" to "请查看最新面试安排，并按页面提示操作。"))),"appointment_id=? and event_type like 'reminder_%' and state in ('pending','blocked','running','retry_wait') and available_at>?",listOf(aid,RecruitmentDb.now()),actor)
                appointment=appointment+mapOf("revision" to revision)
            }
            val old=RecruitmentDb.query(db,"select $cols from hr_meeting_task where tenant_id=? and application_id=? and appointment_id=? and appointment_revision=? and operation='create' order by found_time desc,id desc",RecruitmentDb.scope+listOf(aid,appointment["revision"])).firstOrNull()
            if(old!=null&&old["state"] in setOf("pending","running","unknown","ready"))JobRules.fail("会议创建已发起；未知结果请先核查",409)
            val preparation=preparation(actor)
            val state=if(preparation.ready)"pending"else"blocked"
            val data=mapOf("state" to state,"provider" to "wecom","providerContext" to RecruitmentDb.encode(if(old?.get("externalMeetingId")!=null)RecruitmentDb.jsonMap(old["providerContext"])else preparation.context),"sendState" to "awaiting_confirmation","errorMessage" to preparation.errorMessage)
            val id=if(old!=null&&old["appointmentRevision"].toString()==appointment["revision"].toString()){RecruitmentDb.update(db,"hr_meeting_task",JobRules.positiveId(old["id"]),data,actor);JobRules.positiveId(old["id"])}else RecruitmentDb.insert(db,"hr_meeting_task",data+mapOf("appointmentId" to aid,"appointmentRevision" to appointment["revision"],"operation" to "create","requestMarker" to "HR-$aid-${appointment["revision"]}"),actor)
            RecruitmentDb.update(db,"hr_appointment",aid,mapOf("meetingMode" to "auto","meetingState" to state,"meetingProvider" to "wecom"),actor)
            mapOf("id" to id.toString(),"state" to state,"errorMessage" to preparation.errorMessage)}
    }
    private fun api(method:String,path:String,data:Map<String,Any?> = emptyMap()):Map<String,Any?> {
        if(!legacyReady())JobRules.fail("腾讯会议自动创建未配置",503)
        val cfg=Solon.cfg();val key=cfg.get("hr.meeting.secret-id");val body=if(method=="GET")""else RecruitmentDb.encode(data)
        val nonce=java.security.SecureRandom().nextInt(Int.MAX_VALUE-1).plus(1).toString();val timestamp=Instant.now().epochSecond.toString()
        val builder=HttpRequest.newBuilder(URI("https://api.meeting.qq.com$path")).timeout(Duration.ofSeconds(20))
            .header("Content-Type","application/json").header("X-TC-Key",key).header("X-TC-Nonce",nonce).header("X-TC-Timestamp",timestamp)
            .header("X-TC-Signature",TencentMeetingRules.signature(key,cfg.get("hr.meeting.secret-key"),method,nonce,timestamp,path,body)).header("AppId",cfg.get("hr.meeting.app-id")).header("X-TC-Registered","1")
        cfg.get("hr.meeting.sdk-id")?.takeIf{it.isNotBlank()}?.let{builder.header("SdkId",it)}
        val response=client.send(builder.method(method,if(method=="GET")HttpRequest.BodyPublishers.noBody()else HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofInputStream())
        val stream=response.body();val timer=bodyDeadline.schedule({try{stream.close()}catch(_:java.io.IOException){log.debug{"会议响应流关闭结束"}}},20,java.util.concurrent.TimeUnit.SECONDS)
        val bytes=try{stream.use{it.readNBytes(262145)}}finally{timer.cancel(false)}
        if(bytes.size>262144)JobRules.fail("腾讯会议响应过大，须核查外部结果",502)
        if(response.statusCode() in 400..499)throw Rejected("腾讯会议拒绝操作，请检查账号权限或配额")
        if(response.statusCode() !in 200..299)JobRules.fail("腾讯会议返回HTTP ${response.statusCode()}，请核对账号权限、配置或配额",502)
        val result=if(bytes.isEmpty())emptyMap()else RecruitmentDb.jsonMap(bytes.decodeToString())
        if(result["error_info"]!=null)throw Rejected("腾讯会议拒绝操作，请检查配置、权限或配额")
        return result
    }
    /** Match HR commands: application -> appointment -> meeting task. Never hold a task while waiting for its appointment. */
    private fun lockedTask(db:org.anyline.service.AnylineService<*>,id:Long):Map<String,Any?> {
        val reference=RecruitmentDb.row(db,"hr_meeting_task",id,"id,appointment_id")
        val appointment=RecruitmentDb.row(db,"hr_appointment",JobRules.positiveId(reference["appointmentId"]),"id,application_record_id")
        RecruitmentDb.row(db,"hr_application",JobRules.positiveId(appointment["applicationRecordId"]),"id",true)
        RecruitmentDb.row(db,"hr_appointment",JobRules.positiveId(reference["appointmentId"]),"id",true)
        return RecruitmentDb.row(db,"hr_meeting_task",id,cols,true)
    }
    private fun userid()=Solon.cfg().get("hr.meeting.userid")
    private fun bind(db:org.anyline.service.AnylineService<*>,task:Map<String,Any?>,meeting:Map<String,Any?>) {
        val external=meeting["meeting_id"]?.toString()?.takeIf{Regex("[0-9]{1,100}").matches(it)}?:JobRules.fail("腾讯会议响应缺少会议ID，须核查",502)
        val link=RecruitmentRules.meetingLink(meeting["join_url"]?.toString().orEmpty())
        val id=JobRules.positiveId(task["appointmentId"])
        val appointment=RecruitmentDb.row(db,"hr_appointment",id,"id,application_record_id,revision,state,mode,meeting_url,start_at,end_at",true)
        if(meeting["subject"]?.toString()?.contains(task["requestMarker"].toString())!=true)JobRules.fail("会议业务标识不匹配",409)
        val start=RecruitmentDb.instant(appointment["startAt"]).toEpochSecond(ZoneOffset.UTC).toString();val end=RecruitmentDb.instant(appointment["endAt"]).toEpochSecond(ZoneOffset.UTC).toString()
        if(meeting["start_time"].toString()!=start||meeting["end_time"].toString()!=end)JobRules.fail("会议时段不匹配，请核查",409)
        val active=appointment["state"]=="confirmed"&&appointment["revision"].toString()==task["appointmentRevision"].toString()&&appointment["meetingUrl"].toString() in setOf("null","")
        RecruitmentDb.update(db,"hr_meeting_task",JobRules.positiveId(task["id"]),mapOf("state" to if(active)"ready"else"cancelled","externalMeetingId" to external,"meetingUrl" to link,"leaseUntil" to null,"errorMessage" to null),RecruitmentDb.system)
        if(!active){enqueueCancel(db,id,appointment["revision"].toString().toInt(),external,RecruitmentDb.system);return}
        RecruitmentDb.update(db,"hr_appointment",id,mapOf("externalMeetingId" to external,"meetingUrl" to link,"meetingMode" to "auto","meetingState" to "auto_ready"),RecruitmentDb.system)
        val app=applications.owned(db,JobRules.positiveId(appointment["applicationRecordId"]),RecruitmentDb.system)
        RecruitmentDb.query(db,"select kind,participant_id from hr_appointment_participant where appointment_id=? and (kind<>'employee' or assignment_state='active') and kind in ('candidate','employee')",listOf(id)).forEach{schedules.notify(db,app,id,appointment["revision"].toString().toInt(),"meeting_ready",JobRules.positiveId(it["participantId"]),it["kind"].toString(),RecruitmentDb.now(),RecruitmentDb.system)}
    }
    fun reconcile(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","externalId"));val task=RecruitmentDb.row(RecruitmentDb.db(),"hr_meeting_task",JobRules.positiveId(input["id"]),cols)
        val appointment=schedules.row(JobRules.positiveId(task["appointmentId"]),actor);applications.managed(RecruitmentDb.db(),JobRules.positiveId(appointment["applicationRecordId"]),actor)
        if(task["state"]!="unknown"||task["operation"]!="create")JobRules.fail("仅未知创建结果可绑定已有会议",409)
        if(task["provider"]=="wecom"){
            val external=task["externalMeetingId"]?.toString()?:WecomMeetingRules.externalId(input["externalId"])
            if(input["externalId"]!=null&&input["externalId"].toString()!=external)JobRules.fail("请核对已记录的会议ID",409)
            val data=wecom.call("get_info",task+("externalMeetingId" to external),appointment)
            RecruitmentDb.tx{db->val current=lockedTask(db,JobRules.positiveId(task["id"]));if(current["state"]!="unknown")JobRules.fail("任务已变化",409);bindWecom(db,current+("externalMeetingId" to external),data)}
            return mapOf("ok" to true)
        }
        val external=RecruitmentRules.text(input,"externalId",100,true);if(!Regex("[0-9]{1,100}").matches(external))JobRules.fail("会议ID格式无效",400)
        val response=api("GET","/v1/meetings/$external?userid=${URLEncoder.encode(userid(),Charsets.UTF_8)}&instanceid=1")
        val meeting=(response["meeting_info_list"] as? List<*>)?.singleOrNull() as? Map<*,*>?:JobRules.fail("未查到唯一会议",409)
        RecruitmentDb.tx{db->val current=lockedTask(db,JobRules.positiveId(task["id"]));if(current["state"]!="unknown")JobRules.fail("任务已变化",409);bind(db,current,meeting.entries.associate{it.key.toString() to it.value})};return mapOf("ok" to true)
    }
    internal fun bindWecom(db:org.anyline.service.AnylineService<*>,task:Map<String,Any?>,meeting:Map<String,Any?>){
        val id=JobRules.positiveId(task["appointmentId"])
        val appointment=RecruitmentDb.row(db,"hr_appointment",id,"id,application_record_id,revision,state,mode,meeting_url,start_at,end_at",true)
        val link=WecomMeetingRules.verify(meeting,task,appointment)
        val active=appointment["state"]=="confirmed"&&appointment["revision"].toString()==task["appointmentRevision"].toString()&&appointment["meetingUrl"].toString() in setOf("null","")
        RecruitmentDb.update(db,"hr_meeting_task",JobRules.positiveId(task["id"]),mapOf("state" to if(active)"ready"else"cancelled","externalMeetingId" to task["externalMeetingId"],"meetingUrl" to link,"leaseUntil" to null,"errorMessage" to null,"sendState" to if(active)"awaiting_confirmation"else"cancelled"),RecruitmentDb.system)
        if(!active){enqueueCancel(db,id,appointment["revision"].toString().toInt(),task["externalMeetingId"].toString(),RecruitmentDb.system);return}
        RecruitmentDb.update(db,"hr_appointment",id,mapOf("externalMeetingId" to task["externalMeetingId"],"meetingUrl" to link,"meetingProvider" to "wecom","meetingMode" to "auto","meetingState" to "auto_ready"),RecruitmentDb.system)
        // Do not enqueue calendar or notifications here. HR must review and confirm the saved preview.
    }
    private fun processWecom(task:Map<String,Any?>,appointment:Map<String,Any?>){
        if(task["operation"]=="cancel"){wecom.call("cancel",task,appointment);finish(task,"ready",null);return}
        var current=task
        if(current["externalMeetingId"]==null){
            val window=WecomMeetingWindows.create(appointment)
            val application=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",JobRules.positiveId(appointment["applicationRecordId"]),"id,snapshot::text as snapshot")
            val content=MeetingContent.create(appointment,task,RecruitmentDb.jsonMap(application["snapshot"]))
            val context=RecruitmentDb.jsonMap(task["providerContext"])+mapOf("meetingWindow" to window.snapshot(appointment),"meetingContent" to content)
            RecruitmentDb.tx{db->
                val changed=RecruitmentDb.updateWhere(db,"hr_meeting_task",mapOf("providerContext" to RecruitmentDb.encode(context)),
                    "id=? and state='running' and external_meeting_id is null",listOf(JobRules.positiveId(task["id"])),RecruitmentDb.system)
                if(changed!=1L)JobRules.fail("会议任务已变化，请刷新核查",409)
            }
            current=task+("providerContext" to context)
            val result=wecom.call("create",current,appointment)
            val external=WecomMeetingRules.externalId(result["meetingid"])
            // Persist the create receipt before querying details. A failed GET must never repeat CREATE.
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_meeting_task",JobRules.positiveId(task["id"]),mapOf("externalMeetingId" to external),RecruitmentDb.system)}
            current=current+("externalMeetingId" to external)
        }
        val meeting=wecom.call("get_info",current,appointment)
        RecruitmentDb.tx{db->val locked=lockedTask(db,JobRules.positiveId(task["id"]));if(locked["state"] in setOf("running","unknown"))bindWecom(db,locked,meeting)}
    }
    fun runOnce(recoveryId:Long?=null){
        val receipt="provider='wecom' and operation='create' and external_meeting_id ~ '^[A-Za-z0-9_-]{1,200}$' and coalesce(provider_context->>'autoReconcileStopped','false')<>'true'"
        val due=if(recoveryId==null)"(state='pending' or state='running' or (state='unknown' and $receipt))"else"state in ('unknown','running') and $receipt and id=?"
        val providers=if(WecomEnvironment.enabled())"provider in ('wecom','tencent')"else"provider='tencent'"
        val filter="tenant_id=? and application_id=? and $providers and $due and (state='pending' or lease_until is null or lease_until<=?)"
        val values=RecruitmentDb.scope+(recoveryId?.let{listOf(it)}?:emptyList())+RecruitmentDb.now()
        val tasks=RecruitmentDb.tx{db->
            val rows=RecruitmentDb.query(db,"select $cols from hr_meeting_task where $filter order by found_time,id limit 10",values)
            rows.mapNotNull{candidate->
                val row=RecruitmentDb.query(db,"select $cols from hr_meeting_task where $filter and id=? for update skip locked",values+JobRules.positiveId(candidate["id"])).firstOrNull()?:return@mapNotNull null
                if(row["state"]=="unknown"&&!MeetingRecovery.eligible(row))return@mapNotNull null
                if(row["state"]=="running"){
                    val context=if(MeetingRecovery.hasReceipt(row))MeetingRecovery.failureContext(row)else RecruitmentDb.jsonMap(row["providerContext"])
                    val retry=MeetingRecovery.eligible(row+("providerContext" to context))
                    RecruitmentDb.update(db,"hr_meeting_task",JobRules.positiveId(row["id"]),mapOf("state" to "unknown","providerContext" to RecruitmentDb.encode(context),"leaseUntil" to if(retry)RecruitmentDb.now().plusSeconds(MeetingRecovery.delaySeconds(MeetingRecovery.failures(row)+1))else null,
                        "errorMessage" to if(retry)"已保存会议ID，系统将自动核查并绑定"else"外部操作结果尚未确认，请人工核查；不会重复创建"),RecruitmentDb.system)
                    null
                }else{
                    RecruitmentDb.update(db,"hr_meeting_task",JobRules.positiveId(row["id"]),mapOf("state" to "running","leaseUntil" to RecruitmentDb.now().plusMinutes(2),"attempts" to row["attempts"].toString().toInt()+1,"errorMessage" to if(MeetingRecovery.hasReceipt(row))"系统正在自动核查并绑定已有会议"else null),RecruitmentDb.system)
                    row
                }
            }
        }
        tasks.forEach{task->try{
            val appointment=RecruitmentDb.row(RecruitmentDb.db(),"hr_appointment",JobRules.positiveId(task["appointmentId"]),"id,application_record_id,round_no,state,revision,start_at,end_at,meeting_url")
            if(task["provider"]=="wecom"){
                if(task["operation"]=="create"&&(appointment["state"]!="confirmed"||appointment["revision"].toString()!=task["appointmentRevision"].toString()||(task["externalMeetingId"]==null&&MeetingDispatchRules.hasEnded(appointment)))){
                    task["externalMeetingId"]?.let{RecruitmentDb.tx{db->enqueueCancel(db,JobRules.positiveId(task["appointmentId"]),appointment["revision"].toString().toInt(),it.toString(),RecruitmentDb.system)}}
                    finish(task,"cancelled",if(MeetingDispatchRules.hasEnded(appointment))WecomMeetingWindows.HISTORICAL else "安排已变化，未继续生成会议");return@forEach
                }
                processWecom(task,appointment);return@forEach
            }
            if(task["operation"]=="create") {
                if(appointment["state"]!="confirmed"||appointment["revision"].toString()!=task["appointmentRevision"].toString()||MeetingDispatchRules.hasEnded(appointment)||!appointment["meetingUrl"].toString().let{it=="null"||it.isBlank()}){finish(task,"cancelled","安排已变化，未创建会议");return@forEach}
                val response=api("POST","/v1/meetings",mapOf("userid" to userid(),"instanceid" to 1,"subject" to "面试 ${task["requestMarker"]}","type" to 0,"start_time" to RecruitmentDb.instant(appointment["startAt"]).toEpochSecond(ZoneOffset.UTC).toString(),"end_time" to RecruitmentDb.instant(appointment["endAt"]).toEpochSecond(ZoneOffset.UTC).toString(),"settings" to mapOf("only_user_join_type" to 1,"auto_record_type" to "none")))
                val meeting=(response["meeting_info_list"] as? List<*>)?.singleOrNull() as? Map<*,*>?:JobRules.fail("创建响应未确认唯一会议，须核查",502)
                RecruitmentDb.tx{db->val current=lockedTask(db,JobRules.positiveId(task["id"]));if(current["state"] in setOf("running","unknown"))bind(db,current,meeting.entries.associate{it.key.toString() to it.value})}
            }else{api("POST","/v1/meetings/${task["externalMeetingId"]}/cancel",mapOf("userid" to userid(),"instanceid" to 1,"reason_code" to 1,"reason_detail" to "面试安排已取消或改期"));finish(task,"ready",null)}
        }catch(e:Exception){FailureLog.warn("meeting.execute.failed",e,"taskId" to task["id"],"appointmentId" to task["appointmentId"],"provider" to task["provider"],"operation" to task["operation"],"providerCode" to (e as? MeetingRejected)?.providerCode);val receipt=RecruitmentDb.row(RecruitmentDb.db(),"hr_meeting_task",JobRules.positiveId(task["id"]),cols)
            if(MeetingRecovery.hasReceipt(receipt)){
                val permanent=e is com.zz.platform.sd.core.exception.ZZException&&e.code in setOf(400,404,409)
                val context=MeetingRecovery.failureContext(receipt,permanent)
                val retry=MeetingRecovery.eligible(receipt+("providerContext" to context))
                val reason=if(e is MeetingRejected||e is com.zz.platform.sd.core.exception.ZZException)e.message else "会议详情暂未取得"
                finish(task,"unknown",(if(retry)"已保存会议ID，系统将自动核查并绑定"else"自动核查未完成，请人工处理")+(reason?.let{" · $it"}?:""),context,if(retry)RecruitmentDb.now().plusSeconds(MeetingRecovery.delaySeconds(MeetingRecovery.failures(receipt)+1))else null)
                return@forEach
            }
            val blocked=e is com.zz.platform.sd.core.exception.ZZException&&e.code==503;finish(task,if(blocked)"blocked"else if(e is Rejected||e is MeetingTimeUnavailable||(e is MeetingRejected&&RecruitmentDb.row(RecruitmentDb.db(),"hr_meeting_task",JobRules.positiveId(task["id"]),"id,external_meeting_id")["externalMeetingId"]==null))"failed"else"unknown",if(blocked)"会议应用、权限或管理员身份未就绪"else if(e is Rejected||e is MeetingRejected||e is MeetingTimeUnavailable)e.message else"外部操作结果尚未确认，请核查；不会自动重复创建")}}
    }
    private fun finish(task:Map<String,Any?>,state:String,message:String?,context:Map<String,Any?>?=null,retryAt:LocalDateTime?=null){RecruitmentDb.tx{db->val current=lockedTask(db,JobRules.positiveId(task["id"]));if(current["state"]=="running"){RecruitmentDb.update(db,"hr_meeting_task",JobRules.positiveId(task["id"]),mapOf("state" to state,"leaseUntil" to retryAt,"errorMessage" to message)+(context?.let{mapOf("providerContext" to RecruitmentDb.encode(it))}?:emptyMap()),RecruitmentDb.system);if(task["operation"]=="create")RecruitmentDb.updateWhere(db,"hr_appointment",mapOf("meetingState" to state),"id=? and revision=? and meeting_url is null",listOf(JobRules.positiveId(task["appointmentId"]),task["appointmentRevision"]),RecruitmentDb.system)}}}
    companion object {
        private val log=io.github.oshai.kotlinlogging.KotlinLogging.logger{}
        private val bodyDeadline=java.util.concurrent.Executors.newSingleThreadScheduledExecutor{r->Thread(r,"hr-meeting-body-deadline").apply{isDaemon=true}}
        fun enqueueCancel(db:org.anyline.service.AnylineService<*>,aid:Long,revision:Int,external:String,actor:RecruitmentDb.Actor){
            val source=RecruitmentDb.query(db,"select provider,provider_context::text as provider_context from hr_meeting_task where tenant_id=? and application_id=? and appointment_id=? and external_meeting_id=? and operation='create' order by found_time desc limit 1",RecruitmentDb.scope+listOf(aid,external)).firstOrNull()
            if(RecruitmentDb.query(db,"select id from hr_meeting_task where tenant_id=? and application_id=? and appointment_id=? and external_meeting_id=? and operation='cancel'",RecruitmentDb.scope+listOf(aid,external)).isEmpty())RecruitmentDb.insert(db,"hr_meeting_task",mapOf("appointmentId" to aid,"appointmentRevision" to revision,"operation" to "cancel","provider" to (source?.get("provider")?:"tencent"),"providerContext" to RecruitmentDb.encode(RecruitmentDb.jsonMap(source?.get("providerContext"))),"externalMeetingId" to external,"state" to "pending","requestMarker" to "cancel-$aid-$revision"),actor)
        }
    }
}
