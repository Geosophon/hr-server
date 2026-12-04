package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import java.util.UUID

/** All instances serialize short capacity decisions in the trusted business scope. */
@Component
class AgentCapacityService {
    fun lock(db:AnylineService<*>) {
        RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("${RecruitmentDb.scope.joinToString(":")}:ai-capacity"))
    }
    fun acquire(db:AnylineService<*>,modelId:Long,agentId:Long?,taskId:Long?,token:String,seconds:Int):Boolean {
        lock(db)
        val model=RecruitmentDb.row(db,"hr_llm_model",modelId,"id,status,concurrency_limit")
        if(model["status"]!="enabled")JobRules.fail("绑定模型已停用",503)
        val modelCount=count(db,"model_id",modelId)
        if(modelCount>=model["concurrencyLimit"].toString().toInt())return false
        if(agentId!=null){
            val agent=RecruitmentDb.row(db,"hr_agent",agentId,"id,status,concurrency_limit")
            if(agent["status"]=="disabled")JobRules.fail("智能体已停用",503)
            if(count(db,"agent_id",agentId)>=agent["concurrencyLimit"].toString().toInt())return false
        }
        RecruitmentDb.insert(db,"hr_ai_capacity_lease",mapOf("modelId" to modelId,"agentId" to agentId,"taskId" to taskId,"executionToken" to token,"state" to "running","leaseUntil" to RecruitmentDb.now().plusSeconds(seconds.toLong())),RecruitmentDb.system)
        return true
    }
    private fun count(db:AnylineService<*>,column:String,id:Long)=RecruitmentDb.query(db,"select count(*) as n from hr_ai_capacity_lease where tenant_id=? and application_id=? and $column=? and state='running'",RecruitmentDb.scope+id).single()["n"].toString().toInt()
    fun release(db:AnylineService<*>,token:String) {
        RecruitmentDb.updateWhere(db,"hr_ai_capacity_lease",mapOf("state" to "completed","finishedAt" to RecruitmentDb.now()),"execution_token=? and state='running'",listOf(token),RecruitmentDb.system)
    }
    /** Connection probes participate in model capacity even though they have no agent. */
    fun <T> probe(model:Map<String,Any?>,invoke:()->T):T {
        val id=JobRules.positiveId(model["id"],"模型");val token=UUID.randomUUID().toString()
        val seconds=LlmTimeouts.leaseSeconds(model)
        val deadline=System.nanoTime()+300_000_000_000L
        while(!RecruitmentDb.tx{acquire(it,id,null,null,token,seconds)}){
            if(System.nanoTime()>deadline)JobRules.fail("模型连接测试等待容量超时，请稍后重试",408)
            Thread.sleep(250)
        }
        try{return invoke()}finally{RecruitmentDb.tx{release(it,token)}}
    }
}
