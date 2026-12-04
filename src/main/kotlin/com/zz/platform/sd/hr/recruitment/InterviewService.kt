package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import com.zz.platform.sd.hr.ai.InternalAgents

@Component
class InterviewService(private val applications:ApplicationService,private val bridge:AgentBridge,private val auth:CandidateAuth,private val privacy:PrivacyService,private val ai:InternalAgents){
    private val columns="id,application_record_id,candidate_id,round_no,mode,state,revision,questions::text as questions,rubric::text as rubric,quality::text as quality,lease_hash,lease_until,last_seq,expected_seq,started_at,ended_at,test_only"
    fun row(id:Long,actor:RecruitmentDb.Actor,db:AnylineService<*> = RecruitmentDb.db(),lock:Boolean=false):Map<String,Any?> {
        val interview=RecruitmentDb.row(db,"hr_interview",id,columns);applications.owned(db,JobRules.positiveId(interview["applicationRecordId"]),actor,lock)
        return if(lock)RecruitmentDb.row(db,"hr_interview",id,columns,true) else interview
    }
    fun current(applicationId:Long,actor:RecruitmentDb.Actor):Map<String,Any?> {
        applications.owned(RecruitmentDb.db(),applicationId,actor)
        val found=RecruitmentDb.query("select i.id from hr_interview i join hr_appointment a on a.interview_id=i.id where i.tenant_id=? and i.application_id=? and i.application_record_id=? and a.state='confirmed' order by i.found_time desc limit 1",RecruitmentDb.scope+applicationId).firstOrNull()?:JobRules.fail("尚无有效面试预约",409)
        return row(JobRules.positiveId(found["id"]),actor)
    }
    fun prepare(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("applicationId"));val interview=current(JobRules.positiveId(input["applicationId"]),actor)
        if(interview["mode"]=="human")return mapOf("id" to interview["id"],"mode" to "human","ready" to false,"message" to "本次为人工面试，请通过已确认的面试邀约参加。")
        val notice=privacy.current("capture")
        val ready=bridge.mediaReady() && bridge.ready("media_bootstrap") && notice!=null
        return mapOf("capturePolicy" to notice?.filterKeys{it in setOf("id","versionNo","title","content","supportContact","retentionDays","developmentOnly")},"id" to interview["id"],"state" to interview["state"],"revision" to interview["revision"],"ready" to ready,"message" to if(ready)"请确认采集告知并完成设备检查" else "数字人服务尚未接通，预约会保留，请等待招聘人员安排","capture" to mapOf("photosSaved" to RecruitmentDb.query("select count(*) as n from hr_asset where tenant_id=? and application_id=? and interview_id=? and kind='photo' and status='validated'",RecruitmentDb.scope+JobRules.positiveId(interview["id"])).first()["n"],"photosMax" to 3,"recordVideo" to false,"textTranscript" to true),"questionCount" to RecruitmentDb.jsonList(interview["questions"]).size)
    }
    fun start(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("applicationId","deviceId","accepted","expectedRevision","captureVersion"))
        val interview=current(JobRules.positiveId(input["applicationId"]),actor)
        if(interview["mode"]!="digital")JobRules.fail("人工面试不使用数字人会话",409)
        // A URL alone cannot create a trusted digital-human session. The verified SDK bootstrap is required.
        if(!bridge.mediaReady() || !bridge.ready("media_bootstrap"))JobRules.fail("真实数字人会话接口尚未接通，不能开始面试",503)
        // Reserve and validate locally before contacting media; never hold DB locks during remote IO.
        val started=begin(interview,input,actor)
        try {
            val response=bridge.execute("media_bootstrap","interview:${started["id"]}:${started["revision"]}",mapOf("interviewId" to started["id"],"sourceRevision" to started["revision"],"applicationId" to input["applicationId"],"questions" to RecruitmentDb.jsonList(interview["questions"])))
            val token=response["sessionToken"]?.toString()?.takeIf{it.length in 20..2000}?:JobRules.fail("媒体会话未返回短期授权",502)
            val expiry=response["expiresAt"]?.let{RecruitmentDb.instant(it)}?:JobRules.fail("媒体授权未声明有效期",502)
            if(expiry<=RecruitmentDb.now() || expiry>RecruitmentDb.now().plusMinutes(5) || response["interviewId"].toString()!=interview["id"].toString() || token==org.noear.solon.Solon.cfg().get("hr.agent.api-key"))JobRules.fail("媒体授权范围或有效期无效",502)
            RecruitmentDb.tx{db->val current=row(JobRules.positiveId(started["id"]),actor,db,true);if(current["state"]!="active" || current["revision"].toString()!=started["revision"].toString())JobRules.fail("会话状态已变化，请重新查看面试安排",409);RecruitmentDb.update(db,"hr_interview",JobRules.positiveId(current["id"]),mapOf("leaseUntil" to RecruitmentDb.now().plusSeconds(90)),actor)}
            return started+("media" to mapOf("sdkUrl" to org.noear.solon.Solon.cfg().get("hr.media.sdk-url"),"sessionToken" to token,"expiresAt" to expiry.toString()+"Z"))
        } catch(e:Exception){
            RecruitmentDb.tx{db->val current=row(JobRules.positiveId(started["id"]),actor,db,true)
                if(current["state"]=="active" && current["revision"].toString()==started["revision"].toString()){
                    RecruitmentDb.update(db,"hr_interview",JobRules.positiveId(current["id"]),mapOf("state" to "technical_interrupted","revision" to current["revision"].toString().toInt()+1,"leaseHash" to null,"leaseUntil" to null,"quality" to RecruitmentDb.encode(mapOf("complete" to false,"reason" to "媒体建立失败，旧授权版本已失效"))),actor)
                    val app=applications.owned(db,JobRules.positiveId(current["applicationRecordId"]),actor,true);if(app["state"] in setOf("first_active","interview_active"))applications.event(db,app,"media_start_failed","interview_scheduled","媒体服务未完成建立，请重试或改约",actor)
                }}
            throw e
        }
    }
    /** Also exercised directly by an opt-in synthetic provider test. No HTTP bypass exists. */
    fun begin(interview:Map<String,Any?>,input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> = RecruitmentDb.tx{db->
        val id=JobRules.positiveId(interview["id"]);val row=row(id,actor,db,true);RecruitmentRules.checkRevision(row,input)
        if(row["mode"]!="digital")JobRules.fail("人工面试不使用数字人会话",409)
        val notice=privacy.current("capture",db)?:JobRules.fail("本场面试采集告知尚未发布",503)
        if(input["captureVersion"].toString()!=notice["id"].toString())JobRules.fail("采集告知已更新，请重新阅读",409)
        if(input["accepted"]!=true)JobRules.fail("请同意本场面试的文字与告知照片采集",400)
        if(row["state"] !in setOf("await_provider","ready","technical_interrupted"))JobRules.fail("面试状态已变化，请恢复已有会话",409)
        val app=applications.owned(db,JobRules.positiveId(row["applicationRecordId"]),actor,true)
        if(app["state"] !in InterviewFlow.scheduled)JobRules.fail("申请当前不处于面试阶段",409)
        val appointment=RecruitmentDb.query(db,"select id,start_at,end_at from hr_appointment where interview_id=? and state='confirmed'",listOf(id)).firstOrNull()?:JobRules.fail("预约已失效",409)
        if(RecruitmentDb.now()<RecruitmentDb.instant(appointment["startAt"]).minusMinutes(10) || RecruitmentDb.now()>RecruitmentDb.instant(appointment["endAt"]).plusMinutes(30))JobRules.fail("当前不在面试进入时间内",409)
        if(RecruitmentDb.jsonList(row["questions"]).isEmpty())JobRules.fail("面试题目尚未准备",409)
        val device=RecruitmentRules.text(input,"deviceId",100,true);val lease=auth.secret()
        val quality=RecruitmentDb.jsonMap(row["quality"])+mapOf("deviceHash" to auth.hash(device),"recordSource" to if(row["testOnly"]==true)"synthetic_provider" else "verified_provider","complete" to false)
        RecruitmentDb.update(db,"hr_interview",id,mapOf("state" to "active","revision" to row["revision"].toString().toInt()+1,"leaseHash" to auth.hash(lease),"leaseUntil" to RecruitmentDb.now().plusSeconds(90),"startedAt" to RecruitmentDb.now(),"quality" to RecruitmentDb.encode(quality)),actor)
        RecruitmentDb.insert(db,"hr_consent",mapOf("candidateId" to actor.id,"policyId" to JobRules.positiveId(notice["id"]),"purpose" to "interview_capture","interviewId" to id,"accepted" to true),actor)
        applications.event(db,app,"interview_started","interview_active","",actor)
        mapOf("id" to id.toString(),"lease" to lease,"revision" to row["revision"].toString().toInt()+1,"lastSeq" to row["lastSeq"])
    }
    private fun lease(db:AnylineService<*>,input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val row=row(JobRules.positiveId(input["id"]),actor,db,true)
        if(row["state"] !in setOf("active","finish_requested") || row["leaseHash"]!=auth.hash(input["lease"].toString()) || RecruitmentDb.instant(row["leaseUntil"])<RecruitmentDb.now())JobRules.fail("当前会话已失效，请恢复连接",409)
        if(RecruitmentDb.query(db,"select id from hr_appointment where interview_id=? and state='confirmed'",listOf(JobRules.positiveId(row["id"]))).isEmpty())JobRules.fail("预约已取消或改期",409)
        return row
    }
    fun heartbeat(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("id","lease"));return RecruitmentDb.tx{db->val row=lease(db,input,actor);RecruitmentDb.update(db,"hr_interview",JobRules.positiveId(row["id"]),mapOf("leaseUntil" to RecruitmentDb.now().plusSeconds(90)),actor);mapOf("lastSeq" to row["lastSeq"])}
    }
    fun recover(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("applicationId","deviceId"))
        if(!bridge.mediaReady() || !bridge.ready("media_bootstrap"))JobRules.fail("真实媒体恢复接口尚未接通",503)
        val current=current(JobRules.positiveId(input["applicationId"]),actor)
        val result=RecruitmentDb.tx{db->val row=row(JobRules.positiveId(current["id"]),actor,db,true);val quality=RecruitmentDb.jsonMap(row["quality"])
            if(row["state"] !in setOf("active","finish_requested"))JobRules.fail("面试尚未开始或已结束",409)
            if(RecruitmentDb.query(db,"select id from hr_appointment where interview_id=? and state='confirmed'",listOf(JobRules.positiveId(row["id"]))).isEmpty())JobRules.fail("面试预约已失效",409)
            val device=auth.hash(RecruitmentRules.text(input,"deviceId",100,true));if(row["leaseUntil"]!=null&&RecruitmentDb.instant(row["leaseUntil"])>RecruitmentDb.now() && quality["deviceHash"]!=device)JobRules.fail("另一台设备正在参加本场面试",409)
            val lease=auth.secret();RecruitmentDb.update(db,"hr_interview",JobRules.positiveId(row["id"]),mapOf("leaseHash" to auth.hash(lease),"leaseUntil" to RecruitmentDb.now().plusSeconds(90),"quality" to RecruitmentDb.encode(quality+("deviceHash" to device))),actor)
            mapOf("id" to row["id"],"lease" to lease,"lastSeq" to row["lastSeq"],"revision" to row["revision"])}
        val response=bridge.execute("media_bootstrap","recover:${result["id"]}:${auth.hash(result["lease"].toString())}",mapOf("interviewId" to result["id"],"sourceRevision" to result["revision"],"resume" to true,"lastSeq" to result["lastSeq"]))
        val token=response["sessionToken"]?.toString()?.takeIf{it.length in 20..2000}?:JobRules.fail("恢复未取得媒体授权",502)
        val expiry=response["expiresAt"]?.let{RecruitmentDb.instant(it)}?:JobRules.fail("媒体授权未声明有效期",502)
        if(expiry<=RecruitmentDb.now() || expiry>RecruitmentDb.now().plusMinutes(5) || response["interviewId"].toString()!=result["id"].toString() || token==org.noear.solon.Solon.cfg().get("hr.agent.api-key"))JobRules.fail("恢复授权无效",502)
        RecruitmentDb.tx{db->val row=row(JobRules.positiveId(result["id"]),actor,db,true);if(row["state"] !in setOf("active","finish_requested") || row["leaseHash"]!=auth.hash(result["lease"].toString()))JobRules.fail("会话已变化，请重新查看面试",409);RecruitmentDb.update(db,"hr_interview",JobRules.positiveId(row["id"]),mapOf("leaseUntil" to RecruitmentDb.now().plusSeconds(90)),actor)}
        return result+("media" to mapOf("sdkUrl" to org.noear.solon.Solon.cfg().get("hr.media.sdk-url"),"sessionToken" to token,"expiresAt" to expiry.toString()+"Z"))
    }
    fun transcript(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("id","lease","events"));return RecruitmentDb.tx{db->val row=lease(db,input,actor);val events=input["events"] as? List<*>?:JobRules.fail("缺少文字事件",400);if(events.size !in 1..100)JobRules.fail("文字事件数量超限",400)
            events.forEach{raw->val event=raw as? Map<String,Any?>?:JobRules.fail("文字事件格式错误",400);if(event["speaker"]!="candidate")JobRules.fail("客户端不能伪造数字人对话",403);saveEvent(db,JobRules.positiveId(row["id"]),event,actor)}
            mapOf("lastSeq" to RecruitmentDb.row(db,"hr_interview",JobRules.positiveId(row["id"]),"last_seq")["lastSeq"])}
    }
    private fun saveEvent(db:AnylineService<*>,id:Long,event:Map<String,Any?>,actor:RecruitmentDb.Actor){
        JobRules.rejectUnknown(event,setOf("eventId","sequence","revision","speaker","text","startMs","endMs","final"))
        val eventId=RecruitmentRules.text(event,"eventId",100,true);val seq=JobRules.integer(event["sequence"],"文字序号",1,10000);val revision=JobRules.integer(event["revision"],"文字修订",1,10000)
        val speaker=event["speaker"].toString();if(speaker !in setOf("candidate","digital","system"))JobRules.fail("说话人格式无效",400)
        val content=RecruitmentRules.text(event,"text",8000,true);val start=JobRules.integer(event["startMs"],"开始毫秒",0,7200000);val end=JobRules.integer(event["endMs"],"结束毫秒",start,7200000)
        val previous=RecruitmentDb.query(db,"select id,sequence_no,revision,speaker,content,is_final,source from hr_transcript where interview_id=? and event_id=? for update",listOf(id,eventId)).firstOrNull()
        val values=mapOf("sequenceNo" to seq,"revision" to revision,"speaker" to speaker,"content" to content,"startMs" to start.toLong(),"endMs" to end.toLong(),"isFinal" to (actor.type=="provider" && event["final"]==true),"source" to if(actor.type=="provider")"verified_provider" else "client_text")
        if(previous==null)RecruitmentDb.insert(db,"hr_transcript",values+mapOf("interviewId" to id,"eventId" to eventId),actor)
        else {
            if(previous["sequenceNo"].toString().toInt()!=seq || previous["speaker"]!=speaker)JobRules.fail("事件身份不一致",409)
            val promote=actor.type=="provider" && previous["source"]=="client_text"
            if(!promote && revision<previous["revision"].toString().toInt())return
            if(!promote && revision==previous["revision"].toString().toInt()){if(previous["content"]!=content || previous["isFinal"]!=(actor.type=="provider" && event["final"]==true))JobRules.fail("重复事件内容不一致",409);return}
            if(previous["isFinal"]==true)JobRules.fail("最终文字不能被覆盖",409)
            RecruitmentDb.update(db,"hr_transcript",JobRules.positiveId(previous["id"]),values,actor)
        }
        RecruitmentDb.execute(db,"update hr_interview set last_seq=greatest(last_seq,?),updater=?,updater_name=?,update_time=?,actor_type=? where tenant_id=? and application_id=? and id=?",listOf(seq,actor.id,actor.name,RecruitmentDb.now(),actor.type)+RecruitmentDb.scope+id)
    }
    fun finish(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("id","lease","expectedSeq"));return RecruitmentDb.tx{db->val row=lease(db,input,actor);val expected=JobRules.integer(input["expectedSeq"],"最终序号",1,10000)
            RecruitmentDb.update(db,"hr_interview",JobRules.positiveId(row["id"]),mapOf("state" to "finish_requested","expectedSeq" to expected),actor);mapOf("state" to "awaiting_provider_manifest","message" to "结束申请已保存，等待平台最终记录核对")}
    }
    fun providerEvents(input:Map<String,Any?>):Any {
        JobRules.rejectUnknown(input,setOf("interviewId","sourceRevision","events","ended","expectedSeq"))
        val actor=RecruitmentDb.Actor(0,"已验证数字人网关","provider")
        return RecruitmentDb.tx{db->val row=row(JobRules.positiveId(input["interviewId"]),actor,db,true)
            if(row["state"]=="complete_record" && input["ended"]==true && row["revision"].toString()==input["sourceRevision"].toString() && row["expectedSeq"].toString()==input["expectedSeq"].toString())return@tx mapOf("ok" to true,"duplicate" to true,"executionId" to RecruitmentDb.query(db,"select id from hr_ai_execution where tenant_id=? and application_id=? and interview_id=? and kind='report' order by found_time desc limit 1",RecruitmentDb.scope+JobRules.positiveId(row["id"])).firstOrNull()?.get("id"))
            if(row["revision"].toString()!=input["sourceRevision"].toString() || row["state"] !in setOf("active","finish_requested"))JobRules.fail("过期面试记录不能推进当前流程",409)
            val app=applications.owned(db,JobRules.positiveId(row["applicationRecordId"]),actor,true);if(app["state"] !in setOf("first_active","interview_active"))JobRules.fail("申请阶段已变化",409)
            val events=input["events"] as? List<*>?:emptyList<Any>();if(events.size>100)JobRules.fail("回调事件数量超限",400)
            events.forEach{saveEvent(db,JobRules.positiveId(row["id"]),it as? Map<String,Any?>?:JobRules.fail("事件格式错误",400),actor)}
            if(input["ended"]==true){
                val expected=JobRules.integer(input["expectedSeq"],"最终记录数",1,10000)
                val records=RecruitmentDb.query(db,"select id,sequence_no,speaker,content,is_final,source from hr_transcript where interview_id=? order by sequence_no",listOf(JobRules.positiveId(row["id"])))
                val complete=DigitalInterviewReport.complete(records,expected)
                if(!complete){RecruitmentDb.update(db,"hr_interview",JobRules.positiveId(row["id"]),mapOf("state" to "technical_interrupted","quality" to RecruitmentDb.encode(mapOf("complete" to false,"reason" to "文字缺段或尚未最终确认"))),actor);applications.event(db,app,"interview_incomplete","interview_evaluation","记录不完整，必须人工处理",actor);return@tx mapOf("complete" to false)}
                RecruitmentDb.update(db,"hr_interview",JobRules.positiveId(row["id"]),mapOf("state" to "complete_record","endedAt" to RecruitmentDb.now(),"expectedSeq" to expected,"quality" to RecruitmentDb.encode(mapOf("complete" to true,"source" to if(row["testOnly"]==true)"synthetic_provider" else "verified_provider"))),actor)
                applications.event(db,app,"interview_finished","interview_evaluation","",actor)
                RecruitmentDb.updateWhere(db,"hr_appointment",mapOf("state" to "completed"),"interview_id=? and state='confirmed'",listOf(JobRules.positiveId(row["id"])),actor,true)
                val payload=DigitalInterviewReport.payload(app,row,records,ai.pin("report",db),com.zz.platform.sd.hr.ai.AgentJobContext.applicationJob(db,app))
                val execution=RecruitmentDb.insert(db,"hr_ai_execution",mapOf("applicationRecordId" to JobRules.positiveId(app["id"]),"interviewId" to JobRules.positiveId(row["id"]),"kind" to "report","state" to "pending","idempotencyKey" to "report:${row["id"]}:${row["revision"]}","sourceRevision" to app["revision"].toString().toInt()+1,"payload" to RecruitmentDb.encode(payload),"availableAt" to RecruitmentDb.now()),actor)
                return@tx mapOf("ok" to true,"executionId" to execution.toString())
            };mapOf("ok" to true)}
    }
    fun detail(id:Long,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val row=row(id,actor);return row.filterKeys{it !in setOf("leaseHash","leaseUntil")}+mapOf("questions" to RecruitmentDb.jsonList(row["questions"]),"rubric" to RecruitmentDb.jsonMap(row["rubric"]),"quality" to RecruitmentDb.jsonMap(row["quality"]),"transcript" to RecruitmentDb.query("select id,event_id,sequence_no,revision,speaker,content,start_ms,end_ms,is_final,source from hr_transcript where interview_id=? order by sequence_no limit 10000",listOf(id)),"ai" to RecruitmentDb.query("select id,kind,state,provider_reference,report::text as report,error_code,error_message,found_time from hr_ai_execution where tenant_id=? and application_id=? and interview_id=? order by found_time desc limit 50",RecruitmentDb.scope+id).map{it+("report" to RecruitmentDb.jsonMap(it["report"]))},"photos" to RecruitmentDb.query("select id,file_name,found_time from hr_asset where interview_id=? and kind='photo' and status='validated' order by found_time",listOf(id)))
    }
}
