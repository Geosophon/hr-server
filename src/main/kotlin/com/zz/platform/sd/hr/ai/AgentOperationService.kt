package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.noear.solon.Solon
import org.noear.solon.core.event.AppLoadEndEvent
import org.noear.solon.core.event.EventListener
import org.noear.solon.annotation.*
import java.util.UUID
import java.util.concurrent.*

/** Restartable test/publish orchestration. Stable step keys reuse completed model requests. */
object AgentOperationContext {
    private data class Run(val id:Long,var step:Int=0)
    private val current=ThreadLocal<Run>()
    fun id()=current.get()?.id
    fun nextKey()=current.get()?.let{"operation:${it.id}:${++it.step}"}
    fun <T> run(id:Long,block:()->T):T {current.set(Run(id));try{return block()}finally{current.remove()}}
}

// Anyline registers its default service in AppLoadEndEvent at index 0.
@Component(index = 1000)
class AgentOperationService(private val agents:AgentService) : EventListener<AppLoadEndEvent> {
    private val workerScope=Solon.cfg().get("hr.agent-queue.scope","hr")
    private val timers=Executors.newScheduledThreadPool(2){Thread(it,"hr-agent-operations").apply{isDaemon=true}}
    private val workers=ThreadPoolExecutor(8,8,0,TimeUnit.SECONDS,SynchronousQueue(),{Thread(it,"hr-agent-operation").apply{isDaemon=true}},ThreadPoolExecutor.AbortPolicy())
    override fun onEvent(event:AppLoadEndEvent){
        if(!Solon.cfg().getBool("hr.agent-queue.enabled",true))return
        val interval=Solon.cfg().get("hr.agent-operation.interval-seconds","10").toLongOrNull()
        require(interval!=null&&interval>0){"hr.agent-operation.interval-seconds must be a positive integer"}
        timers.scheduleWithFixedDelay({try{runOnce()}catch(e:Exception){FailureLog.warn("agent.operation.poll.failed",e)}},1,interval,TimeUnit.SECONDS)
    }
    @Destroy fun close(){timers.shutdownNow();workers.shutdownNow()}
    fun submit(action:String,input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","requestKey"))
        val id=JobRules.positiveId(input["id"]);val key=RecruitmentRules.text(input,"requestKey",100,true)
        if(action !in setOf("test","publish"))JobRules.fail("操作无效",400)
        return RecruitmentDb.tx{db->
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("agent-operation:$id"))
            val same=RecruitmentDb.query(db,"select id,agent_id,action,input::text as input,state from hr_agent_operation where tenant_id=? and application_id=? and request_key=?",RecruitmentDb.scope+key).firstOrNull()
            if(same!=null){if(same["agentId"].toString()!=id.toString()||same["action"]!=action||RecruitmentDb.jsonMap(same["input"])["expectedRevision"].toString()!=input["expectedRevision"].toString())JobRules.fail("请求标识已被其他操作使用",409);return@tx mapOf("operationId" to same["id"],"state" to same["state"])}
            val agent=agents.row(id,db,true);RecruitmentRules.checkRevision(agent,input,"智能体草稿")
            if(agent["status"]=="disabled")JobRules.fail("智能体已停用",409)
            if(action=="publish"&&agent["publishedRevision"].toString()==agent["revision"].toString())JobRules.fail("当前草稿已经发布",409)
            if(AgentModels.ids(agent).isEmpty())JobRules.fail("请先绑定大模型",400)
            val pending=RecruitmentDb.query(db,"select id,state from hr_agent_operation where tenant_id=? and application_id=? and agent_id=? and state in ('queued','running') order by id limit 1",RecruitmentDb.scope+id).firstOrNull()
            if(pending!=null)JobRules.fail("该智能体已有测试或发布操作，请等待完成后再提交",409)
            val operation=RecruitmentDb.insert(db,"hr_agent_operation",mapOf("workerScope" to workerScope,"agentId" to id,"action" to action,"requestKey" to key,"input" to RecruitmentDb.encode(input.filterKeys{it!="requestKey"}),"state" to "queued"),actor)
            mapOf("operationId" to operation.toString(),"state" to "queued")
        }
    }
    fun list(agentId:Long)=RecruitmentDb.query("select id,action,state,error_message,found_time,finished_at,result::text as result from hr_agent_operation where tenant_id=? and application_id=? and agent_id=? order by found_time desc,id desc limit 20",RecruitmentDb.scope+agentId).map{it+("result" to RecruitmentDb.jsonMap(it["result"]))}
    internal fun runOnce(){
        val candidates=RecruitmentDb.query("select id from hr_agent_operation where tenant_id=? and application_id=? and worker_scope=? and (state='queued' or state='running' and lease_until<=?) order by found_time,id limit 8",RecruitmentDb.scope+listOf(workerScope,RecruitmentDb.now()))
        for(candidate in candidates){if(workers.activeCount>=8)break
            val id=JobRules.positiveId(candidate["id"]);val token=UUID.randomUUID().toString()
            val task=RecruitmentDb.tx{db->val found=RecruitmentDb.query(db,"select id,agent_id,action,state,input::text as input,founder,founder_name,actor_type from hr_agent_operation where tenant_id=? and application_id=? and id=? and worker_scope=? and (state='queued' or state='running' and lease_until<=?) for update skip locked",RecruitmentDb.scope+listOf(id,workerScope,RecruitmentDb.now())).firstOrNull()?:return@tx null
                RecruitmentDb.update(db,"hr_agent_operation",id,mapOf("state" to "running","executionToken" to token,"leaseUntil" to RecruitmentDb.now().plusSeconds(45)),RecruitmentDb.system);found}?:continue
            try{workers.execute{execute(task,token)}}catch(e:RejectedExecutionException){FailureLog.warn("agent.operation.submit.failed",e,"operationId" to id);RecruitmentDb.tx{db->RecruitmentDb.updateWhere(db,"hr_agent_operation",mapOf("state" to "queued","leaseUntil" to null),"id=? and execution_token=? and state='running'",listOf(id,token),RecruitmentDb.system)}}
        }
    }
    private fun execute(task:Map<String,Any?>,token:String){
        val id=JobRules.positiveId(task["id"]);val agentId=JobRules.positiveId(task["agentId"])
        val heartbeat=timers.scheduleAtFixedRate({try{RecruitmentDb.tx{db->RecruitmentDb.updateWhere(db,"hr_agent_operation",mapOf("leaseUntil" to RecruitmentDb.now().plusSeconds(45)),"id=? and state='running' and execution_token=?",listOf(id,token),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_agent",mapOf("testLeaseUntil" to RecruitmentDb.now().plusMinutes(5)),"id=? and test_run_id=? and last_test_state='running'",listOf(agentId,"operation:$id"),RecruitmentDb.system)}}catch(e:Exception){FailureLog.warn("agent.operation.heartbeat.failed",e,"operationId" to id,"agentId" to agentId)}},10,10,TimeUnit.SECONDS)
        try{CandidateHolder.clear();PlatformHolder.clear()
            val actor=RecruitmentDb.Actor(task["founder"].toString().toLong(),task["founderName"].toString(),task["actorType"].toString())
            if(actor.type=="employee")com.zz.platform.sd.hr.security.HrAccess.requireEmployee(actor)
            val result=AgentOperationContext.run(id){if(task["action"]=="publish")agents.publish(RecruitmentDb.jsonMap(task["input"]),actor)else agents.test(RecruitmentDb.jsonMap(task["input"]),actor)}
            val passed=task["action"]=="publish"||result["lastTestState"]=="succeeded"
            finish(id,token,if(passed)"succeeded"else"failed",result,result["testErrorMessage"]?.toString())
        }catch(e:Exception){FailureLog.warn("agent.operation.execute.failed",e,"operationId" to id,"agentId" to agentId,"action" to task["action"]);try{
            val published=task["action"]=="publish"&&RecruitmentDb.query("select id from hr_agent_version where tenant_id=? and application_id=? and agent_id=? and operation_id=?",RecruitmentDb.scope+listOf(agentId,id)).isNotEmpty()
            if(published)finish(id,token,"succeeded",agents.row(agentId).filterKeys{it !in setOf("testRunId","testLeaseUntil")},null)
            else if(e is ZZException&&e.code==500)RecruitmentDb.tx{db->RecruitmentDb.updateWhere(db,"hr_agent_operation",mapOf("leaseUntil" to RecruitmentDb.now().plusSeconds(30),"errorMessage" to "结果保存暂未完成，稍后自动恢复"),"id=? and execution_token=? and state='running'",listOf(id,token),RecruitmentDb.system)}
            else finish(id,token,"failed",emptyMap(),(e as? ZZException)?.message?:"测试或发布未正常完成，请查看调用记录")
        }catch(persist:Exception){FailureLog.error("agent.operation.finish.failed",persist,"operationId" to id,"agentId" to agentId)}}
        finally{heartbeat.cancel(false);CandidateHolder.clear();PlatformHolder.clear()}
    }
    private fun finish(id:Long,token:String,state:String,result:Map<String,Any?>,message:String?) {RecruitmentDb.tx{db->RecruitmentDb.updateWhere(db,"hr_agent_operation",mapOf("state" to state,"result" to RecruitmentDb.encode(result),"errorMessage" to message?.take(400),"finishedAt" to RecruitmentDb.now(),"leaseUntil" to null),"id=? and execution_token=? and state='running'",listOf(id,token),RecruitmentDb.system)}}
}
