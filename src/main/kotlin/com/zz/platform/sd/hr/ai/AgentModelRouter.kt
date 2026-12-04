package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.noear.solon.annotation.Component
import org.anyline.service.AnylineService
import java.security.MessageDigest

/** A database cursor is shared across workers. A durable choice pins idempotent requests. */
@Component
class AgentModelRouter(private val models:ModelService) {
    fun select(agentId:Long,pool:List<Map<String,Any?>>,requestKey:String,versionId:Long?=null,transactionDb:AnylineService<*>?=null,compatible:(Map<String,Any?>)->Boolean={true}):Map<String,Any?> {
        if(requestKey.length !in 1..200)JobRules.fail("模型分发请求标识无效",400)
        val signature=MessageDigest.getInstance("SHA-256").digest(RecruitmentDb.encode(pool.map{listOf(it["id"].toString(),it["revision"].toString())}).toByteArray()).joinToString(""){"%02x".format(it)}
        return RecruitmentDb.inTransaction(transactionDb){db->
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("${RecruitmentDb.scope.joinToString(":")}:model-route:$requestKey"))
            val previous=RecruitmentDb.query(db,"select agent_id,agent_version_id,pool_signature,model_snapshot::text as model_snapshot from hr_agent_model_selection where tenant_id=? and application_id=? and request_key=?",RecruitmentDb.scope+requestKey).firstOrNull()
            if(previous!=null){
                if(previous["agentId"].toString()!=agentId.toString()||previous["agentVersionId"]?.toString()!=versionId?.toString()||previous["poolSignature"]!=signature)JobRules.fail("此请求的智能体或绑定模型已变化，请重新发起",409)
                return@inTransaction RecruitmentDb.jsonMap(previous["modelSnapshot"])
            }
            val agent=RecruitmentDb.row(db,"hr_agent",agentId,"id,status,model_cursor",true)
            if(agent["status"]=="disabled")JobRules.fail("智能体已停用",503)
            // Check the durable selection first: restoring a request must never switch its model or credentials.
            // Version snapshots remain the binding/validation baseline, not a frozen connection configuration.
            val currentPool=if(versionId==null)pool else models.currentBindings(pool,db)
            val index=AgentModels.next(currentPool.size,agent["modelCursor"].toString().toLong()){i->compatible(currentPool[i])&&models.snapshotReady(currentPool[i])}
            val selected=currentPool[index]
            RecruitmentDb.insert(db,"hr_agent_model_selection",mapOf("agentId" to agentId,"agentVersionId" to versionId,"requestKey" to requestKey,"poolSignature" to signature,"modelId" to JobRules.positiveId(selected["id"]),"modelSnapshot" to RecruitmentDb.encode(selected)),RecruitmentDb.system)
            // Routing state is operational; a debug request must not change draft audit/revision fields.
            RecruitmentDb.execute(db,"update hr_agent set model_cursor=? where tenant_id=? and application_id=? and id=?",listOf((index+1)%pool.size)+RecruitmentDb.scope+agentId)
            selected
        }
    }
    fun published(version:Map<String,Any?>,requestKey:String,transactionDb:AnylineService<*>?=null,compatible:(Map<String,Any?>)->Boolean={true})=select(JobRules.positiveId(version["agentId"]),AgentModels.snapshots(version),requestKey,JobRules.positiveId(version["id"]),transactionDb,compatible)
}
