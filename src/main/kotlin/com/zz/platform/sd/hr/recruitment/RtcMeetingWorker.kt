package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.logging.FailureLog
import org.noear.solon.Solon
import org.noear.solon.annotation.Component

@Component
class RtcMeetingWorker(private val gateway:LiveKitGateway,private val assets:AssetService) {
    fun runOnce() {
        if(!gateway.ready())return
        RecruitmentDb.tx{db->
            RecruitmentDb.query(db,"select s.id,s.appointment_id from hr_rtc_session s join hr_appointment a on a.id=s.appointment_id where s.tenant_id=? and s.application_id=? and s.state in ('prepared','open','active') and (a.state<>'confirmed' or (? and a.end_at<?))",RecruitmentDb.scope+listOf(gateway.enforceScheduleWindow(),RecruitmentDb.now().minusMinutes(30))).forEach{RtcMeetingService.cancel(db,JobRules.positiveId(it["appointmentId"]))}
        }
        val tasks=RecruitmentDb.tx{db->val rows=RecruitmentDb.query(db,"select ${MeetingDispatch.COLUMNS},lease_until from hr_meeting_task where tenant_id=? and application_id=? and provider='livekit' and operation in ('create','cancel') and (state in ('pending','unknown') or state='running' and lease_until<?) order by found_time limit 5 for update skip locked",RecruitmentDb.scope+RecruitmentDb.now())
            rows.forEach{RecruitmentDb.update(db,"hr_meeting_task",JobRules.positiveId(it["id"]),mapOf("state" to "running","leaseUntil" to RecruitmentDb.now().plusSeconds(45)),RecruitmentDb.system)};rows}
        for(task in tasks)try {
            val context=RecruitmentDb.jsonMap(task["providerContext"])
            if(context["serviceUrl"]!=gateway.url())JobRules.fail("媒体连接已变化，须核查原服务",503)
            if(task["operation"]=="cancel"){gateway.close(task["externalMeetingId"].toString());finish(task,"ready","");continue}
            val s=RecruitmentDb.row(RecruitmentDb.db(),"hr_rtc_session",JobRules.positiveId(context["rtcSessionId"]),RtcMeetingService.SESSION)
            if(s["state"] !in RtcRules.liveStates){finish(task,"cancelled","业务会议已关闭");continue}
            gateway.ensure(s["roomName"].toString())
            RecruitmentDb.tx{db->val a=RecruitmentDb.row(db,"hr_appointment",JobRules.positiveId(s["appointmentId"]),"id,state,revision,meeting_provider",true)
                val current=RecruitmentDb.row(db,"hr_rtc_session",JobRules.positiveId(s["id"]),RtcMeetingService.SESSION,true)
                if(a["state"]!="confirmed"||a["revision"].toString()!=task["appointmentRevision"].toString()||a["meetingProvider"]!="livekit"||current["state"] !in RtcRules.liveStates){RtcMeetingService.cancel(db,JobRules.positiveId(a["id"]));RecruitmentDb.update(db,"hr_meeting_task",JobRules.positiveId(task["id"]),mapOf("state" to "cancelled"),RecruitmentDb.system)}
                else {val link=gateway.entry("candidate",a["id"])
                    RecruitmentDb.update(db,"hr_meeting_task",JobRules.positiveId(task["id"]),mapOf("state" to "ready","externalMeetingId" to s["roomName"],"meetingUrl" to link,"leaseUntil" to null,"errorMessage" to null),RecruitmentDb.system)
                    RecruitmentDb.update(db,"hr_appointment",JobRules.positiveId(a["id"]),mapOf("meetingState" to "auto_ready","meetingUrl" to link,"externalMeetingId" to s["roomName"]),RecruitmentDb.system)}}
        }catch(e:Exception){FailureLog.warn("rtc.prepare.failed",e,"taskId" to task["id"]);finish(task,"blocked","视频房间准备未确认，请检查配置并重试核查")}
        val live=RecruitmentDb.query("select s.id,s.room_name,s.state,s.appointment_id from hr_rtc_session s join hr_appointment a on a.id=s.appointment_id where s.tenant_id=? and s.application_id=? and s.state in ('prepared','open','active') and a.meeting_state='auto_ready' order by s.found_time limit 10",RecruitmentDb.scope)
        for(s in live)try{
            val sid=JobRules.positiveId(s["id"]);val members=gateway.participants(s["roomName"].toString())
            val allowed=RecruitmentDb.query("select r.id,r.identity from hr_rtc_participant r where r.session_id=? and r.state='admitted' and (r.participant_kind<>'employee' or not exists(select 1 from hr_appointment_participant p where p.appointment_id=? and p.kind='employee' and p.participant_id=r.participant_id and p.assignment_state='transferred'))",listOf(sid,JobRules.positiveId(s["appointmentId"]))).associate{it["identity"].toString() to it}
            val services=RecruitmentDb.query("select id,fence from hr_rtc_transcription_job where session_id=? and state='running' and lease_until>?",listOf(sid,RecruitmentDb.now())).map{"stt-${it["id"]}-${it["fence"]}"}.toSet()
            for(member in members){
                val person=allowed[member.identity]
                if(person==null&&member.identity !in services){gateway.remove(s["roomName"].toString(),member.identity);continue}
                if(person!=null)RecruitmentDb.tx{db->if(RecruitmentDb.query(db,"select id from hr_rtc_presence where connection_sid=?",listOf(member.sid)).isEmpty())RecruitmentDb.insert(db,"hr_rtc_presence",mapOf("sessionId" to sid,"participantId" to JobRules.positiveId(person["id"]),"connectionSid" to member.sid,"joinedAt" to RecruitmentDb.now()),RecruitmentDb.system)}
            }
            val present=members.map{it.sid}.toSet()
            RecruitmentDb.query("select id,connection_sid from hr_rtc_presence where session_id=? and left_at is null",listOf(sid)).filter{it["connectionSid"] !in present}.forEach{row->RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_rtc_presence",JobRules.positiveId(row["id"]),mapOf("leftAt" to RecruitmentDb.now()),RecruitmentDb.system)}}
        }catch(e:Exception){FailureLog.warn("rtc.presence.reconcile.failed",e,"sessionId" to s["id"])}
        val expired=RecruitmentDb.query("select id from hr_rtc_session where tenant_id=? and application_id=? and expires_at<? and state='ended' and coalesce(policy_snapshot->>'expired','false')<>'true' limit 10",RecruitmentDb.scope+RecruitmentDb.now())
        for(session in expired)try{
            val sid=JobRules.positiveId(session["id"])
            val files=RecruitmentDb.query("select id,storage_key from hr_asset where rtc_session_id=? and status='validated'",listOf(sid))
            for(file in files){assets.discardResumeFragment(file["storageKey"].toString());RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_asset",JobRules.positiveId(file["id"]),mapOf("status" to "expired"),RecruitmentDb.system)}}
            RecruitmentDb.tx{db->
                RecruitmentDb.updateWhere(db,"hr_rtc_transcript_segment",mapOf("content" to ""),"session_id=?",listOf(sid),RecruitmentDb.system)
                RecruitmentDb.updateWhere(db,"hr_rtc_transcript_revision",mapOf("content" to "","reason" to "expired"),"session_id=?",listOf(sid),RecruitmentDb.system)
                RecruitmentDb.updateWhere(db,"hr_rtc_participant",mapOf("notes" to ""),"session_id=?",listOf(sid),RecruitmentDb.system)
                RecruitmentDb.execute(db,"update hr_rtc_session set policy_snapshot=policy_snapshot || '{\"expired\":true}'::jsonb where id=?",listOf(sid))
            }
        }catch(e:Exception){FailureLog.warn("rtc.retention.failed",e,"sessionId" to session["id"])}
        RecruitmentDb.tx{db->RecruitmentDb.execute(db,"delete from hr_rtc_event where expires_at<?",listOf(RecruitmentDb.now()))}
        val closing=RecruitmentDb.query("select ${RtcMeetingService.SESSION} from hr_rtc_session where tenant_id=? and application_id=? and (state='ending' or state in ('prepared','open','active') and expires_at<?) limit 10",RecruitmentDb.scope+RecruitmentDb.now())
        for(s in closing)try {
            val job=RecruitmentDb.query("select id,state,lease_until from hr_rtc_transcription_job where session_id=?",listOf(JobRules.positiveId(s["id"]))).firstOrNull()
            val justEnded=s["endedAt"]!=null && RecruitmentDb.instant(s["endedAt"]).plusSeconds(15)>RecruitmentDb.now()
            if(job?.get("state")=="running" && justEnded)continue
            gateway.close(s["roomName"].toString())
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_rtc_session",JobRules.positiveId(s["id"]),mapOf("state" to "ended","cleanupState" to "done","endedAt" to (s["endedAt"]?.let{RecruitmentDb.instant(it)}?:RecruitmentDb.now()),"transcriptionState" to if(s["transcriptionState"]=="disabled")"disabled"else if(job?.get("state")=="complete")"complete"else"partial"),RecruitmentDb.system)
                RecruitmentDb.updateWhere(db,"hr_rtc_transcription_job",mapOf("state" to "partial","leaseUntil" to null),"session_id=? and state in ('pending','running')",listOf(JobRules.positiveId(s["id"])),RecruitmentDb.system)}
        }catch(e:Exception){FailureLog.warn("rtc.cleanup.failed",e,"sessionId" to s["id"])}
    }
    private fun finish(task:Map<String,Any?>,state:String,error:String) {RecruitmentDb.tx{db->
        RecruitmentDb.update(db,"hr_meeting_task",JobRules.positiveId(task["id"]),mapOf("state" to state,"leaseUntil" to null,"errorMessage" to error),RecruitmentDb.system)
        if(task["operation"]=="create")RecruitmentDb.updateWhere(db,"hr_appointment",mapOf("meetingState" to state),"id=? and revision=? and meeting_provider='livekit' and meeting_url is null",listOf(JobRules.positiveId(task["appointmentId"]),task["appointmentRevision"]),RecruitmentDb.system)
    }}
}
