package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.JobRules
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component

/** Only the assigned evaluator can generate drafts; saved transcripts follow appointment read access. */
@Component
class EvaluationReportService(private val applications:ApplicationService,private val schedules:SchedulingService,private val agents:AgentService,private val router:AgentModelRouter,private val calls:AgentCallService,private val queue:AgentQueueService) {
    /** Reading historical input must not validate draft state or finish/invalidate an agent call. */
    fun transcripts(appointmentId:Long,actor:RecruitmentDb.Actor):List<Map<String,Any?>> {
        if(actor.type!="employee")JobRules.fail("无权读取面试文字转写记录",403)
        val db=RecruitmentDb.db()
        schedules.row(appointmentId,actor,db)
        val imported=RecruitmentDb.query(db,"select id,founder_name as interviewer_name,found_time,input->>'transcript' as transcript from hr_agent_step_execution where tenant_id=? and application_id=? and source_type='evaluation_report' and kind='report' and source_id=? and nullif(trim(input->>'transcript'),'') is not null order by found_time desc,id desc",RecruitmentDb.scope+appointmentId)
        if(!org.noear.solon.Solon.cfg().getBool("hr.livekit.enabled",false))return imported
        val rows=RecruitmentDb.query(db,"select s.id,s.found_time,s.transcription_state,string_agg(coalesce((select r.content from hr_rtc_transcript_revision r where r.segment_id=t.id and r.source_revision=t.revision order by r.found_time desc,r.id desc limit 1),t.content),E'\\n' order by t.start_ms,t.id) as transcript from hr_rtc_session s join hr_rtc_transcript_segment t on t.session_id=s.id and t.is_final=true where s.tenant_id=? and s.application_id=? and s.appointment_id=? and s.expires_at>? and (s.host_id=? or exists(select 1 from hr_appointment_participant p join hr_interviewer i on i.employee_id=p.participant_id and i.tenant_id=p.tenant_id and i.application_id=p.application_id where p.appointment_id=s.appointment_id and p.kind='employee' and p.assignment_state='active' and p.participant_id=?)) group by s.id order by s.found_time desc",RecruitmentDb.scope+listOf(appointmentId,RecruitmentDb.now(),actor.id,actor.id)).map{it+mapOf("interviewerName" to "系统实时转写（请核对完整性）","source" to "livekit")}
        return rows+imported
    }
    private data class Context(val appointment:Map<String,Any?>,val app:Map<String,Any?>,val evaluation:Map<String,Any?>?) {
        fun revision()=mapOf("applicationRevision" to app["revision"],"evaluationId" to evaluation?.get("id"),"evaluationRevision" to evaluation?.get("revision"))
    }
    private fun context(id:Long,actor:RecruitmentDb.Actor,db:AnylineService<*>,lock:Boolean):Context {
        val appointment=schedules.row(id,actor,db,lock)
        if(actor.type!="employee"||RecruitmentDb.query(db,"select id from hr_appointment_participant where tenant_id=? and application_id=? and appointment_id=? and kind='employee' and assignment_state='active' and participant_id=?",RecruitmentDb.scope+listOf(id,actor.id)).isEmpty())JobRules.fail("只有本次分配的面试官可以生成评价",403)
        val app=applications.owned(db,JobRules.positiveId(appointment["applicationRecordId"]),actor,lock)
        val evaluation=RecruitmentDb.query(db,"select id,state,revision from hr_evaluation where tenant_id=? and application_id=? and appointment_id=? and employee_id=?",RecruitmentDb.scope+listOf(id,actor.id)).singleOrNull()
        if(appointment["mode"]!="human"||appointment["state"] !in setOf("confirmed","completed")||evaluation?.get("state")=="submitted")JobRules.fail("当前面试不能生成或覆盖评价",409)
        if(app["state"] in RecruitmentRules.terminal||app["state"]=="offer_accepted")JobRules.fail("申请已结束，不能生成评价",409)
        return Context(appointment,app,evaluation)
    }
    fun execute(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val action=input["action"]?.toString()?:"generate"
        val common=setOf("action","appointmentId","expectedRevision")
        JobRules.rejectUnknown(input,when(action){"generate"->common+setOf("requestKey","transcript","interviewerNotes");"status"->common+"callId";"latest"->common;else->JobRules.fail("评价生成操作无效",400)})
        val id=JobRules.positiveId(input["appointmentId"])
        return RecruitmentDb.tx{db->
            val ctx=context(id,actor,db,true)
            RecruitmentRules.checkRevision(ctx.appointment,input,"面试安排")
            if(action!="generate"){
                val callId=if(action=="status")JobRules.positiveId(input["callId"])else RecruitmentDb.query(db,"select id from hr_agent_step_execution where tenant_id=? and application_id=? and source_type='evaluation_report' and source_id=? and founder=? and source_revision=? order by found_time desc,id desc limit 1",RecruitmentDb.scope+listOf(id,actor.id,ctx.appointment["revision"])).firstOrNull()?.get("id")?.let{JobRules.positiveId(it)}
                return@tx if(callId==null)mapOf("state" to "idle")else status(callId,id,actor,ctx,db)
            }
            val transcript=RecruitmentRules.text(input,"transcript",60000,true)
            val notes=RecruitmentRules.text(input,"interviewerNotes",10000)
            val key="evaluation:$id:${actor.id}:${RecruitmentRules.text(input,"requestKey",100,true)}"
            val existing=RecruitmentDb.query(db,"select id,input::text as input from hr_agent_step_execution where tenant_id=? and application_id=? and idempotency_key=?",RecruitmentDb.scope+key).singleOrNull()
            if(existing!=null){
                val previous=RecruitmentDb.jsonMap(existing["input"])
                if(previous["transcript"]!=transcript||previous["interviewerNotes"]!=notes)JobRules.fail("请求标识已经用于其他评价输入，请重新发起",409)
                return@tx status(JobRules.positiveId(existing["id"]),id,actor,ctx,db)
            }
            val active=RecruitmentDb.query(db,"select id from hr_agent_step_execution where tenant_id=? and application_id=? and source_type='evaluation_report' and source_id=? and founder=? and source_revision=? and input->'_context'->>'applicationRevision'=? and state in ('queued','running','result_ready') order by found_time desc limit 1",RecruitmentDb.scope+listOf(id,actor.id,ctx.appointment["revision"],ctx.app["revision"].toString())).firstOrNull()
            if(active!=null&&status(JobRules.positiveId(active["id"]),id,actor,ctx,db)["state"] in setOf("queued","running","result_ready"))JobRules.fail("已有AI评价正在生成，请先读取生成结果",409)
            val version=agents.current("report",db)?:JobRules.fail("请先在智能体管理中配置并发布“报告生成”智能体",503)
            val interview=ctx.appointment["interviewId"]?.let{RecruitmentDb.row(db,"hr_interview",JobRules.positiveId(it),"id,questions::text as questions")}
            val prepared=AgentContracts.prepareInput("report",AgentJobContext.application(db,ctx.app)+mapOf("transcript" to transcript,"interviewerNotes" to notes,"questions" to (com.zz.platform.sd.hr.interviewer.InterviewQuestionService.confirmed(db,id)?:RecruitmentDb.jsonList(interview?.get("questions")))))
            val prompt=AgentContracts.instructions("report",version["prompt"].toString())
            val model=router.published(version,key,transactionDb=db)
            val body=LlmRules.request(model,prompt,prepared)
            val call=calls.start(JobRules.positiveId(version["agentId"]),JobRules.positiveId(version["id"]),"report","evaluation_report",id,ctx.appointment["revision"].toString().toInt(),prompt=prompt,input=prepared+("_context" to ctx.revision()),model=model,actor=actor,requestKey=key,transactionDb=db)
            queue.enqueue(call,model,body,transactionDb=db)
            status(call,id,actor,ctx,db)
        }
    }
    private fun status(id:Long,appointmentId:Long,actor:RecruitmentDb.Actor,ctx:Context,db:AnylineService<*>):Map<String,Any?> {
        var call=RecruitmentDb.row(db,"hr_agent_step_execution",id,"id,kind,source_type,source_id,source_revision,founder,state,input::text as input,output::text as output,output_text,stream_events::text as stream_events,error_message,model_name,agent_version_id,found_time,finished_at,update_time,founder_name,latency_ms,usage::text as usage,attempt")
        if(call["sourceType"]!="evaluation_report"||call["kind"]!="report"||call["sourceId"].toString()!=appointmentId.toString()||call["founder"].toString()!=actor.id.toString())JobRules.fail("无权读取本次AI评价",403)
        val data=RecruitmentDb.jsonMap(call["input"])
        val current=EvaluationReportState.matches(call,ctx.appointment,ctx.app,ctx.evaluation)
        var evaluation:Any?=null
        if(!current){
            calls.finish(id,"stale_result",message="面试安排、投递或评价已变化，结果不再回填",transactionDb=db)
            return mapOf("callId" to id.toString(),"state" to "stale_result","transcript" to data["transcript"],"interviewerNotes" to data["interviewerNotes"],"errorMessage" to "面试安排、投递或评价已变化，请重新打开评价表后生成")
        }
        if(call["state"] in setOf("result_ready","succeeded")){
            try{
                val output=EvaluationReportContract.validate(RecruitmentDb.jsonMap(call["output"]))
                evaluation=output["evaluation"]
                calls.finish(id,"succeeded",output=output,transactionDb=db)
                call=call+mapOf("state" to "succeeded","output" to output)
            }catch(e:Exception){
                calls.failure(id,e,transactionDb=db)
                call=call+mapOf("state" to "failed","errorMessage" to ((e as? com.zz.platform.sd.core.exception.ZZException)?.message?:"AI评价JSON格式无效，请修改输入后重试"))
            }
        }
        val version=RecruitmentDb.row(db,"hr_agent_version",JobRules.positiveId(call["agentVersionId"]),"version_no")
        val publicCall=call.filterKeys{it !in setOf("founder","sourceId","input")}+mapOf("versionNo" to version["versionNo"],"input" to (data-"_context"),"output" to RecruitmentDb.jsonMap(call["output"]),"streamEvents" to RecruitmentDb.jsonList(call["streamEvents"]),"usage" to RecruitmentDb.jsonMap(call["usage"]))
        return mapOf("callId" to id.toString(),"state" to call["state"],"errorMessage" to call["errorMessage"],"evaluation" to evaluation,"transcript" to data["transcript"],"interviewerNotes" to data["interviewerNotes"],"call" to publicCall)
    }
}
