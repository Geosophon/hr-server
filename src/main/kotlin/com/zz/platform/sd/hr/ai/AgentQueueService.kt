package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.CandidateHolder
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.recruitment.RecruitmentRules
import org.anyline.service.AnylineService
import org.noear.solon.Solon
import org.noear.solon.core.event.AppLoadEndEvent
import org.noear.solon.core.event.EventListener
import org.noear.solon.annotation.*
import java.util.UUID
import java.util.concurrent.*

/** Durable rendered model requests, including bounded PDF/image data; never exposes request_body. */
// Anyline registers its default service in AppLoadEndEvent at index 0.
@Component(index = 1000)
class AgentQueueService(private val gateway:LlmGateway,private val capacity:AgentCapacityService) : EventListener<AppLoadEndEvent> {
    private val workerScope=Solon.cfg().get("hr.agent-queue.scope","hr")
    private val clock=Executors.newSingleThreadScheduledExecutor{Thread(it,"hr-agent-queue").apply{isDaemon=true}}
    private val workerLimit=Solon.cfg().getInt("hr.agent-queue.workers",16).coerceIn(1,128)
    private val workers=ThreadPoolExecutor(workerLimit,workerLimit,0,TimeUnit.SECONDS,SynchronousQueue(),{Thread(it,"hr-agent-call").apply{isDaemon=true}},ThreadPoolExecutor.AbortPolicy())
    private val active=ConcurrentHashMap<String,FutureTask<Unit>>()
    private val running=java.util.concurrent.atomic.AtomicBoolean(false)
    override fun onEvent(event:AppLoadEndEvent){
        if(!Solon.cfg().getBool("hr.agent-queue.enabled",true))return
        val interval=Solon.cfg().get("hr.agent-queue.interval-seconds","5").toLongOrNull()
        require(interval!=null&&interval>0){"hr.agent-queue.interval-seconds must be a positive integer"}
        clock.scheduleWithFixedDelay({try{runOnce()}catch(e:Exception){FailureLog.warn("agent.queue.poll.failed",e)}},1,interval,TimeUnit.SECONDS)
    }
    @Destroy fun close(){clock.shutdownNow();workers.shutdownNow()}
    fun enqueue(callId:Long,model:Map<String,Any?>,body:Map<String,Any?>,preview:Boolean=false,retryOf:Long?=null,transactionDb:AnylineService<*>?=null,executeBefore:java.time.LocalDateTime?=null):Long=RecruitmentDb.inTransaction(transactionDb){db->
        val call=RecruitmentDb.row(db,"hr_agent_step_execution",callId,"id,agent_id,state",true)
        val old=RecruitmentDb.query(db,"select id from hr_agent_task where tenant_id=? and application_id=? and call_id=?",RecruitmentDb.scope+callId).firstOrNull()
        if(old!=null)return@inTransaction JobRules.positiveId(old["id"])
        if(call["state"]!="queued")JobRules.fail("调用已结束，不能重复入队",409)
        RecruitmentDb.insert(db,"hr_agent_task",mapOf("workerScope" to workerScope,"callId" to callId,"agentId" to JobRules.positiveId(call["agentId"]),"modelId" to JobRules.positiveId(model["id"]),"modelSnapshot" to RecruitmentDb.encode(model),"requestBody" to RecruitmentDb.encode(body),"preview" to preview,"state" to "queued","availableAt" to RecruitmentDb.now(),"retryOf" to retryOf)+(executeBefore?.let{mapOf("executeBefore" to it)}?:emptyMap()),RecruitmentDb.system)
    }
    private fun row(id:Long,db:AnylineService<*> = RecruitmentDb.db(),lock:Boolean=false)=RecruitmentDb.row(db,"hr_agent_task",id,"id,call_id,agent_id,model_id,state,outcome,execution_token,lease_until,result::text as result,error_message,revision",lock)
    fun summary(agentId:Long):Map<String,Any?> =RecruitmentDb.query("select count(*) filter(where state='queued')::int as queued_count,count(*) filter(where state='running')::int as running_count,count(*) filter(where state='completed' and outcome<>'succeeded')::int as failed_count from hr_agent_task where tenant_id=? and application_id=? and agent_id=?",RecruitmentDb.scope+agentId).single()
    fun list(agentId:Long,page:Int=1,state:String?=null):Map<String,Any?> {
        val params=RecruitmentDb.scope+agentId+(state?.let{listOf(it)}?:emptyList())
        val from=" from hr_agent_task t join hr_agent_step_execution s on s.id=t.call_id and s.tenant_id=t.tenant_id and s.application_id=t.application_id where t.tenant_id=? and t.application_id=? and t.agent_id=?"+(if(state==null)""else" and t.state=?")
        val total=RecruitmentDb.query("select count(*) as n$from",params).single()["n"].toString().toInt()
        return summary(agentId)+mapOf("datas" to RecruitmentDb.query("select t.id,t.call_id,t.state,t.outcome,t.error_message,t.found_time,t.finished_at,t.revision,t.retry_of,t.reconciliation::text as reconciliation,s.source_type,s.kind$from order by t.found_time desc,t.id desc limit 20 offset ?",params+(page-1)*20).map{if(it["sourceType"]=="mail_message")it-"reconciliation"-"errorMessage" else it+("reconciliation" to RecruitmentDb.jsonMap(it["reconciliation"]))},"total" to total,"page" to page,"pageSize" to 20)

    }
    fun runOnce() {
        if(!running.compareAndSet(false,true))return
        try {
            reap()
            // Scan a bounded set per agent, so one agent with a large backlog cannot starve others.
            val candidates=RecruitmentDb.query("select id from (select id,found_time,row_number() over(partition by agent_id order by available_at,id) as pos from hr_agent_task where tenant_id=? and application_id=? and worker_scope=? and state='queued' and available_at<=?) q where pos<=16 order by pos,found_time,id limit 128",RecruitmentDb.scope+listOf(workerScope,RecruitmentDb.now()))
            for(candidate in candidates){
                if(workers.activeCount>=workerLimit)break
                val task=claim(JobRules.positiveId(candidate["id"]))?:continue
                val token=task["executionToken"].toString()
                val future=FutureTask<Unit>{try{withContext{execute(task)}}catch(e:Exception){FailureLog.error("agent.queue.worker.failed",e,"taskId" to task["id"],"callId" to task["callId"])};Unit}
                active[token]=future
                try{workers.execute(future)}catch(e:RejectedExecutionException){FailureLog.warn("agent.queue.submit.failed",e,"taskId" to task["id"],"callId" to task["callId"]);active.remove(token);RecruitmentDb.tx{db->val current=row(JobRules.positiveId(task["id"]),db,true);if(current["state"]=="running"&&current["executionToken"]==token){capacity.release(db,token);RecruitmentDb.update(db,"hr_agent_task",JobRules.positiveId(task["id"]),mapOf("state" to "queued","executionToken" to null,"leaseUntil" to null),RecruitmentDb.system);RecruitmentDb.update(db,"hr_agent_step_execution",JobRules.positiveId(task["callId"]),mapOf("state" to "queued"),RecruitmentDb.system)}}}
            }
        }finally{running.set(false)}
    }
    fun claim(id:Long):Map<String,Any?>?=RecruitmentDb.tx{db->
        capacity.lock(db)
        val task=RecruitmentDb.query(db,"select id,call_id,agent_id,model_id,state,preview,request_body::text as request_body,model_snapshot::text as model_snapshot from hr_agent_task where tenant_id=? and application_id=? and id=? and worker_scope=? and state='queued' and available_at<=? for update skip locked",RecruitmentDb.scope+listOf(id,workerScope,RecruitmentDb.now())).firstOrNull()?:return@tx null
        val model=RecruitmentDb.jsonMap(task["modelSnapshot"])
        val call=RecruitmentDb.row(db,"hr_agent_step_execution",JobRules.positiveId(task["callId"]),"id,source_type,source_id,source_revision,parent_execution_id,attempt,founder,input::text as input")
        if(call["sourceType"]==ScreeningEvolutionState.SOURCE){
            val source=ScreeningEvolutionState.source(db,call["sourceId"])
            if(source==null||!ScreeningEvolutionState.current(source,call["id"])){
                end(db,task,"stale_result",message="初筛复盘来源或配置已变化");return@tx null
            }
            val config=RecruitmentDb.jsonMap(source["config"])
            val now=ScreeningEvolutionRules.now()
            if(!ScreeningEvolutionRules.inWindow(config,now)||ScreeningEvolutionRules.windowEnd(config,now)<=now.plusSeconds(10)){
                val available=ScreeningEvolutionRules.nextWindow(config,now.plusSeconds(10))
                RecruitmentDb.update(db,"hr_agent_task",id,mapOf("availableAt" to available),RecruitmentDb.system)
                return@tx null
            }
            val deadline=ScreeningEvolutionRules.windowEnd(config,now).minusSeconds(5)
            RecruitmentDb.update(db,"hr_agent_task",id,mapOf("executeBefore" to deadline),RecruitmentDb.system)
        }
        val valid=when(call["sourceType"]){
            "ai_digest"->com.zz.platform.sd.hr.digest.AiDigestService.sourceCurrent(db,call)
            "mail_message"->com.zz.platform.sd.hr.mail.MailAccess.sourceCurrent(db,call)
            "application"->{val parent=RecruitmentDb.row(db,"hr_ai_execution",JobRules.positiveId(call["parentExecutionId"]),"kind,state,attempts,application_record_id,source_revision");val app=RecruitmentDb.row(db,"hr_application",JobRules.positiveId(parent["applicationRecordId"]),com.zz.platform.sd.hr.recruitment.ApplicationService.AI_STATE_COLUMNS);parent["state"] in setOf("running","unknown")&&parent["attempts"].toString()==call["attempt"].toString()&&app["revision"].toString()==call["sourceRevision"].toString()&&RecruitmentRules.canRunAi(app["state"],parent["kind"],app["latestConclusion"])}
            "candidate_resume"->{val parent=RecruitmentDb.row(db,"hr_resume_parse",JobRules.positiveId(call["sourceId"]),"state,revision,attempts");parent["state"] in setOf("running","unknown")&&parent["revision"].toString()==call["sourceRevision"].toString()&&parent["attempts"].toString()==call["attempt"].toString()}
            "evaluation_report"->com.zz.platform.sd.hr.recruitment.EvaluationReportState.current(db,call)
            "interview_questions"->com.zz.platform.sd.hr.interviewer.InterviewQuestionService.sourceCurrent(db,call)
            else->true
        }
        if(!valid){end(db,task,"stale_result",message="来源业务或尝试已变化，旧请求停止执行");return@tx null}
        val current=RecruitmentDb.row(db,"hr_llm_model",JobRules.positiveId(task["modelId"]),"id,status,credential_ref,authentication")
        val agent=RecruitmentDb.row(db,"hr_agent",JobRules.positiveId(task["agentId"]),"id,status")
        if(current["status"]!="enabled"||agent["status"]=="disabled"){end(db,task,"blocked",message="智能体或模型已停用，请启用后从原入口重新发起");return@tx null}
        if(current["credentialRef"]!=model["credentialRef"]||current["authentication"]!=model["authentication"]){end(db,task,"blocked",message="此请求入队后模型密钥或鉴权已更新，请从原入口重新发起；新调用会自动使用当前模型配置");return@tx null}
        val token=UUID.randomUUID().toString();val seconds=LlmTimeouts.leaseSeconds(model)
        if(!capacity.acquire(db,JobRules.positiveId(task["modelId"]),JobRules.positiveId(task["agentId"]),id,token,seconds))return@tx null
        RecruitmentDb.update(db,"hr_agent_task",id,mapOf("state" to "running","executionToken" to token,"leaseUntil" to RecruitmentDb.now().plusSeconds(seconds.toLong())),RecruitmentDb.system)
        RecruitmentDb.update(db,"hr_agent_step_execution",JobRules.positiveId(task["callId"]),mapOf("state" to "running"),RecruitmentDb.system)
        val evolution=if(call["sourceType"]==ScreeningEvolutionState.SOURCE)mapOf("evolutionProbeId" to call["sourceId"],"executeBefore" to RecruitmentDb.row(db,"hr_agent_task",id,"execute_before")["executeBefore"])else emptyMap()
        task+mapOf("executionToken" to token)+evolution
    }
    private fun execute(task:Map<String,Any?>) {
        val id=JobRules.positiveId(task["id"]);val token=task["executionToken"].toString();val buffer=AgentCallStream();var saved=0L;var checkedAt=0L;var stopped=false
        fun save(){RecruitmentDb.tx{db->val current=row(id,db,true);if(current["state"]=="running"&&current["executionToken"]==token)RecruitmentDb.update(db,"hr_agent_step_execution",JobRules.positiveId(task["callId"]),mapOf("streamEvents" to RecruitmentDb.encode(buffer.records()),"outputText" to buffer.text()),RecruitmentDb.system)}}
        try{
            if(task["evolutionProbeId"]!=null&&!ScreeningEvolutionState.allowed(task["evolutionProbeId"],task["callId"]))throw CancellationException("复盘已离开夜间窗口或来源已变化")
            buffer.append(mapOf("type" to "start"));save()
            val result=gateway.executeQueued(RecruitmentDb.jsonMap(task["modelSnapshot"]),RecruitmentDb.jsonMap(task["requestBody"]),task["preview"]==true,{event->
                buffer.append(event);val now=System.nanoTime();if(now-saved>250_000_000L){save();saved=now}
            },{
                val now=System.nanoTime()
                if(now-checkedAt>1_000_000_000L){checkedAt=now;val current=row(id);stopped=current["state"]!="running"||current["executionToken"]!=token||(task["evolutionProbeId"]!=null&&!ScreeningEvolutionState.allowed(task["evolutionProbeId"],task["callId"]))}
                stopped||(task["executeBefore"]!=null&&ScreeningEvolutionRules.now()>=RecruitmentDb.instant(task["executeBefore"]))||Thread.currentThread().isInterrupted||active[token]?.isCancelled==true
            })
            if(!buffer.done)buffer.append(result+("type" to "done"));save()
            RecruitmentDb.tx{db->val current=row(id,db,true);if(current["state"]=="running"&&current["executionToken"]==token)end(db,current,if(result["truncated"]==true)"incomplete"else"succeeded",result)}
        }catch(e:Exception){
            FailureLog.warn("agent.queue.execute.failed",e,"taskId" to id,"callId" to task["callId"],"modelId" to task["modelId"])
            val outcome=AgentQueueRules.outcome(e);val message=(e as? ZZException)?.message?:(e as? LlmStreamTimeoutException)?.message?:when(outcome){"timeout"->"模型调用超时";"cancelled"->"执行已停止";else->"模型调用未正常结束，已保留收到的内容"}
            buffer.append(mapOf("type" to "error","message" to message))
            try{save();RecruitmentDb.tx{db->val current=row(id,db,true);if(current["state"]=="running"&&current["executionToken"]==token)end(db,current,outcome,message=message)}}catch(persist:Exception){FailureLog.error("agent.queue.finish.failed",persist,"taskId" to id,"callId" to task["callId"])}
        }finally{active.remove(token)}
    }
    private fun end(db:AnylineService<*>,task:Map<String,Any?>,outcome:String,result:Map<String,Any?>?=null,message:String?=null) {
        if(task["state"]=="completed")return
        val token=task["executionToken"]?.toString();token?.let{capacity.release(db,it)}
        RecruitmentDb.update(db,"hr_agent_task",JobRules.positiveId(task["id"]),mapOf("state" to "completed","outcome" to outcome,"result" to result?.let{RecruitmentDb.encode(it)},"errorMessage" to message?.take(400),"finishedAt" to RecruitmentDb.now(),"leaseUntil" to null,"revision" to task["revision"]?.toString()?.toInt()?.plus(1).let{it?:2}),RecruitmentDb.system)
        val changes=mutableMapOf<String,Any?>("state" to if(outcome=="succeeded"&&RecruitmentDb.row(db,"hr_agent_step_execution",JobRules.positiveId(task["callId"]),"source_type")["sourceType"]!="agent_debug")"result_ready"else outcome,"finishedAt" to RecruitmentDb.now(),"errorMessage" to message?.take(400))
        if(result!=null){for(key in listOf("usage","latencyMs","providerReference"))if(result[key]!=null)changes[key]=if(key=="usage")RecruitmentDb.encode(result[key])else result[key];val output=result["output"];if(output is String)changes["outputText"]=output else changes["output"]=RecruitmentDb.encode(output)}
        RecruitmentDb.update(db,"hr_agent_step_execution",JobRules.positiveId(task["callId"]),changes,RecruitmentDb.system)
    }
    fun reap() {
        val due=RecruitmentDb.query("select id,execution_token from hr_agent_task where tenant_id=? and application_id=? and worker_scope=? and state='running' and lease_until<=? order by lease_until limit 100",RecruitmentDb.scope+listOf(workerScope,RecruitmentDb.now()))
        for(task in due){val token=task["executionToken"].toString();val local=active[token];RecruitmentDb.tx{db->val current=row(JobRules.positiveId(task["id"]),db,true);if(current["state"]=="running"&&current["executionToken"]==token&&RecruitmentDb.instant(current["leaseUntil"])<=RecruitmentDb.now())end(db,current,if(local!=null)"timeout"else"unknown",message=if(local!=null)"执行超时，已释放并发名额"else"执行进程中断，结果未知，已释放并发名额")};local?.cancel(true)}
        RecruitmentDb.tx{db->RecruitmentDb.updateWhere(db,"hr_ai_capacity_lease",mapOf("state" to "completed","finishedAt" to RecruitmentDb.now()),"task_id is null and state='running' and lease_until<=?",listOf(RecruitmentDb.now()),RecruitmentDb.system)}
    }
    fun cancel(id:Long,revision:Int) {val token=RecruitmentDb.tx{db->val task=row(id,db,true);if(task["revision"].toString()!=revision.toString())JobRules.fail("任务已变化，请刷新",409);if(task["state"]=="completed")return@tx null;end(db,task,"cancelled",message="管理员明确停止执行");task["executionToken"]?.toString()};token?.let{active[it]?.cancel(true)}}
    fun taskAgent(id:Long)=JobRules.positiveId(row(id)["agentId"])
    fun reconcile(input:Map<String,Any?>,actor:RecruitmentDb.Actor) {RecruitmentDb.tx{db->
        val id=JobRules.positiveId(input["id"]);val task=row(id,db,true)
        if(task["state"]!="completed"||task["revision"].toString()!=input["revision"].toString())JobRules.fail("任务尚未结束或已经变化",409)
        val note=RecruitmentRules.text(input,"note",1000,true)
        if(input["safeToRetry"] !is Boolean)JobRules.fail("请明确核对后是否可重试",400)
        RecruitmentDb.update(db,"hr_agent_task",id,mapOf("reconciliation" to RecruitmentDb.encode(mapOf("note" to note,"safeToRetry" to input["safeToRetry"],"actorId" to actor.id.toString(),"at" to RecruitmentDb.now().toString()+"Z")),"revision" to task["revision"].toString().toInt()+1),actor)
    }}
    fun retry(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> =RecruitmentDb.tx{db->
        val id=JobRules.positiveId(input["id"]);val task=row(id,db,true)
        val key=RecruitmentRules.text(input,"requestKey",100,true)
        val call=RecruitmentDb.row(db,"hr_agent_step_execution",JobRules.positiveId(task["callId"]),"id,agent_id,kind,source_type,source_id,source_revision,prompt_snapshot,input::text as input,attempt")
        if(call["sourceType"]!="agent_debug")JobRules.fail("业务任务或发布校验请从原业务页面重新发起，避免绕过业务版本校验",409)
        val same=RecruitmentDb.query(db,"select t.id,t.state from hr_agent_task t join hr_agent_step_execution s on s.id=t.call_id where t.tenant_id=? and t.application_id=? and s.idempotency_key=?",RecruitmentDb.scope+"retry:$id:$key").firstOrNull()
        if(same!=null)return@tx mapOf("taskId" to same["id"],"state" to same["state"])
        if(task["state"]!="completed"||task["revision"].toString()!=input["revision"].toString()||task["outcome"]=="succeeded")JobRules.fail("当前任务不能重试，请刷新",409)
        val payload=RecruitmentDb.row(db,"hr_agent_task",id,"request_body::text as request_body,model_snapshot::text as model_snapshot,preview,reconciliation::text as reconciliation")
        if(task["outcome"] in setOf("unknown","timeout")&&RecruitmentDb.jsonMap(payload["reconciliation"])["safeToRetry"]!=true)JobRules.fail("超时或未知结果请先核对并确认可重试",409)
        val nextCall=RecruitmentDb.insert(db,"hr_agent_step_execution",mapOf("agentId" to JobRules.positiveId(call["agentId"]),"kind" to call["kind"],"sourceType" to call["sourceType"],"sourceId" to JobRules.positiveId(call["sourceId"]),"sourceRevision" to call["sourceRevision"].toString().toInt(),"promptSnapshot" to call["promptSnapshot"],"input" to call["input"],"attempt" to call["attempt"].toString().toInt()+1,"state" to "queued","idempotencyKey" to "retry:$id:$key"),actor)
        val next=RecruitmentDb.insert(db,"hr_agent_task",mapOf("workerScope" to workerScope,"callId" to nextCall,"agentId" to JobRules.positiveId(task["agentId"]),"modelId" to JobRules.positiveId(task["modelId"]),"requestBody" to payload["requestBody"],"modelSnapshot" to payload["modelSnapshot"],"preview" to payload["preview"],"state" to "queued","availableAt" to RecruitmentDb.now(),"retryOf" to id),actor)
        mapOf("taskId" to next.toString(),"state" to "queued")
    }
    fun await(callId:Long,emit:((Map<String,Any?>)->Unit)?=null,detached:()->Boolean={false}):Map<String,Any?> {
        val frames=mutableMapOf<Int,String>();var lastState:String?=null;var heartbeatAt=0L
        while(true){
            if(detached())throw CancellationException("subscription detached")
            val task=RecruitmentDb.query("select id,state,outcome,result::text as result,error_message from hr_agent_task where tenant_id=? and application_id=? and call_id=?",RecruitmentDb.scope+callId).single()
            if(task["state"].toString()!=lastState){emit?.invoke(mapOf("type" to "metadata","queueState" to task["state"],"taskId" to task["id"],"callId" to callId));lastState=task["state"].toString()}
            if(emit!=null){val call=RecruitmentDb.row(RecruitmentDb.db(),"hr_agent_step_execution",callId,"stream_events::text as stream_events");for(frame in RecruitmentDb.jsonList(call["streamEvents"])){if(detached())throw CancellationException("subscription detached");val seq=frame["sequence"].toString().toInt();val type=frame["type"];if(type=="done")continue;val text=frame["text"]?.toString().orEmpty();val old=frames[seq];if(old==null)emit(frame)else if(text!=old&&type in setOf("content","reasoning"))emit(frame+("text" to text.removePrefix(old)));frames[seq]=text}}
            if(task["state"]=="completed"){
                if(task["outcome"] in setOf("succeeded","incomplete"))return RecruitmentDb.jsonMap(task["result"])
                throw ZZException(when(task["outcome"]){"timeout"->408;"unknown"->504;"blocked"->503;else->502},task["errorMessage"]?.toString()?:"智能体执行结束：${task["outcome"]}")
            }
            // Parent leases describe active orchestration, not time spent waiting for capacity.
            if(System.nanoTime()-heartbeatAt>5_000_000_000L){heartbeatAt=System.nanoTime();RecruitmentDb.tx{db->val call=RecruitmentDb.row(db,"hr_agent_step_execution",callId,"source_type,source_id,parent_execution_id")
                call["parentExecutionId"]?.let{RecruitmentDb.updateWhere(db,"hr_ai_execution",mapOf("leaseUntil" to RecruitmentDb.now().plusMinutes(10)),"id=? and state='running'",listOf(JobRules.positiveId(it)),RecruitmentDb.system)}
                if(call["sourceType"]=="candidate_resume")RecruitmentDb.updateWhere(db,"hr_resume_parse",mapOf("leaseUntil" to RecruitmentDb.now().plusMinutes(5)),"id=? and state='running'",listOf(JobRules.positiveId(call["sourceId"])),RecruitmentDb.system)}}
            Thread.sleep(500)
        }
    }
    private fun withContext(block:()->Unit){try{CandidateHolder.clear();PlatformHolder.clear();block()}finally{CandidateHolder.clear();PlatformHolder.clear()}}
}

object AgentQueueRules {
    fun outcome(error:Exception)=when(error){is java.net.http.HttpTimeoutException,is TimeoutException->"timeout";is CancellationException->"cancelled";is InterruptedException->"unknown";is java.io.IOException->"unknown";is ZZException->if(error.code==503)"blocked"else"failed";else->"failed"}
}
