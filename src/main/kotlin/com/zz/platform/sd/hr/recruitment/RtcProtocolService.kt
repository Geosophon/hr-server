package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component

/** Only the authenticated internal transport calls these methods. Fence invalidates expired workers. */
@Component
class RtcProtocolService(private val gateway:LiveKitGateway) {
    fun claim(input:Map<String,Any?>):Any {
        JobRules.rejectUnknown(input,setOf("workerId"));val worker=RecruitmentRules.text(input,"workerId",100,true)
        if(!org.noear.solon.Solon.cfg().getBool("hr.rtcTranscription.enabled",false))return emptyMap<String,Any?>()
        val assignment=RecruitmentDb.tx{db->val selected=RecruitmentDb.query(db,"select j.id,j.session_id,j.fence,j.state,j.gap_count,j.last_event_at,s.room_name,s.started_at,s.expires_at from hr_rtc_transcription_job j join hr_rtc_session s on s.id=j.session_id where j.tenant_id=? and j.application_id=? and s.state='active' and (j.state='pending' or j.state='running' and j.lease_until<?) order by j.found_time limit 1 for update of s skip locked",RecruitmentDb.scope+RecruitmentDb.now()).firstOrNull()?:return@tx null
            val current=RecruitmentDb.row(db,"hr_rtc_transcription_job",JobRules.positiveId(selected["id"]),"id,session_id,state,fence,lease_until,gap_count,last_event_at",true)
            if(current["state"]!="pending" && !(current["state"]=="running"&&RecruitmentDb.instant(current["leaseUntil"])<RecruitmentDb.now()))return@tx null
            val row=selected+current
            val fence=row["fence"].toString().toInt()+1
            if(row["state"]=="running")RecruitmentDb.execute(db,"update hr_rtc_transcription_job set gap_count=gap_count+1 where id=?",listOf(JobRules.positiveId(row["id"])))
            if(row["state"]=="running"){
                val started=RecruitmentDb.instant(row["startedAt"]);val end=java.time.Duration.between(started,RecruitmentDb.now()).toMillis().coerceAtLeast(0)
                val start=row["lastEventAt"]?.let{java.time.Duration.between(started,RecruitmentDb.instant(it)).toMillis().coerceIn(0,end)}?:0
                RecruitmentDb.insert(db,"hr_rtc_event",mapOf("sessionId" to JobRules.positiveId(row["sessionId"]),"eventKey" to "gap-reclaim-${row["id"]}-$fence","kind" to "gap","payload" to RecruitmentDb.encode(mapOf("startMs" to start,"endMs" to end,"estimated" to true)),"expiresAt" to RecruitmentDb.instant(row["expiresAt"])),RecruitmentDb.system)
            }
            RecruitmentDb.update(db,"hr_rtc_transcription_job",JobRules.positiveId(row["id"]),mapOf("state" to "running","workerId" to worker,"fence" to fence,"leaseUntil" to RecruitmentDb.now().plusSeconds(30)),RecruitmentDb.system)
            RecruitmentDb.update(db,"hr_rtc_session",JobRules.positiveId(row["sessionId"]),mapOf("transcriptionState" to if(row["state"]=="running"||row["gapCount"].toString().toInt()>0)"interrupted"else"running"),RecruitmentDb.system)
            row+mapOf("fence" to fence)}?:return emptyMap<String,Any?>()
        return mapOf("jobId" to assignment["id"],"sessionId" to assignment["sessionId"],"fence" to assignment["fence"],"url" to gateway.url(),"token" to gateway.token(assignment["roomName"].toString(),"stt-${assignment["id"]}-${assignment["fence"]}",true),"roomName" to assignment["roomName"],"startedAt" to assignment["startedAt"])
    }
    fun event(input:Map<String,Any?>):Any {
        JobRules.rejectUnknown(input,setOf("jobId","fence","workerId","kind","identity","segmentKey","revision","startMs","endMs","text","final"))
        return RecruitmentDb.tx{db->
            val reference=RecruitmentDb.row(db,"hr_rtc_transcription_job",JobRules.positiveId(input["jobId"]),"id,session_id")
            val sid=JobRules.positiveId(reference["sessionId"]);val s=RecruitmentDb.row(db,"hr_rtc_session",sid,RtcMeetingService.SESSION,true)
            val j=RecruitmentDb.row(db,"hr_rtc_transcription_job",JobRules.positiveId(input["jobId"]),"id,session_id,state,worker_id,fence,lease_until,gap_count",true)
            if(j["state"]!="running"||j["workerId"]!=input["workerId"]||j["fence"].toString()!=input["fence"].toString()||RecruitmentDb.instant(j["leaseUntil"])<RecruitmentDb.now())JobRules.fail("转写任务租约已失效",409)
            val stopping=s["state"] !in RtcRules.liveStates || !org.noear.solon.Solon.cfg().getBool("hr.rtcTranscription.enabled",false)
            when(input["kind"]){
                "heartbeat"->RecruitmentDb.update(db,"hr_rtc_transcription_job",JobRules.positiveId(j["id"]),mapOf("leaseUntil" to RecruitmentDb.now().plusSeconds(30),"lastEventAt" to RecruitmentDb.now()),RecruitmentDb.system)
                "gap"->{
                    val end=input["endMs"]?.toString()?.toLongOrNull()?:java.time.Duration.between(RecruitmentDb.instant(s["startedAt"]),RecruitmentDb.now()).toMillis().coerceAtLeast(0)
                    val start=input["startMs"]?.toString()?.toLongOrNull()?:maxOf(0,end-30000)
                    if(start<0||end<start||end>86400000)JobRules.fail("缺段时间无效",400)
                    val key="gap-${j["id"]}-${RecruitmentRules.text(input,"segmentKey",160).ifBlank{java.util.UUID.randomUUID().toString()}}"
                    if(RecruitmentDb.query(db,"select id from hr_rtc_event where event_key=?",listOf(key)).isNotEmpty())return@tx mapOf("ok" to true,"duplicate" to true,"stop" to stopping)
                    RecruitmentDb.insert(db,"hr_rtc_event",mapOf("sessionId" to sid,"eventKey" to key,"kind" to "gap","payload" to RecruitmentDb.encode(mapOf("startMs" to start,"endMs" to end,"estimated" to true)),"expiresAt" to RecruitmentDb.instant(s["expiresAt"])),RecruitmentDb.system)
                    RecruitmentDb.update(db,"hr_rtc_transcription_job",JobRules.positiveId(j["id"]),mapOf("gapCount" to j["gapCount"].toString().toInt()+1),RecruitmentDb.system);RecruitmentDb.update(db,"hr_rtc_session",sid,mapOf("transcriptionState" to "interrupted"),RecruitmentDb.system)}
                "complete","partial"->{val state=if(input["kind"]=="complete"&&j["gapCount"].toString()=="0")"complete"else"partial";RecruitmentDb.update(db,"hr_rtc_transcription_job",JobRules.positiveId(j["id"]),mapOf("state" to state,"finishedAt" to RecruitmentDb.now(),"leaseUntil" to null),RecruitmentDb.system);RecruitmentDb.update(db,"hr_rtc_session",sid,mapOf("transcriptionState" to state),RecruitmentDb.system)}
                "segment"->{
                    val identity=RecruitmentRules.text(input,"identity",100,true)
                    // The track's participant is validated against server-owned identities, never client text.
                    val speaker=RecruitmentDb.query(db,"select participant_kind from hr_rtc_participant where session_id=? and identity=? and state='admitted'",listOf(sid,identity)).singleOrNull()?:JobRules.fail("音轨参与者无效",403)
                    val key=RecruitmentRules.text(input,"segmentKey",160,true);val text=RecruitmentRules.text(input,"text",8000,true)
                    val revision=JobRules.integer(input["revision"],"文本版本",1,100000);val start=input["startMs"]?.toString()?.toLongOrNull()?:JobRules.fail("文字时间无效",400);val end=input["endMs"]?.toString()?.toLongOrNull()?:JobRules.fail("文字时间无效",400)
                    if(start<0||end<start||end>24*60*60*1000)JobRules.fail("文字时间无效",400)
                    val old=RecruitmentDb.query(db,"select id,revision,content,is_final from hr_rtc_transcript_segment where job_id=? and participant_identity=? and segment_key=? for update",listOf(JobRules.positiveId(j["id"]),identity,key)).firstOrNull()
                    RtcRules.segmentRevision(old?.get("revision")?.toString()?.toInt(),revision,old?.get("content")?.toString(),text)
                    if(old?.get("revision")?.toString()==revision.toString()&&old["isFinal"]!=(input["final"]==true))JobRules.fail("同版本最终状态不一致",409)
                    if(old?.get("revision")?.toString()==revision.toString())return@tx mapOf("ok" to true,"duplicate" to true,"stop" to stopping)
                    if(old?.get("isFinal")==true&&input["final"]!=true)JobRules.fail("最终片段不能退回临时状态",409)
                    val values=mapOf("revision" to revision,"startMs" to start,"endMs" to end,"content" to text,"isFinal" to (input["final"]==true),"cursorNo" to RecruitmentDb.id())
                    if(old==null)RecruitmentDb.insert(db,"hr_rtc_transcript_segment",values+mapOf("sessionId" to sid,"jobId" to JobRules.positiveId(j["id"]),"participantIdentity" to identity,"speakerKind" to speaker["participantKind"],"segmentKey" to key),RecruitmentDb.system)
                    else RecruitmentDb.update(db,"hr_rtc_transcript_segment",JobRules.positiveId(old["id"]),values,RecruitmentDb.system)
                }
                else->JobRules.fail("转写事件无效",400)
            }
            mapOf("ok" to true,"stop" to stopping,"participants" to if(input["kind"]=="heartbeat")RecruitmentDb.query(db,"select identity from hr_rtc_participant where session_id=? and state='admitted'",listOf(sid)).map{it["identity"]}else emptyList<Any>())}
    }
}
