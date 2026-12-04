package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.recruitment.RecruitmentRules
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import java.util.UUID

@Component
class AgentService(private val models:ModelService,private val gateway:LlmGateway,private val calls:AgentCallService,private val capacity:AgentCapacityService,private val queue:AgentQueueService){
    private val columns="id,code,name,kind,description,model_id,model_ids::text as model_ids,prompt,revision,status,version_no,current_version_id,published_revision,last_test_state,last_test_revision,last_test_at,last_test_error_code,test_run_id,test_lease_until,concurrency_limit,capacity_revision"
    val defaults:Map<String,Any?> get(){
        val present=RecruitmentDb.query("select kind from hr_agent where tenant_id=? and application_id=?",RecruitmentDb.scope).map{it["kind"].toString()}.toSet()
        val missing=AgentContracts.names.keys.filter{it !in present}
        return mapOf("kind" to missing.firstOrNull(),"description" to "","prompt" to "","canIncrease" to missing.isNotEmpty(),"availableKinds" to missing,"concurrencyLimit" to 1,"modelIds" to emptyList<String>())
    }
    fun row(id:Long,db:AnylineService<*> = RecruitmentDb.db(),lock:Boolean=false)=RecruitmentDb.row(db,"hr_agent",id,columns,lock)
    private fun public(row:Map<String,Any?>)=row.filterKeys{it !in setOf("testRunId","testLeaseUntil")}+("modelIds" to AgentModels.ids(row).map{it.toString()})
    private val capacityFormConfig=listOf(mapOf("formItems" to listOf(mapOf("id" to "concurrencyLimit","model" to "concurrencyLimit","type" to "ZZNumber","span" to 24,"attrs" to mapOf("label" to "最大并发数","min" to 1,"max" to 32)))))
    fun detail(id:Long,callPage:Int=1)=public(row(id)).let{it+mapOf("prompt" to it["prompt"]?.toString().orEmpty().ifBlank{AgentContracts.prompt(it["kind"].toString())},"debugSample" to AgentContracts.sample(it["kind"].toString()),"calls" to calls.list(id,callPage),"queue" to queue.list(id),"capacityFormConfig" to capacityFormConfig)}
    fun capacitySave(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","capacityRevision","concurrencyLimit"))
        val id=JobRules.positiveId(input["id"]);val limit=JobRules.integer(input["concurrencyLimit"],"并发上限",1,32)
        return RecruitmentDb.tx{db->capacity.lock(db);val current=row(id,db,true)
            if(current["capacityRevision"].toString()!=input["capacityRevision"].toString())JobRules.fail("并发配置已更新，请刷新",409)
            RecruitmentDb.update(db,"hr_agent",id,mapOf("concurrencyLimit" to limit,"capacityRevision" to current["capacityRevision"].toString().toInt()+1),actor)
            public(row(id,db))}
    }
    private fun kind(value:Any?):String=value?.toString()?.takeIf{it in AgentContracts.names}?:JobRules.fail("智能体用途无效",400)
    fun save(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","code","name","kind","description","modelId","modelIds","prompt"))
        val id=input["id"]?.let{JobRules.positiveId(it)};val purpose=kind(input["kind"])
        val code=RecruitmentRules.text(input,"code",64,true)
        if(!Regex("[a-z][a-z0-9_]{1,63}").matches(code))JobRules.fail("智能体编号格式无效",400)
        val prompt=RecruitmentRules.text(input,"prompt",16000).ifBlank{AgentContracts.prompt(purpose)}
        val modelIds=AgentModels.inputIds(input)
        val data=mapOf("code" to code,"name" to RecruitmentRules.text(input,"name",120,true),"kind" to purpose,"description" to RecruitmentRules.text(input,"description",1000),"modelId" to modelIds.firstOrNull(),"modelIds" to RecruitmentDb.encode(modelIds.map{it.toString()}),"prompt" to prompt)
        return RecruitmentDb.tx{db->
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("hr:${RecruitmentDb.scope[0]}:agents"))
            val old=id?.let{row(it,db,true)}
            if(old!=null){RecruitmentRules.checkRevision(old,input,"智能体草稿");if(old["code"]!=code||old["kind"]!=purpose)JobRules.fail("智能体编号和用途不可修改",400)}
            else if(input.containsKey("expectedRevision"))JobRules.fail("新增智能体不需要修订号",400)
            val duplicate=RecruitmentDb.query(db,"select id from hr_agent where tenant_id=? and application_id=? and (code=? or kind=?)",RecruitmentDb.scope+listOf(code,purpose)).firstOrNull()
            if(duplicate!=null&&duplicate["id"].toString()!=id?.toString())JobRules.fail("同用途已有智能体，请编辑并发布新版本",409)
            modelIds.forEach{models.internal(it,db)}
            val changes=data+mapOf("revision" to ((old?.get("revision")?.toString()?.toInt()?:0)+1),"status" to (old?.get("status")?:"draft"),"lastTestState" to "untested","lastTestRevision" to null,"lastTestErrorCode" to null,"testRunId" to null,"testLeaseUntil" to null)
            val result=if(id==null)RecruitmentDb.insert(db,"hr_agent",changes+("versionNo" to 0),actor)else{RecruitmentDb.update(db,"hr_agent",id,changes,actor);id}
            public(row(result,db))
        }
    }
    fun test(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision"));val id=JobRules.positiveId(input["id"]);val token=AgentOperationContext.id()?.let{"operation:$it"}?:UUID.randomUUID().toString()
        val pair=RecruitmentDb.tx{db->val agent=row(id,db,true);RecruitmentRules.checkRevision(agent,input,"智能体草稿")
            if(agent["status"]=="disabled")JobRules.fail("智能体已停用",409)
            if(agent["lastTestState"]=="running" && agent["testRunId"]!=token && agent["testLeaseUntil"]!=null && RecruitmentDb.instant(agent["testLeaseUntil"])>RecruitmentDb.now())JobRules.fail("智能体测试正在执行",409)
            val ids=AgentModels.ids(agent)
            if(ids.isEmpty())JobRules.fail("请先绑定并测试大模型，再测试智能体",503)
            val pool=ids.map{models.internal(it,db)}
            if(pool.any{!models.ready(it)})JobRules.fail("请先完成所有绑定模型的连接测试",503)
            RecruitmentDb.update(db,"hr_agent",id,mapOf("lastTestState" to "running","testRunId" to token,"testLeaseUntil" to RecruitmentDb.now().plusMinutes(5)),actor)
            agent to pool}
        var state="succeeded";var error:String?=null;var testErrorMessage:String?=null;var result:Map<String,Any?> = emptyMap()
        try{for(model in pair.second){val purpose=pair.first["kind"].toString();val sample=AgentContracts.prepareInput(purpose,AgentContracts.sample(purpose))
            fun invoke(prompt:String,data:Map<String,Any?>,pdf:LlmRules.PdfInput?=null,images:List<LlmRules.ImageInput> = emptyList()):Map<String,Any?> {
                val prepared=AgentContracts.prepareInput(purpose,data)
                val call=calls.start(id,null,purpose,"agent_test",id,pair.first["revision"].toString().toInt(),prompt=prompt,input=prepared,model=model,actor=actor)
                return try{val value=calls.execute(call,model,prompt,prepared,pdf,images)
                    val output=RecruitmentDb.jsonMap(value["output"])
                    if(purpose=="parse")ResumeSections.requireRequested(pair.first["prompt"].toString(),output)
                    if(pdf!=null||images.isNotEmpty())ResumeMedia.validate(output,prepared)else AgentContracts.validateFresh(purpose,output,prepared)
                    calls.finish(call,"succeeded",value);value
                }catch(e:Exception){calls.failure(call,e);throw e}
            }
            result=invoke(AgentContracts.instructions(purpose,pair.first["prompt"].toString()),sample)
            val output=result["output"] as? Map<String,Any?>?:JobRules.fail("智能体未返回对象",502)
            if(purpose=="parse")ResumeSections.requireRequested(pair.first["prompt"].toString(),output)
            AgentContracts.validateFresh(purpose,output,sample)
            if(purpose=="parse"){
                val prompt=pair.first["prompt"].toString()+"\n"+ResumeMedia.instructionsFor(pair.first["prompt"].toString())
                if(model["pdfInputMode"]=="file"){
                    val input=ResumeMedia.input("pdf",1);val pdfResult=invoke(prompt,input,ResumeMedia.samplePdf())
                    ResumeSections.requireRequested(pair.first["prompt"].toString(),RecruitmentDb.jsonMap(pdfResult["output"]))
                    ResumeMedia.validate(pdfResult["output"] as? Map<String,Any?>?:JobRules.fail("PDF解析测试结构无效",502),input)
                }
                if(model["imageInputEnabled"]==true){
                    val input=ResumeMedia.input("image",1);val imageResult=invoke(prompt,input,images=listOf(ResumeMedia.sampleImage()))
                    ResumeSections.requireRequested(pair.first["prompt"].toString(),RecruitmentDb.jsonMap(imageResult["output"]))
                    ResumeMedia.validate(imageResult["output"] as? Map<String,Any?>?:JobRules.fail("截图解析测试结构无效",502),input)
                }
            }
        }
        }catch(e:Exception){FailureLog.warn("agent.test.failed",e,"agentId" to id);state=if(e is java.io.IOException || e is InterruptedException || (e is com.zz.platform.sd.core.exception.ZZException && e.code==504))"unknown"else"failed";error=if(state=="unknown")"AGENT_TEST_UNKNOWN"else"AGENT_CONTRACT_NOT_PASSED"
            testErrorMessage=(e as? com.zz.platform.sd.core.exception.ZZException)?.message?.take(400)?:"模型调用超时或未正常结束，请检查模型参数和网络"}
        val updated=RecruitmentDb.tx{db->val current=row(id,db,true);if(current["revision"].toString()!=pair.first["revision"].toString()||current["testRunId"]!=token)JobRules.fail("测试中草稿已修改，旧结果无效",409)
            RecruitmentDb.update(db,"hr_agent",id,mapOf("lastTestState" to state,"lastTestRevision" to if(state=="succeeded")current["revision"].toString().toInt()else null,"lastTestAt" to RecruitmentDb.now(),"lastTestErrorCode" to error,"testLeaseUntil" to null),actor);public(row(id,db))}
        return updated+mapOf("latencyMs" to result["latencyMs"],"usage" to result["usage"],"testData" to "synthetic_only","testErrorMessage" to testErrorMessage,"testedModelRevision" to pair.second.first()["revision"],"testedModelRevisions" to pair.second.associate{it["id"].toString() to it["revision"].toString()})
    }
    fun publish(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision"));val id=JobRules.positiveId(input["id"])
        val op=AgentOperationContext.id()
        if(op!=null&&RecruitmentDb.query("select id from hr_agent_version where tenant_id=? and application_id=? and agent_id=? and operation_id=?",RecruitmentDb.scope+listOf(id,op)).isNotEmpty())return public(row(id))
        val draft=row(id);RecruitmentRules.checkRevision(draft,input,"智能体草稿")
        if(draft["publishedRevision"].toString()==draft["revision"].toString())JobRules.fail("当前草稿已经发布",409)
        if(draft["status"]=="disabled")JobRules.fail("请先启用智能体再发布",409)
        // Both validations happen outside the publishing transaction, against current saved models.
        val boundIds=AgentModels.ids(draft)
        if(boundIds.isEmpty())JobRules.fail("请先绑定大模型",503)
        boundIds.forEach{models.ensureReady(it,actor)}
        val checked=test(input,actor)
        if(checked["lastTestState"]!="succeeded")JobRules.fail("智能体“${draft["name"]}”发布前业务输出结构校验未通过：${checked["testErrorMessage"]?:"请检查提示词和模型输出"}",409)
        return RecruitmentDb.tx{db->val agent=row(id,db,true);RecruitmentRules.checkRevision(agent,input,"智能体草稿")
            if(agent["publishedRevision"].toString()==agent["revision"].toString())JobRules.fail("当前草稿已经发布",409)
            if(agent["status"]=="disabled")JobRules.fail("请先启用智能体再发布",409)
            if(agent["lastTestState"]!="succeeded"||agent["lastTestRevision"].toString()!=agent["revision"].toString())JobRules.fail("草稿测试状态已变化，请重新发布",409)
            val locked=AgentModels.ids(agent).sorted().associateWith{models.internal(it,db,true)}
            val pool=AgentModels.ids(agent).map{locked.getValue(it)}
            val revisions=checked["testedModelRevisions"] as? Map<*,*>?:emptyMap<String,String>()
            if(pool.any{!models.ready(it)||it["revision"].toString()!=revisions[it["id"].toString()]})JobRules.fail("验证期间绑定模型配置已变化，请重新发布",409)
            publishVerified(db,agent,pool,agent["prompt"].toString(),actor,operationId=op)
            public(row(id,db))}
    }
    /** Callers hold the agent/model rows and provide their completed validation proof. */
    internal fun publishVerified(db:AnylineService<*>,agent:Map<String,Any?>,pool:List<Map<String,Any?>>,
                                 prompt:String,actor:RecruitmentDb.Actor,operationId:Long?=null,
                                 evolutionRunId:Long?=null,restoredFromVersionId:Long?=null):Long {
        val id=JobRules.positiveId(agent["id"])
        val model=pool.first()
        val version=agent["versionNo"].toString().toInt()+1
        val provenance=if(evolutionRunId==null)emptyMap()else mapOf("evolutionRunId" to evolutionRunId,"restoredFromVersionId" to restoredFromVersionId)
        val versionId=RecruitmentDb.insert(db,"hr_agent_version",mapOf("agentId" to id,"versionNo" to version,
            "kind" to agent["kind"],"prompt" to prompt,"modelId" to JobRules.positiveId(model["id"]),
            "modelSnapshot" to RecruitmentDb.encode(model.filterKeys{it !in setOf("testRunId","testLeaseUntil")}),
            "modelSnapshots" to RecruitmentDb.encode(pool.map{m->m.filterKeys{it !in setOf("testRunId","testLeaseUntil")}}),
            "contractVersion" to "hr-ai-v1","publishedAt" to RecruitmentDb.now(),"operationId" to operationId)+provenance,actor)
        val revision=agent["revision"].toString().toInt()+1
        RecruitmentDb.update(db,"hr_agent",id,mapOf("status" to "published","prompt" to prompt,"versionNo" to version,
            "currentVersionId" to versionId,"revision" to revision,"publishedRevision" to revision),actor)
        return versionId
    }
    fun disable(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision"));val id=JobRules.positiveId(input["id"])
        return RecruitmentDb.tx{db->val current=row(id,db,true);RecruitmentRules.checkRevision(current,input,"智能体草稿");if(current["status"]=="disabled")JobRules.fail("智能体已经停用",409)
            RecruitmentDb.update(db,"hr_agent",id,mapOf("status" to "disabled","revision" to current["revision"].toString().toInt()+1),actor);public(row(id,db))}
    }
    fun enable(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision"));val id=JobRules.positiveId(input["id"])
        return RecruitmentDb.tx{db->val current=row(id,db,true);RecruitmentRules.checkRevision(current,input,"智能体草稿");if(current["status"]!="disabled")JobRules.fail("智能体并未停用",409)
            RecruitmentDb.update(db,"hr_agent",id,mapOf("status" to if(current["currentVersionId"]!=null)"published"else"draft","revision" to current["revision"].toString().toInt()+1,"lastTestState" to "untested","lastTestRevision" to null),actor);public(row(id,db))}
    }
    fun history(id:Long):List<Map<String,Any?>> {row(id);return RecruitmentDb.query("select id,version_no,kind,prompt,contract_version,published_at from hr_agent_version where tenant_id=? and application_id=? and agent_id=? order by version_no desc limit 100",RecruitmentDb.scope+id)}
    fun current(kind:String,db:AnylineService<*> = RecruitmentDb.db()):Map<String,Any?>?=RecruitmentDb.query(db,"select v.id,v.agent_id,v.kind,v.prompt,v.model_snapshot::text as model_snapshot,v.model_snapshots::text as model_snapshots,v.contract_version,v.version_no from hr_agent a join hr_agent_version v on v.id=a.current_version_id and v.agent_id=a.id and v.tenant_id=a.tenant_id and v.application_id=a.application_id where a.tenant_id=? and a.application_id=? and a.kind=? and a.status='published'",RecruitmentDb.scope+kind).firstOrNull()
    fun ready(kind:String)=current(kind)?.let{version->models.currentBindings(AgentModels.snapshots(version)).any{models.ready(it)}}?:false
}
