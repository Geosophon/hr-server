package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.noear.solon.annotation.Component
import org.anyline.service.AnylineService

/** Shared persisted call records; callers keep their own business authorization and orchestration. */
@Component
class AgentCallService(private val queue:AgentQueueService) {
    fun start(agentId:Long,versionId:Long?,kind:String,source:String,sourceId:Long?,revision:Int,attempt:Int=1,parentId:Long?=null,prompt:String,input:Map<String,Any?>,model:Map<String,Any?>,actor:RecruitmentDb.Actor=RecruitmentDb.system,requestKey:String?=null,transactionDb:AnylineService<*>?=null):Long = RecruitmentDb.inTransaction(transactionDb){db->
        val operation=AgentOperationContext.nextKey()
        val key=operation?:requestKey?:when(source){"candidate_resume"->"resume:$sourceId:$revision:$attempt";"application"->"application:$parentId:$kind:$attempt";else->null}
        if(key!=null){RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("agent-call:$key"));val existing=RecruitmentDb.query(db,"select id from hr_agent_step_execution where tenant_id=? and application_id=? and idempotency_key=?",RecruitmentDb.scope+key).firstOrNull();if(existing!=null)return@inTransaction com.zz.platform.sd.hr.job.JobRules.positiveId(existing["id"])}
        val agent=RecruitmentDb.row(db,"hr_agent",agentId,"id,kind")
        if(agent["kind"]!=kind)JobRules.fail("调用用途不属于智能体",400)
        if(versionId!=null){val version=RecruitmentDb.row(db,"hr_agent_version",versionId,"id,agent_id");if(version["agentId"].toString()!=agentId.toString())JobRules.fail("调用版本不属于智能体",400)}
        RecruitmentDb.insert(db,"hr_agent_step_execution",mapOf("agentId" to agentId,"agentVersionId" to versionId,"kind" to kind,"sourceType" to source,"sourceId" to sourceId,"sourceRevision" to revision,"attempt" to attempt,"parentExecutionId" to parentId,"state" to "queued","idempotencyKey" to key,"promptSnapshot" to prompt,"input" to RecruitmentDb.encode(input),"modelName" to model["name"]),actor)
    }
    fun execute(id:Long,model:Map<String,Any?>,prompt:String,input:Map<String,Any?>,pdf:LlmRules.PdfInput?=null,images:List<LlmRules.ImageInput> = emptyList()):Map<String,Any?> {
        queue.enqueue(id,model,LlmRules.request(model,prompt,input,pdf,images))
        return queue.await(id)
    }
    fun queuedPreview(id:Long,model:Map<String,Any?>,prompt:String,text:String,history:List<Map<String,String>>,pdf:LlmRules.PdfInput?,images:List<LlmRules.ImageInput>):Long {
        return try{queue.enqueue(id,model,LlmRules.previewRequest(model,prompt,text,history,pdf,images),true)}catch(e:Exception){failure(id,e);throw e}
    }
    fun awaitPreview(id:Long,emit:((Map<String,Any?>)->Unit)?,detached:()->Boolean)=queue.await(id,emit,detached)
    fun progress(id:Long,text:String){RecruitmentDb.tx{db->val call=RecruitmentDb.row(db,"hr_agent_step_execution",id,"id,state",true);if(call["state"]=="running")RecruitmentDb.update(db,"hr_agent_step_execution",id,mapOf("outputText" to text.take(200000)),RecruitmentDb.system)}}
    fun stream(id:Long?,invoke:((Map<String,Any?>)->Unit)->Map<String,Any?>):Map<String,Any?> {
        id?.let{RecruitmentDb.tx{db->RecruitmentDb.updateWhere(db,"hr_agent_step_execution",mapOf("state" to "running"),"id=? and state='queued'",listOf(it),RecruitmentDb.system)}}
        val buffer=AgentCallStream();var saved=System.nanoTime();val channels=mutableSetOf<String>()
        fun save(){id?.let{RecruitmentDb.tx{db->val call=RecruitmentDb.row(db,"hr_agent_step_execution",it,"id,state",true)
            if(call["state"] in setOf("queued","running","unknown"))RecruitmentDb.update(db,"hr_agent_step_execution",it,mapOf("streamEvents" to RecruitmentDb.encode(buffer.records()),"outputText" to buffer.text()),RecruitmentDb.system)}}}
        buffer.append(mapOf("type" to "start"));save()
        try{val result=invoke{event->buffer.append(event);val first=event["type"] in setOf("reasoning","content")&&channels.add(event["type"].toString());if(first||System.nanoTime()-saved>2_000_000_000L){save();saved=System.nanoTime()}}
            if(!buffer.done)buffer.append(result.filterKeys{it in setOf("usage","latencyMs","providerReference","truncated")}+("type" to "done"))
            save();return result
        }catch(e:Exception){buffer.append(mapOf("type" to "error","message" to ((e as? com.zz.platform.sd.core.exception.ZZException)?.message?:"流式调用中断，保留已收到的内容")));save();throw e}
    }
    fun finish(id:Long,state:String,result:Map<String,Any?> = emptyMap(),output:Any?=result["output"],message:String?=null,transactionDb:AnylineService<*>?=null){RecruitmentDb.inTransaction(transactionDb){db->
        RecruitmentDb.query(db,"select id from hr_agent_task where tenant_id=? and application_id=? and call_id=? for update",RecruitmentDb.scope+id)
        val call=RecruitmentDb.row(db,"hr_agent_step_execution",id,"id,state",true)
        if(call["state"] !in setOf("queued","running","result_ready"))return@inTransaction
        val changes=mutableMapOf<String,Any?>("state" to state,"finishedAt" to RecruitmentDb.now(),"errorMessage" to message?.take(400))
        if(output is String)changes["outputText"]=output.take(200000) else if(output!=null)changes["output"]=RecruitmentDb.encode(output)
        for(field in listOf("usage","latencyMs","providerReference"))if(result[field]!=null)changes[field]=if(field=="usage")RecruitmentDb.encode(result[field])else result[field]
        RecruitmentDb.update(db,"hr_agent_step_execution",id,changes,RecruitmentDb.system)
        RecruitmentDb.updateWhere(db,"hr_agent_task",mapOf("outcome" to state),"call_id=? and state='completed' and outcome='succeeded'",listOf(id),RecruitmentDb.system)
    }}
    fun failure(id:Long,error:Exception,transactionDb:AnylineService<*>?=null){FailureLog.warn("agent.call.failed",error,"callId" to id);val state=when(error){is java.util.concurrent.CancellationException->"cancelled";is java.io.IOException,is InterruptedException->"unknown";else->if(error is com.zz.platform.sd.core.exception.ZZException&&error.code==503)"blocked"else"failed"};finish(id,state,message=(error as? com.zz.platform.sd.core.exception.ZZException)?.message?:if(state=="cancelled")"调用已停止，收到的回复可能不完整"else"调用未正常结束，请检查模型和网络",transactionDb=transactionDb)}
    private val select="s.id,s.agent_version_id,s.kind,s.source_type,s.source_id,s.source_revision,s.parent_execution_id,s.attempt,s.state,s.provider_reference,s.input::text as input,s.prompt_snapshot,s.output::text as output,s.output_text,s.usage::text as usage,s.latency_ms,s.error_code,s.error_message,s.stream_events::text as stream_events,s.founder_name,s.found_time,s.update_time,s.finished_at,coalesce(s.agent_id,v.agent_id) as agent_id,v.version_no,coalesce(s.model_name,v.model_snapshot->>'name') as model_name"
    private fun decode(row:Map<String,Any?>)=row+mapOf("input" to RecruitmentDb.jsonMap(row["input"]),"output" to RecruitmentDb.jsonMap(row["output"]),"usage" to RecruitmentDb.jsonMap(row["usage"]),"streamEvents" to RecruitmentDb.jsonList(row["streamEvents"]))
    private fun redactMail(row:Map<String,Any?>):Map<String,Any?> = if(row["sourceType"]=="mail_message")row.filterKeys{it !in setOf("input","output","outputText","promptSnapshot","streamEvents","errorMessage","providerReference")}+mapOf("redacted" to true)else row
    fun list(agentId:Long,page:Int=1):Map<String,Any?> {
        RecruitmentDb.row(RecruitmentDb.db(),"hr_agent",agentId,"id")
        val from=" from hr_agent_step_execution s left join hr_agent_version v on v.id=s.agent_version_id and v.tenant_id=s.tenant_id and v.application_id=s.application_id where s.tenant_id=? and s.application_id=? and coalesce(s.agent_id,v.agent_id)=?"
        val count=RecruitmentDb.query("select count(*) as n"+from,RecruitmentDb.scope+agentId).single()["n"].toString().toInt()
        val calls=RecruitmentDb.query("select "+select+from+" order by s.found_time desc,s.id desc limit 20 offset ?",RecruitmentDb.scope+listOf(agentId,(page-1)*20)).map{redactMail(decode(it))}
        return mapOf("datas" to calls,"total" to count,"page" to page,"pageSize" to 20)
    }
    fun application(id:Long):List<Map<String,Any?>> = RecruitmentDb.query("select "+select+" from hr_agent_step_execution s join hr_ai_execution e on e.id=s.parent_execution_id and e.tenant_id=s.tenant_id and e.application_id=s.application_id left join hr_agent_version v on v.id=s.agent_version_id and v.tenant_id=s.tenant_id and v.application_id=s.application_id where s.tenant_id=? and s.application_id=? and e.application_record_id=? and e.kind in ('screen','recommend') order by s.found_time,s.id",RecruitmentDb.scope+id).map{decode(it)-"promptSnapshot"}
    /** Business callers authorize the parent first; source predicates never come from request SQL. */
    fun source(scope:String,id:Long,revision:Int?=null):List<Map<String,Any?>> {
        if(scope!="application")return sourceRecords(scope,id,revision)
        val app=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",id,"candidate_id,snapshot::text as snapshot")
        val assetId=RecruitmentDb.jsonMap(app["snapshot"])["assetId"]?.toString()?.toLongOrNull()
        val parse=assetId?.let{RecruitmentDb.query("select id from hr_resume_parse where tenant_id=? and application_id=? and candidate_id=? and asset_id=?",RecruitmentDb.scope+listOf(JobRules.positiveId(app["candidateId"]),it)).firstOrNull()}
        val records=sourceRecords("application",id)+(parse?.let{sourceRecords("resume",JobRules.positiveId(it["id"]))}?:emptyList())
        return records.distinctBy{it["id"]}.sortedWith(compareByDescending<Map<String,Any?>>{it["foundTime"].toString()}.thenByDescending{it["id"]?.toString()?.toLongOrNull()}).take(20)
    }
    private fun sourceRecords(scope:String,id:Long,revision:Int?=null):List<Map<String,Any?>> {
        val from=" from hr_agent_step_execution s left join hr_agent_version v on v.id=s.agent_version_id and v.tenant_id=s.tenant_id and v.application_id=s.application_id"
        val (join,where)=when(scope){
            "ai_digest"->"" to "s.source_type='ai_digest' and s.source_id=?"
            "agent"->"" to "coalesce(s.agent_id,v.agent_id)=?"
            "resume"->"" to "s.source_type='candidate_resume' and s.source_id=?"+(if(revision!=null)" and s.source_revision=?"else"")
            "application"->" join hr_ai_execution e on e.id=s.parent_execution_id and e.tenant_id=s.tenant_id and e.application_id=s.application_id" to "e.application_record_id=?"
            "interview"->" join hr_ai_execution e on e.id=s.parent_execution_id and e.tenant_id=s.tenant_id and e.application_id=s.application_id" to "e.interview_id=?"
            else->JobRules.fail("调用记录来源无效",400)
        }
        val params=RecruitmentDb.scope+id+(if(scope=="resume"&&revision!=null)listOf(revision)else emptyList())
        val limit=if(scope=="ai_digest")""else" limit 20"
        return RecruitmentDb.query("select "+select+from+join+" where s.tenant_id=? and s.application_id=? and "+where+" order by s.found_time desc,s.id desc"+limit,params).map{decode(it).let{call->if(scope=="agent")redactMail(call) else call-"promptSnapshot"}}
    }
}
