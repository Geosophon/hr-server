package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID

/** Room policy is decided by the business backend; RTC events never publish hiring decisions. */
@Component
class RtcMeetingService(private val schedules:SchedulingService,private val applications:ApplicationService,private val privacy:PrivacyService,private val gateway:LiveKitGateway,private val auth:CandidateAuth,private val assets:AssetService,private val meetings:TencentMeetings) {
    companion object {
        const val SESSION="id,appointment_id,generation,room_name,state,revision,host_id,policy_id,policy_snapshot::text as policy_snapshot,started_at,ended_at,cleanup_state,transcription_state,expires_at"
        const val PERSON="id,session_id,participant_kind,participant_id,identity,state,device_hash,device_generation,accepted_policy_id,notes,last_seen_at"
        fun cancel(db:AnylineService<*>,appointment:Long) {
            RecruitmentDb.updateWhere(db,"hr_rtc_session",mapOf("state" to "ending","cleanupState" to "pending","endedAt" to RecruitmentDb.now()),"appointment_id=? and state in ('prepared','open','active')",listOf(appointment),RecruitmentDb.system,true)
        }
    }
    private fun hash(value:String)=MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString(""){"%02x".format(it)}
    private fun configured() { gateway.required();if(!Solon.cfg().getBool("hr.recruitment.enabled",false))JobRules.fail("招聘流程维护中",503) }
    private fun assigned(db:AnylineService<*>,a:Map<String,Any?>,actor:RecruitmentDb.Actor):Boolean=RecruitmentDb.query(db,"select p.id from hr_appointment_participant p join hr_interviewer i on i.employee_id=p.participant_id and i.tenant_id=p.tenant_id and i.application_id=p.application_id where p.tenant_id=? and p.application_id=? and p.appointment_id=? and p.kind='employee' and p.assignment_state='active' and p.participant_id=?",RecruitmentDb.scope+listOf(JobRules.positiveId(a["id"]),actor.id)).isNotEmpty()
    private fun access(db:AnylineService<*>,s:Map<String,Any?>,actor:RecruitmentDb.Actor,host:Boolean=false):Map<String,Any?> {
        if(RecruitmentDb.instant(s["expiresAt"])<RecruitmentDb.now())JobRules.fail("本场记录已过保留期",410)
        val a=schedules.row(JobRules.positiveId(s["appointmentId"]),actor,db)
        if(actor.type=="candidate") {
            if(a["candidateId"].toString()!=actor.id.toString()||host)JobRules.fail("无权访问本场面试",403)
        }else {
            if(!HrAccess.member(actor))JobRules.fail("员工账号已失效",403)
            val transferred=RecruitmentDb.query(db,"select id from hr_appointment_participant where tenant_id=? and application_id=? and appointment_id=? and kind='employee' and participant_id=? and assignment_state='transferred'",RecruitmentDb.scope+listOf(JobRules.positiveId(a["id"]),actor.id)).isNotEmpty()
            if(transferred)JobRules.fail("面试已转交，参会权限已退出",403)
            val owner=s["hostId"].toString()==actor.id.toString()
            if(!owner&&!assigned(db,a,actor))JobRules.fail("仅本场分配面试官或获授权主持人可参会",403)
            if(host && !owner&&!assigned(db,a,actor))JobRules.fail("无主持权限",403)
        }
        return a
    }
    private fun session(db:AnylineService<*>,appointment:Long,actor:RecruitmentDb.Actor,lock:Boolean=false):Map<String,Any?> {
        schedules.row(appointment,actor,db,lock)
        val s=RecruitmentDb.query(db,"select $SESSION from hr_rtc_session where tenant_id=? and application_id=? and appointment_id=? order by found_time desc,id desc limit 1"+if(lock)" for update"else"",RecruitmentDb.scope+appointment).firstOrNull()?:JobRules.fail("尚未准备系统视频面试",409)
        access(db,s,actor);return s
    }
    private fun person(db:AnylineService<*>,s:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val params=RecruitmentDb.scope+listOf(JobRules.positiveId(s["id"]),actor.type,actor.id)
        val old=RecruitmentDb.query(db,"select $PERSON from hr_rtc_participant where tenant_id=? and application_id=? and session_id=? and participant_kind=? and participant_id=? for update",params).firstOrNull()
        if(old!=null)return old
        val id=RecruitmentDb.insert(db,"hr_rtc_participant",mapOf("sessionId" to JobRules.positiveId(s["id"]),"participantKind" to actor.type,"participantId" to actor.id,"identity" to UUID.randomUUID().toString(),"state" to if(actor.type=="candidate")"waiting"else"admitted"),actor)
        return RecruitmentDb.row(db,"hr_rtc_participant",id,PERSON)
    }
    private fun publicSession(db:AnylineService<*>,s:Map<String,Any?>,a:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val p=RecruitmentDb.query(db,"select $PERSON from hr_rtc_participant where tenant_id=? and application_id=? and session_id=? and participant_kind=? and participant_id=?",RecruitmentDb.scope+listOf(JobRules.positiveId(s["id"]),actor.type,actor.id)).firstOrNull()
        val common=mapOf("id" to s["id"],"appointmentId" to a["id"],"revision" to s["revision"],"appointmentRevision" to a["revision"],"state" to s["state"],"startAt" to a["startAt"],"endAt" to a["endAt"],"participantState" to p?.get("state"),"deviceGeneration" to p?.get("deviceGeneration"),"policy" to RecruitmentDb.jsonMap(s["policySnapshot"]),"policyId" to s["policyId"],"accepted" to (p?.get("acceptedPolicyId")==s["policyId"]),"cameraDefault" to false,"recording" to false,"transcriptionState" to s["transcriptionState"],"captureCount" to RecruitmentDb.query(db,"select count(*) as n from hr_rtc_capture_task where session_id=? and state='saved'",listOf(JobRules.positiveId(s["id"]))).first()["n"])
        if(actor.type=="candidate")return common
        return common+mapOf("participants" to RecruitmentDb.query(db,"select p.id,p.identity,p.participant_kind,p.state,p.last_seen_at,exists(select 1 from hr_rtc_presence r where r.participant_id=p.id and r.left_at is null) as online,case when p.participant_kind='candidate' then '应聘者' else '面试官' end as label from hr_rtc_participant p where p.tenant_id=? and p.application_id=? and p.session_id=? order by p.found_time",RecruitmentDb.scope+JobRules.positiveId(s["id"])),"canHost" to true,"myNotes" to p?.get("notes"))
    }
    fun prepare(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("appointmentId"));configured()
        return RecruitmentDb.tx{db->val s=session(db,JobRules.positiveId(input["appointmentId"]),actor);val a=access(db,s,actor);publicSession(db,s,a,actor)}
    }
    fun wait(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("appointmentId","policyId","accepted"));configured()
        return RecruitmentDb.tx{db->val s=session(db,JobRules.positiveId(input["appointmentId"]),actor,true);val a=access(db,s,actor);RtcRules.session(s);RtcRules.readyAppointment(a)
            if(actor.type!="candidate"||input["accepted"]!=true||input["policyId"].toString()!=s["policyId"].toString())JobRules.fail("请阅读并同意本场采集与转写说明",400)
            val p=person(db,s,actor);if(p["state"]=="removed")JobRules.fail("本场准入已撤销，请联系招聘人员",403)
            RecruitmentDb.update(db,"hr_rtc_participant",JobRules.positiveId(p["id"]),mapOf("acceptedPolicyId" to JobRules.positiveId(s["policyId"]),"lastSeenAt" to RecruitmentDb.now()),actor)
            if(RecruitmentDb.query(db,"select id from hr_consent where rtc_session_id=? and candidate_id=? and policy_id=? and accepted=true",listOf(JobRules.positiveId(s["id"]),actor.id,JobRules.positiveId(s["policyId"]))).isEmpty())RecruitmentDb.insert(db,"hr_consent",mapOf("candidateId" to actor.id,"policyId" to JobRules.positiveId(s["policyId"]),"rtcSessionId" to JobRules.positiveId(s["id"]),"purpose" to "rtc_capture","accepted" to true),actor)
            publicSession(db,s,a,actor)}
    }
    fun create(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("appointmentId","expectedRevision","replace","previousProvider"));configured()
        val notice=privacy.current("rtc_capture")?:JobRules.fail("请先发布系统视频面试采集与转写告知",503)
        if(notice["developmentOnly"]==true && Solon.cfg().get("solon.env")=="prod")JobRules.fail("正式环境不能使用演示告知",503)
        gateway.url();gateway.entry("candidate",1);gateway.entry("employee",1);gateway.entry("mobile",1)
        return RecruitmentDb.tx{db->
            var a=schedules.row(JobRules.positiveId(input["appointmentId"]),actor,db,true);applications.managed(db,JobRules.positiveId(a["applicationRecordId"]),actor);RecruitmentRules.checkRevision(a,input)
            if(a["mode"]!="human"||a["state"]!="confirmed"||gateway.enforceScheduleWindow()&&MeetingDispatchRules.hasEnded(a))JobRules.fail("请选择尚未结束的已确认人工面试",409)
            val aid=JobRules.positiveId(a["id"])
            val retry=RecruitmentDb.query(db,"select id from hr_meeting_task where appointment_id=? and appointment_revision=? and operation='create' and provider='livekit' and state='blocked'",listOf(aid,a["revision"])).firstOrNull()
            if(retry!=null&&a["meetingUrl"]==null){RecruitmentDb.update(db,"hr_meeting_task",JobRules.positiveId(retry["id"]),mapOf("state" to "pending","errorMessage" to null),actor);RecruitmentDb.update(db,"hr_appointment",aid,mapOf("meetingState" to "pending"),actor);return@tx mapOf("id" to retry["id"],"state" to "pending")}
            if(MeetingArrangements.offline(a)||a["meetingUrl"]!=null || a["meetingState"] in setOf("pending","running","unknown")) {
                if(input["replace"]!=true || input["previousProvider"].toString()!=a["meetingProvider"].toString())JobRules.fail("已有会议，请明确确认切换及旧会议清理",409)
                if(RecruitmentDb.query(db,"select id from hr_rtc_session where appointment_id=? and state='active'",listOf(aid)).isNotEmpty())JobRules.fail("正在面试，请先结束当前会议",409)
                if(RecruitmentDb.query(db,"select id from hr_meeting_task where appointment_id=? and operation='create' and state in ('running','unknown')",listOf(aid)).isNotEmpty())JobRules.fail("旧会议结果未知，请先核查",409)
                RescheduleCleanup.cancelMeetings(db,a,actor)
                RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled"),"appointment_id=? and state in ('pending','blocked','retry_wait')",listOf(aid),actor)
                val revision=a["revision"].toString().toInt()+1
                RecruitmentDb.update(db,"hr_appointment",aid,mapOf("revision" to revision,"meetingUrl" to null,"externalMeetingId" to null),actor)
                a=a+mapOf("revision" to revision)
            }
            if(RecruitmentDb.query(db,"select id from hr_meeting_task where appointment_id=? and appointment_revision=? and operation='create'",listOf(aid,a["revision"])).isNotEmpty())JobRules.fail("本版本已有会议任务，请核查或显式切换",409)
            val generation=UUID.randomUUID().toString();val room="hr-$generation";val link=gateway.entry("candidate",aid)
            val policy=notice.filterKeys{it in setOf("title","content","supportContact","retentionDays","versionNo")}
            val sid=RecruitmentDb.insert(db,"hr_rtc_session",mapOf("appointmentId" to aid,"generation" to generation,"roomName" to room,"state" to "prepared","transcriptionState" to if(Solon.cfg().getBool("hr.rtcTranscription.enabled",false))"waiting"else"disabled","hostId" to actor.id,"policyId" to JobRules.positiveId(notice["id"]),"policySnapshot" to RecruitmentDb.encode(policy),"expiresAt" to RecruitmentDb.instant(a["endAt"]).plusDays(JobRules.integer(notice["retentionDays"],"保留天数",1,3650).toLong())),actor)
            val task=RecruitmentDb.insert(db,"hr_meeting_task",mapOf("appointmentId" to aid,"appointmentRevision" to a["revision"],"operation" to "create","provider" to "livekit","providerContext" to RecruitmentDb.encode(mapOf("rtcSessionId" to sid.toString(),"roomName" to room,"serviceUrl" to gateway.url())),"requestMarker" to "RTC-$generation","state" to "pending","sendState" to "awaiting_confirmation"),actor)
            RecruitmentDb.update(db,"hr_appointment",aid,mapOf("meetingProvider" to "livekit","meetingMode" to "auto","meetingState" to "pending","meetingUrl" to null,"meetingInvitation" to null,"meetingAddress" to null,"externalMeetingId" to null),actor)
                if(MeetingArrangements.offline(a)){
                    val people=RecruitmentDb.query(db,"select kind,participant_id from hr_appointment_participant where appointment_id=? and (kind<>'employee' or assignment_state='active')",listOf(aid))
                    val start=RecruitmentDb.instant(a["startAt"])
                    val revision=a["revision"].toString().toInt()
                    for(minutes in listOf(1440L,60L,10L)){val due=start.minusMinutes(minutes);if(due>RecruitmentDb.now())people.forEach{schedules.notify(db,applications.owned(db,JobRules.positiveId(a["applicationRecordId"]),actor),aid,revision,"reminder_$minutes",JobRules.positiveId(it["participantId"]),it["kind"].toString(),due,actor)}}
                }
            audit(db,sid,"create",actor)
            mapOf("id" to task.toString(),"sessionId" to sid.toString(),"state" to "pending","appointmentRevision" to a["revision"],"entry" to link)
        }
    }
    fun switchExternal(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("appointmentId","expectedRevision","provider","meetingUrl","verified"));val provider=input["provider"].toString()
        if(provider !in setOf("wecom","manual")||input["verified"]!=true)JobRules.fail("请确认目标渠道与旧会议清理",400)
        if(provider=="manual")RecruitmentRules.meetingInvitationLink(RecruitmentRules.text(input,"meetingUrl",10000,true))
        val revised=RecruitmentDb.tx{db->val a=schedules.row(JobRules.positiveId(input["appointmentId"]),actor,db,true);applications.managed(db,JobRules.positiveId(a["applicationRecordId"]),actor);RecruitmentRules.checkRevision(a,input)
            if(a["meetingProvider"]!="livekit")JobRules.fail("请使用原渠道现有操作",409)
            if(RecruitmentDb.query(db,"select id from hr_meeting_task where appointment_id=? and operation='create' and provider='livekit' and state in ('running','unknown')",listOf(JobRules.positiveId(a["id"]))).isNotEmpty())JobRules.fail("房间准备结果尚未确认，请稍后核查再切换",409)
            if(RecruitmentDb.query(db,"select id from hr_rtc_session where appointment_id=? and state='active'",listOf(JobRules.positiveId(a["id"]))).isNotEmpty())JobRules.fail("请先结束当前会议",409)
            RescheduleCleanup.cancelMeetings(db,a,actor)
            RecruitmentDb.updateWhere(db,"hr_meeting_task",mapOf("state" to "cancelled"),"appointment_id=? and operation='create' and provider='livekit' and state in ('pending','blocked','failed','ready')",listOf(JobRules.positiveId(a["id"])),actor)
            val rev=a["revision"].toString().toInt()+1
            RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled"),"appointment_id=? and state in ('pending','blocked','retry_wait')",listOf(JobRules.positiveId(a["id"])),actor)
            RecruitmentDb.update(db,"hr_appointment",JobRules.positiveId(a["id"]),mapOf("revision" to rev,"meetingUrl" to null,"meetingInvitation" to null,"meetingProvider" to null,"meetingState" to "unprepared","externalMeetingId" to null),actor);rev}
        val params=mapOf("id" to input["appointmentId"],"expectedRevision" to revised)
        return if(provider=="wecom")meetings.request(params,actor) else {schedules.meeting(params+mapOf("meetingUrl" to input["meetingUrl"],"verified" to true),actor);mapOf("state" to "manual_ready")}
    }
    fun join(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("appointmentId","deviceId","takeover"));configured()
        val device=RecruitmentRules.text(input,"deviceId",100,true);if(device.length<16)JobRules.fail("设备标识无效",400)
        val result=RecruitmentDb.tx{db->val s=session(db,JobRules.positiveId(input["appointmentId"]),actor,true);val a=access(db,s,actor);RtcRules.session(s);RtcRules.readyAppointment(a);RtcRules.joinWindow(RecruitmentDb.instant(a["startAt"]),RecruitmentDb.instant(a["endAt"]),RecruitmentDb.now(),gateway.enforceScheduleWindow())
            if(!Solon.cfg().getBool("hr.livekit.join-enabled",true))JobRules.fail("系统视频入会暂时暂停",503)
            val p=person(db,s,actor);if(p["state"]!="admitted")JobRules.fail("请等待面试官允许入场",403)
            if(actor.type=="candidate"&&p["acceptedPolicyId"].toString()!=s["policyId"].toString())JobRules.fail("请先确认本场告知",403)
            val different=p["deviceHash"]!=null&&p["deviceHash"]!=hash(device)
            if(different&&input["takeover"]!=true)JobRules.fail("本场已在另一设备打开，请确认接管",409)
            val generation=p["deviceGeneration"].toString().toInt()+if(different||p["deviceHash"]==null)1 else 0
            val identity=if(different)UUID.randomUUID().toString()else p["identity"].toString()
            RecruitmentDb.update(db,"hr_rtc_participant",JobRules.positiveId(p["id"]),mapOf("identity" to identity,"deviceHash" to hash(device),"deviceGeneration" to generation,"lastSeenAt" to RecruitmentDb.now()),actor)
            if(s["startedAt"]==null && actor.type=="candidate"){val now=RecruitmentDb.now();RecruitmentDb.update(db,"hr_rtc_session",JobRules.positiveId(s["id"]),mapOf("startedAt" to now,"state" to "active"),actor)
                if(Solon.cfg().getBool("hr.rtcTranscription.enabled",false))RecruitmentDb.insert(db,"hr_rtc_transcription_job",mapOf("sessionId" to JobRules.positiveId(s["id"]),"state" to "pending"),RecruitmentDb.system)}
            audit(db,JobRules.positiveId(s["id"]),if(different)"takeover"else"join",actor)
            mapOf("room" to s["roomName"],"identity" to identity,"oldIdentity" to if(different)p["identity"]else null,"sessionId" to s["id"],"deviceGeneration" to generation)
        }
        if(result["oldIdentity"]!=null)gateway.remove(result["room"].toString(),result["oldIdentity"].toString())
        gateway.ensure(result["room"].toString())
        // Revalidate after network I/O; cancellation/takeover during room creation must not mint a token.
        return RecruitmentDb.tx{db->val s=session(db,JobRules.positiveId(input["appointmentId"]),actor,true);val a=access(db,s,actor);RtcRules.session(s);RtcRules.readyAppointment(a);val p=person(db,s,actor)
            if(p["identity"]!=result["identity"]||p["state"]!="admitted")JobRules.fail("入会授权已变化",409)
            mapOf("url" to gateway.clientUrl(),"token" to gateway.token(result["room"].toString(),result["identity"].toString()),"identity" to result["identity"],"sessionId" to result["sessionId"],"deviceGeneration" to result["deviceGeneration"],"cameraDefault" to false)}
    }
    fun control(action:String,input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("appointmentId","participantId","expectedRevision"))
        val changed=RecruitmentDb.tx{db->val s=session(db,JobRules.positiveId(input["appointmentId"]),actor,true);access(db,s,actor,true);RtcRules.session(s);RtcRules.revision(s,input)
            val sid=JobRules.positiveId(s["id"])
            var identity:String?=null
            when(action){
                "admit","remove"->{val p=RecruitmentDb.row(db,"hr_rtc_participant",JobRules.positiveId(input["participantId"]),PERSON,true);if(p["sessionId"].toString()!=sid.toString()||p["participantKind"]!="candidate")JobRules.fail("参与者无效",400)
                    if(action=="admit" && p["acceptedPolicyId"].toString()!=s["policyId"].toString())JobRules.fail("候选人尚未确认告知",409)
                    RecruitmentDb.update(db,"hr_rtc_participant",JobRules.positiveId(p["id"]),mapOf("state" to if(action=="admit")"admitted"else"removed"),actor);if(action=="remove")identity=p["identity"].toString()}
                "end"->RecruitmentDb.update(db,"hr_rtc_session",sid,mapOf("state" to "ending","endedAt" to RecruitmentDb.now(),"cleanupState" to "pending"),actor)
                else->JobRules.fail("会议操作无效",400)
            }
            RecruitmentDb.update(db,"hr_rtc_session",sid,mapOf("revision" to s["revision"].toString().toInt()+1),actor);audit(db,sid,action,actor)
            mapOf("room" to s["roomName"],"identity" to identity)
        }
        if(changed["identity"]!=null)gateway.remove(changed["room"].toString(),changed["identity"].toString())
        return mapOf("ok" to true)
    }
    fun leave(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("appointmentId","deviceId"))
        val p=RecruitmentDb.tx{db->val s=session(db,JobRules.positiveId(input["appointmentId"]),actor,true);val p=person(db,s,actor)
            if(p["deviceHash"]!=hash(RecruitmentRules.text(input,"deviceId",100,true)))JobRules.fail("设备会话已变化",409)
            audit(db,JobRules.positiveId(s["id"]),"leave",actor);s["roomName"].toString() to p["identity"].toString()}
        gateway.remove(p.first,p.second);return mapOf("ok" to true)
    }
    fun transcripts(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("appointmentId","afterCursor"));val db=RecruitmentDb.db();val s=session(db,JobRules.positiveId(input["appointmentId"]),actor)
        if(actor.type!="employee")JobRules.fail("无权读取内部转写",403)
        val cursor=input["afterCursor"]?.toString()?.toLongOrNull()?:0
        if(cursor<0)JobRules.fail("文字游标无效",400)
        val rows=RecruitmentDb.query(db,"select t.id,t.participant_identity,t.segment_key,t.revision,t.start_ms,t.end_ms,t.content,t.is_final,t.cursor_no,t.speaker_kind as speaker,true as time_estimated,(select r.content from hr_rtc_transcript_revision r where r.segment_id=t.id and r.source_revision=t.revision order by r.found_time desc,r.id desc limit 1) as corrected_content from hr_rtc_transcript_segment t left join hr_rtc_participant p on p.session_id=t.session_id and p.identity=t.participant_identity where t.tenant_id=? and t.application_id=? and t.session_id=? and t.cursor_no>? order by t.cursor_no limit 200",RecruitmentDb.scope+listOf(JobRules.positiveId(s["id"]),cursor))
        return mapOf("rows" to rows,"cursor" to (rows.lastOrNull()?.get("cursorNo")?:cursor.toString()),"state" to s["transcriptionState"],"gaps" to RecruitmentDb.query(db,"select id,payload::text as payload from hr_rtc_event where session_id=? and kind='gap' order by found_time desc,id desc limit 200",listOf(JobRules.positiveId(s["id"]))).map{RecruitmentDb.jsonMap(it["payload"])+mapOf("id" to it["id"])})
    }
    fun revise(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("appointmentId","segmentId","sourceRevision","content","reason"));if(actor.type!="employee")JobRules.fail("无权修订转写",403)
        return RecruitmentDb.tx{db->val s=session(db,JobRules.positiveId(input["appointmentId"]),actor,true);val row=RecruitmentDb.row(db,"hr_rtc_transcript_segment",JobRules.positiveId(input["segmentId"]),"id,session_id,revision,is_final",true)
            if(row["sessionId"].toString()!=s["id"].toString()||row["revision"].toString()!=input["sourceRevision"].toString()||row["isFinal"]!=true)JobRules.fail("文字版本已变化或尚未定稿",409)
            val id=RecruitmentDb.insert(db,"hr_rtc_transcript_revision",mapOf("sessionId" to JobRules.positiveId(s["id"]),"segmentId" to JobRules.positiveId(row["id"]),"sourceRevision" to row["revision"],"content" to RecruitmentRules.text(input,"content",8000,true),"reason" to RecruitmentRules.text(input,"reason",1000,true)),actor)
            RecruitmentDb.update(db,"hr_rtc_transcript_segment",JobRules.positiveId(row["id"]),mapOf("cursorNo" to RecruitmentDb.id()),actor);mapOf("id" to id.toString())}
    }
    fun photos(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("appointmentId"));if(actor.type!="employee")JobRules.fail("无权读取照片",403)
        val s=session(RecruitmentDb.db(),JobRules.positiveId(input["appointmentId"]),actor)
        return RecruitmentDb.query("select id,file_name,found_time from hr_asset where tenant_id=? and application_id=? and rtc_session_id=? and kind='rtc_photo' and status='validated' order by found_time",RecruitmentDb.scope+JobRules.positiveId(s["id"]))
    }
    fun photoTicket(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("appointmentId","assetId"));if(actor.type!="employee")JobRules.fail("无权读取照片",403)
        val s=session(RecruitmentDb.db(),JobRules.positiveId(input["appointmentId"]),actor)
        val asset=RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(input["assetId"]),"id,rtc_session_id")
        if(asset["rtcSessionId"].toString()!=s["id"].toString())JobRules.fail("照片不属于本场",403)
        return assets.downloadTicket(JobRules.positiveId(asset["id"]),actor)
    }
    fun captureTasks(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("appointmentId","deviceId"));configured()
        return RecruitmentDb.tx{db->val s=session(db,JobRules.positiveId(input["appointmentId"]),actor,true);val a=access(db,s,actor);RtcRules.readyAppointment(a)
            if(actor.type!="candidate")JobRules.fail("采集入口无效",403)
            val p=person(db,s,actor);if(p["state"]!="admitted"||p["acceptedPolicyId"].toString()!=s["policyId"].toString()||p["deviceHash"]!=hash(RecruitmentRules.text(input,"deviceId",100,true)))JobRules.fail("采集授权已变化",403)
            if(s["state"]!="active"||!Solon.cfg().getBool("hr.livekit.capture-enabled",true))return@tx emptyList<Map<String,Any?>>()
            val sid=JobRules.positiveId(s["id"]);val count=RecruitmentDb.query(db,"select count(*) as n from hr_rtc_capture_task where session_id=?",listOf(sid)).first()["n"].toString().toInt()
            if(count<3){val recent=RecruitmentDb.query(db,"select id,due_at,expires_at from hr_rtc_capture_task where session_id=? order by sequence_no desc limit 1",listOf(sid)).firstOrNull()
                if(recent==null||RecruitmentDb.instant(recent["expiresAt"])<RecruitmentDb.now()){
                    val due=RecruitmentDb.now().plusSeconds(java.security.SecureRandom().nextInt(120).toLong()+30)
                    RecruitmentDb.insert(db,"hr_rtc_capture_task",mapOf("sessionId" to sid,"sequenceNo" to count+1,"dueAt" to due,"expiresAt" to due.plusSeconds(45),"state" to "pending","deviceGeneration" to p["deviceGeneration"]),actor)}}
            RecruitmentDb.query(db,"select id from hr_rtc_capture_task where session_id=? and state='pending' and due_at<=? and expires_at>?",listOf(sid,RecruitmentDb.now(),RecruitmentDb.now()))}
    }
    fun prepareCapture(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("appointmentId","taskId","deviceId","fileName","size"));configured()
        return RecruitmentDb.tx{db->val s=session(db,JobRules.positiveId(input["appointmentId"]),actor,true);val a=access(db,s,actor);RtcRules.readyAppointment(a);val p=person(db,s,actor)
            if(actor.type!="candidate"||p["deviceHash"]!=hash(RecruitmentRules.text(input,"deviceId",100,true))||p["state"]!="admitted"||p["acceptedPolicyId"].toString()!=s["policyId"].toString()||!Solon.cfg().getBool("hr.livekit.capture-enabled",true))JobRules.fail("采集授权已变化",403)
            val task=RecruitmentDb.row(db,"hr_rtc_capture_task",JobRules.positiveId(input["taskId"]),"id,session_id,state,expires_at,due_at,device_generation",true)
            if(task["sessionId"].toString()!=s["id"].toString()||task["state"]!="pending"||RecruitmentDb.instant(task["dueAt"])>RecruitmentDb.now()||RecruitmentDb.instant(task["expiresAt"])<RecruitmentDb.now()||task["deviceGeneration"]!=p["deviceGeneration"])JobRules.fail("截图任务已失效",409)
            RtcRules.captureAllowed(actor.id,a["candidateId"],s["state"],RecruitmentDb.query(db,"select count(*) as n from hr_rtc_capture_task where session_id=? and state='saved'",listOf(JobRules.positiveId(s["id"]))).first()["n"].toString().toInt(),3)
            val size=JobRules.integer(input["size"],"图片大小",1,2*1024*1024);val name=RecruitmentRules.filename(RecruitmentRules.text(input,"fileName",100,true));if(!name.endsWith(".jpg"))JobRules.fail("截图须为JPEG图片",400)
            val token=auth.secret();RecruitmentDb.insert(db,"hr_asset_ticket",mapOf("candidateId" to actor.id,"tokenHash" to auth.hash(token),"kind" to "upload","metadata" to RecruitmentDb.encode(mapOf("fileName" to name,"size" to size,"purpose" to "rtc_photo","sourceSessionId" to CandidateHolder.get().sessionId,"rtcSessionId" to s["id"],"captureTaskId" to task["id"],"deviceGeneration" to p["deviceGeneration"],"uploadContext" to mapOf("rtcSessionId" to s["id"]))),"expiresAt" to RecruitmentDb.instant(task["expiresAt"])),actor)
            mapOf("ticket" to token,"path" to "/candidate-assets/upload")}
    }
    fun saveNotes(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("appointmentId","content"));if(actor.type!="employee")JobRules.fail("无权保存内部笔记",403)
        return RecruitmentDb.tx{db->val s=session(db,JobRules.positiveId(input["appointmentId"]),actor,true);val p=person(db,s,actor);RecruitmentDb.update(db,"hr_rtc_participant",JobRules.positiveId(p["id"]),mapOf("notes" to RecruitmentRules.text(input,"content",10000)),actor);mapOf("ok" to true)}
    }
    fun search(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("page","pageSize","provider","state","query","from","to","sendState","notificationState","sortBy","sortOrder"));HrAccess.requireEmployee(actor)
        val page=JobRules.integer(input["page"]?:1,"页码",1,100000);val size=JobRules.integer(input["pageSize"]?:20,"每页条数",1,100);val q=RecruitmentRules.text(input,"query",100)
        val provider=RecruitmentRules.text(input,"provider",20);if(provider !in setOf("","livekit","wecom","tencent","manual"))JobRules.fail("渠道无效",400)
        val state=RecruitmentRules.text(input,"state",24);if(state !in setOf("","prepared","active","ending","ended","cancelled"))JobRules.fail("状态无效",400)
        val send=RecruitmentRules.text(input,"sendState",32);if(send !in setOf("","awaiting_confirmation","submitted","cancelled"))JobRules.fail("发送状态无效",400)
        val notification=RecruitmentRules.text(input,"notificationState",32);if(notification !in setOf("","pending","running","blocked","failed","retry_wait","unknown","accepted","succeeded","cancelled"))JobRules.fail("通知状态无效",400)
        val fromAt=input["from"]?.toString()?.takeIf{it.isNotBlank()}?.let{RecruitmentDb.instant(it)}
        val toAt=input["to"]?.toString()?.takeIf{it.isNotBlank()}?.let{RecruitmentDb.instant(it)}
        if(fromAt!=null&&toAt!=null&&fromAt>=toAt)JobRules.fail("日期范围无效",400)
        val sort=mapOf("startAt" to "a.start_at","endAt" to "a.end_at","candidateName" to "r.snapshot->'profile'->>'name'")[input["sortBy"]?:"startAt"]?:JobRules.fail("排序字段无效",400)
        val order=when(input["sortOrder"]?:"desc"){"asc"->"asc";"desc"->"desc";else->JobRules.fail("排序方向无效",400)}
        val where="a.tenant_id=? and a.application_id=? and a.mode='human' and (?='' or coalesce(a.meeting_provider,'manual')=?) and (?='' or s.state=?) and (?='' or m.send_state=?) and (?='' or n.state=?) and (?='' or r.snapshot->'profile'->>'name' ilike ? or r.snapshot->'job'->>'title' ilike ?)"+(if(fromAt!=null)" and a.start_at>=?"else "")+(if(toAt!=null)" and a.start_at<?"else "")
        val args=RecruitmentDb.scope+listOf(provider,provider,state,state,send,send,notification,notification,q,"%$q%","%$q%")+listOfNotNull(fromAt,toAt)
        val from="from hr_appointment a join hr_application r on r.id=a.application_record_id left join lateral (select id,state,transcription_state,expires_at from hr_rtc_session where appointment_id=a.id order by found_time desc,id desc limit 1) s on true left join lateral (select send_state from hr_meeting_task where appointment_id=a.id and operation='create' order by found_time desc,id desc limit 1) m on true left join lateral (select state from hr_notification_task where appointment_id=a.id order by found_time desc,id desc limit 1) n on true where $where"
        return mapOf("rows" to RecruitmentDb.query("select a.id,a.revision,a.start_at,a.end_at,a.state as appointment_state,a.meeting_provider,a.meeting_state,s.state as rtc_state,s.transcription_state,m.send_state,n.state as notification_state,r.snapshot->'profile'->>'name' as candidate_name,r.snapshot->'job'->>'title' as job_title,case when s.id is null then null else (select count(*) from hr_rtc_presence p where p.session_id=s.id and p.left_at is null) end as online_count,case when s.id is null then null else (select count(*) from hr_rtc_capture_task c where c.session_id=s.id and c.state='saved') end as capture_count $from order by $sort $order,a.id desc limit ? offset ?",args+listOf(size,(page-1)*size)),"total" to RecruitmentDb.query("select count(*) as n $from",args).first()["n"])
    }

    private fun audit(db:AnylineService<*>,id:Long,operation:String,actor:RecruitmentDb.Actor) {RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "rtc_session","entityId" to id,"operation" to operation,"reason" to "","metadata" to "{}"),actor)}
}
