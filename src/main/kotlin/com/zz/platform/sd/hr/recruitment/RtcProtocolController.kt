package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.logging.FailureLog
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.core.model.R
import org.noear.solon.annotation.*
import org.noear.solon.core.handle.Context

/** Raw signed protocols only. All employee/candidate JSON commands use permission-bound Datasets. */
@Controller @Mapping("/rtc")
class RtcProtocolController(private val service:RtcProtocolService,private val gateway:LiveKitGateway) {
    private fun run(block:()->Any):Any=try{Context.current().headerSet("Cache-Control","no-store");R.success(block())}catch(e:ZZException){Context.current().status(e.code);R.fail(e.code,e.message)}catch(e:Exception){FailureLog.warn("rtc.protocol.failed",e);Context.current().status(500);R.fail(500,"媒体协议处理暂时失败")}
    @Post @Mapping("/internal/claim") fun claim():Any=run{service.claim(RecruitmentDb.jsonMap(Context.current().body()))}
    @Post @Mapping("/internal/event") fun event():Any=run{service.event(RecruitmentDb.jsonMap(Context.current().body()))}
    @Post @Mapping("/webhook") fun webhook():Any=run{
        val c=Context.current()
        val event=try{gateway.webhook(c.body(),c.header("Authorization").orEmpty())}catch(_:Exception){JobRules.fail("媒体回调签名无效",401)}
        if(event.id.isBlank())JobRules.fail("媒体事件缺少标识",400)
        val outcome=RecruitmentDb.tx{db->
            if(RecruitmentDb.query(db,"select id from hr_rtc_event where event_key=?",listOf("lk-${event.id}")).isNotEmpty())return@tx mapOf("ok" to true)
            val s=RecruitmentDb.query(db,"select ${RtcMeetingService.SESSION} from hr_rtc_session where room_name=?",listOf(event.room.name)).firstOrNull()?:return@tx mapOf("ignored" to true)
            val sid=JobRules.positiveId(s["id"])
            RecruitmentDb.insert(db,"hr_rtc_event",mapOf("eventKey" to "lk-${event.id}","sessionId" to sid,"kind" to event.event.take(40),"payload" to "{}","expiresAt" to RecruitmentDb.now().plusDays(7)),RecruitmentDb.system)
            val p=RecruitmentDb.query(db,"select ${RtcMeetingService.PERSON} from hr_rtc_participant where session_id=? and identity=?",listOf(sid,event.participant.identity)).firstOrNull()
            if(event.event=="participant_joined"){
                val active=s["state"] in RtcRules.liveStates
                val a=RecruitmentDb.row(db,"hr_appointment",JobRules.positiveId(s["appointmentId"]),"id,state,meeting_provider")
                val serviceIdentity=RecruitmentDb.query(db,"select id,fence from hr_rtc_transcription_job where session_id=? and state='running' and lease_until>?",listOf(sid,RecruitmentDb.now())).any{event.participant.identity=="stt-${it["id"]}-${it["fence"]}"}
                if(!active || a["state"]!="confirmed"||a["meetingProvider"]!="livekit"||p?.get("state")!="admitted"&&!serviceIdentity)return@tx mapOf("remove" to event.participant.identity,"room" to s["roomName"])
            }
            if(event.event=="participant_joined"&&p!=null && s["state"] in RtcRules.liveStates && p["state"]=="admitted"){
                if(RecruitmentDb.query(db,"select id from hr_rtc_presence where connection_sid=?",listOf(event.participant.sid)).isEmpty())RecruitmentDb.insert(db,"hr_rtc_presence",mapOf("sessionId" to sid,"participantId" to JobRules.positiveId(p["id"]),"connectionSid" to event.participant.sid,"joinedAt" to RecruitmentDb.now()),RecruitmentDb.system)
            }
            if(event.event=="participant_left")RecruitmentDb.updateWhere(db,"hr_rtc_presence",mapOf("leftAt" to RecruitmentDb.now()),"connection_sid=? and left_at is null",listOf(event.participant.sid),RecruitmentDb.system)
            mapOf("ok" to true)
        }
        if(outcome["remove"]!=null)try{gateway.remove(outcome["room"].toString(),outcome["remove"].toString())}catch(e:Exception){RecruitmentDb.tx{db->RecruitmentDb.execute(db,"delete from hr_rtc_event where event_key=?",listOf("lk-${event.id}"))};throw e}
        mapOf("ok" to true)
    }
}
