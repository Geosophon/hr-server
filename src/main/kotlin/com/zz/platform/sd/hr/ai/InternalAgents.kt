package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.recruitment.RecruitmentRules
import org.noear.solon.annotation.Component
import org.anyline.service.AnylineService

/** New digital interviews call report directly; score/review remain for legacy execution history. */
@Component
class InternalAgents(private val agents:AgentService,private val models:ModelService,private val calls:AgentCallService,private val router:AgentModelRouter){
    private fun kinds(kind:String)=if(kind=="score")listOf(kind,"review")else listOf(kind)
    fun pin(kind:String,db:AnylineService<*> = RecruitmentDb.db()):Map<String,Any?> {
        val versions=kinds(kind).associateWith{agents.current(it,db)?.get("id")}
        return mapOf("provider" to "internal","versions" to versions,"contractVersion" to "hr-ai-v1")
    }
    fun ready(kind:String)=kinds(kind).all{agents.ready(it)}
    fun bound(payload:Map<String,Any?>,kind:String):Boolean {
        val binding=payload["agentBinding"] as? Map<*,*>?:return false
        val versions=binding["versions"] as? Map<*,*>?:return false
        return binding["provider"]=="internal" && kinds(kind).all{versions[it]!=null}
    }
    private fun active(task:Map<String,Any?>):Boolean {
        val id=JobRules.positiveId(task["id"])
        val parent=RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",id,"id,kind,state,attempts,source_revision,application_record_id")
        if(parent["state"] !in setOf("running","unknown") || parent["attempts"].toString().toInt()!=task["attempts"].toString().toInt()+1)return false
        val appId=parent["applicationRecordId"]?.let{JobRules.positiveId(it)}?:return false
        val app=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",appId,com.zz.platform.sd.hr.recruitment.ApplicationService.AI_STATE_COLUMNS)
        return RecruitmentRules.canRunAi(app["state"],parent["kind"],app["latestConclusion"]) && app["revision"].toString()==parent["sourceRevision"].toString()
    }
    fun run(task:Map<String,Any?>):Map<String,Any?> {
        val input=RecruitmentDb.jsonMap(task["payload"]);val kind=task["kind"].toString()
        if(!bound(input,kind))JobRules.fail("任务没有已发布的内部智能体版本，请配置后明确重试",503)
        val versions=RecruitmentDb.jsonMap((input["agentBinding"] as Map<*,*>)["versions"])
        val clean=input.filterKeys{it!="agentBinding"}
        val produced=step(task,kind,JobRules.positiveId(versions[kind],"智能体版本"),clean)
        if(kind!="score")return produced
        val report=produced["report"] as? Map<*,*>?:JobRules.fail("智能体没有报告",502)
        val refs=AgentContracts.evidenceIds(kind,clean).toList()
        val review=step(task,"review",JobRules.positiveId(versions["review"],"复核智能体版本"),mapOf("report" to report,"allowedEvidence" to refs,"job" to clean["job"],"rubric" to clean["rubric"]))
        return produced+mapOf("review" to review,"requiresHumanReview" to true)
    }
    private fun step(task:Map<String,Any?>,kind:String,versionId:Long,input:Map<String,Any?>):Map<String,Any?> {
        if(!active(task))JobRules.fail("申请或执行尝试已变化，停止后续智能体调用",409)
        val prepared=AgentContracts.prepareInput(kind,input)
        val parentId=JobRules.positiveId(task["id"]);val attempt=task["attempts"].toString().toInt()+1
        val cached=RecruitmentDb.query("select id,state,agent_version_id,output::text as output from hr_agent_step_execution where tenant_id=? and application_id=? and parent_execution_id=? and kind=? and attempt=?",RecruitmentDb.scope+listOf(parentId,kind,attempt)).firstOrNull()
        if(cached!=null){
            if(cached["agentVersionId"].toString()!=versionId.toString())JobRules.fail("此步骤已有不同版本的执行，不能重复调用",409)
            if(cached["state"] in setOf("unknown","timeout"))JobRules.fail("此步骤结果未知，须先核对，不能重复调用",504)
            if(cached["state"] !in setOf("succeeded","queued","running","result_ready"))JobRules.fail("此步骤已结束，请从业务入口明确发起新尝试",if(cached["state"]=="blocked")503 else 502)
            if(cached["state"]=="succeeded")return AgentContracts.validate(kind,RecruitmentDb.jsonMap(cached["output"]),prepared)
        }
        val version=RecruitmentDb.row(RecruitmentDb.db(),"hr_agent_version",versionId,"id,agent_id,kind,prompt,model_snapshot::text as model_snapshot,model_snapshots::text as model_snapshots,contract_version")
        if(version["kind"]!=kind||version["contractVersion"]!="hr-ai-v1")JobRules.fail("绑定版本用途或协议不匹配",503)
        val current=agents.row(JobRules.positiveId(version["agentId"]))
        if(current["status"]!="published")JobRules.fail("绑定智能体已停用或尚未发布",503)
        val prompt=AgentContracts.instructions(kind,version["prompt"].toString())
        val model=router.published(version,"application:$parentId:$kind:$attempt")
        val id=calls.start(JobRules.positiveId(version["agentId"]),versionId,kind,"application",JobRules.positiveId(task["applicationRecordId"]),task["sourceRevision"].toString().toInt(),attempt,parentId,prompt,prepared,model)
        try {
            val result=calls.execute(id,model,prompt,prepared)
            val output=AgentContracts.validateFresh(kind,RecruitmentDb.jsonMap(result["output"]),prepared)
            val valid=active(task)
            calls.finish(id,if(valid)"succeeded"else"stale_result",result,output)
            if(!valid)JobRules.fail("申请已变化，旧结果只留调用事实",409)
            return output
        } catch(e:Exception){
            calls.failure(id,e)
            throw e
        }
    }
}
