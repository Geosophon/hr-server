package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.recruitment.RecruitmentRules
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import java.util.UUID

@Component
class ModelService(private val secrets:LlmSecrets,private val gateway:LlmGateway){
    private class ConnectionProbeComplete:RuntimeException()
    val defaults=mapOf("imageInputEnabled" to false,"pdfInputMode" to "text","authentication" to "bearer","status" to "enabled","maxInputChars" to 60000,"maxOutputTokens" to 4096,"timeoutSeconds" to 45,"concurrencyLimit" to 2,"outputLimitParameter" to "max_completion_tokens","responseFormat" to "text","instructionRole" to "system","keyAction" to "keep")
    private val columns="id,code,name,base_url,model_name,authentication,credential_ref,status,revision,max_input_chars,max_output_tokens,timeout_seconds,concurrency_limit,output_limit_parameter,response_format,instruction_role,pdf_input_mode,image_input_enabled,last_test_state,last_test_at,last_test_revision,last_test_error_code,test_run_id,test_lease_until"
    private val editable=setOf("code","name","baseUrl","modelName","authentication","status","maxInputChars","maxOutputTokens","timeoutSeconds","concurrencyLimit","outputLimitParameter","responseFormat","instructionRole","pdfInputMode","imageInputEnabled")
    fun internal(id:Long,db:AnylineService<*> = RecruitmentDb.db(),lock:Boolean=false)=RecruitmentDb.row(db,"hr_llm_model",id,columns,lock)
    private fun public(row:Map<String,Any?>,db:AnylineService<*> = RecruitmentDb.db())=row.filterKeys{it !in setOf("credentialRef","testRunId","testLeaseUntil")}+mapOf("credentialConfigured" to secrets.configured(row["credentialRef"]?.toString(),db))
    fun detail(id:Long)=public(internal(id))
    /** Published versions pin model identities, while each new call reads their current operational settings. */
    fun currentBindings(published:List<Map<String,Any?>>,db:AnylineService<*> = RecruitmentDb.db()):List<Map<String,Any?>> =
        published.map{internal(JobRules.positiveId(it["id"],"绑定模型"),db)}
    fun ready(row:Map<String,Any?>):Boolean {
        if(row["status"]!="enabled"||row["lastTestState"]!="succeeded"||row["revision"].toString()!=row["lastTestRevision"].toString() || row["authentication"]!="none"&&secrets.get(row["credentialRef"]?.toString()).isNullOrBlank())return false
        return try{gateway.endpoint(row);true}catch(_:Exception){false}
    }
    fun ensureReady(id:Long,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val model=internal(id)
        if(model["status"]!="enabled")JobRules.fail("绑定模型“${model["name"]}”已停用，请先启用或更换绑定模型",409)
        if(ready(model))return model
        val tested=test(mapOf("id" to id,"expectedRevision" to model["revision"]),actor)
        val current=internal(id)
        if(!ready(current)||current["revision"].toString()!=model["revision"].toString())JobRules.fail("绑定模型“${model["name"]}”连接校验未通过（${tested["lastTestErrorCode"]?:"配置已变化"}），请到大模型管理核对连接测试结果",503)
        return current
    }
    fun snapshotReady(snapshot:Map<String,Any?>):Boolean {
        if(!ready(snapshot))return false
        val current=internal(JobRules.positiveId(snapshot["id"],"模型"))
        if(current["status"]!="enabled"||current["authentication"]!=snapshot["authentication"]||current["credentialRef"]!=snapshot["credentialRef"])return false
        return try{gateway.endpoint(snapshot);true}catch(_:Exception){false}
    }
    fun execute(snapshot:Map<String,Any?>,instructions:String,input:Map<String,Any?>,pdf:LlmRules.PdfInput?=null,images:List<LlmRules.ImageInput> = emptyList()):Map<String,Any?> {
        if(!snapshotReady(snapshot))JobRules.fail("已发布智能体的模型已停用、凭据已变化或服务配置未就绪",503)
        val current=internal(JobRules.positiveId(snapshot["id"],"模型"))
        return gateway.execute(snapshot+("concurrencyLimit" to current["concurrencyLimit"]),instructions,input,pdf,images)
    }
    fun executeStream(snapshot:Map<String,Any?>,instructions:String,input:Map<String,Any?>,pdf:LlmRules.PdfInput?,images:List<LlmRules.ImageInput>,emit:(Map<String,Any?>)->Unit):Map<String,Any?> {
        if(!snapshotReady(snapshot))JobRules.fail("已发布智能体的模型已停用、凭据已变化或服务配置未就绪",503)
        val current=internal(JobRules.positiveId(snapshot["id"],"模型"))
        return gateway.executeStream(snapshot+("concurrencyLimit" to current["concurrencyLimit"]),instructions,input,pdf,images,emit)
    }
    fun options()=RecruitmentDb.query("select id,name,status,last_test_state,base_url,pdf_input_mode,image_input_enabled from hr_llm_model where tenant_id=? and application_id=? order by name,id limit 200",RecruitmentDb.scope).map{mapOf("value" to it["id"],"label" to it["name"].toString()+if(it["status"]=="disabled")"（已停用）"else"","disabled" to (it["status"]=="disabled"),"status" to it["status"],"testState" to it["lastTestState"],"host" to LlmRules.baseUrl(it["baseUrl"].toString()).host,"pdfInputMode" to it["pdfInputMode"],"imageInputEnabled" to it["imageInputEnabled"])}
    fun save(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,editable+setOf("id","expectedRevision","keyAction","secret"))
        val id=input["id"]?.let{JobRules.positiveId(it)}
        val code=RecruitmentRules.text(input,"code",64,true)
        if(!Regex("[a-z][a-z0-9_]{1,63}").matches(code))JobRules.fail("模型配置编号格式无效",400)
        val base=LlmRules.baseUrl(RecruitmentRules.text(input,"baseUrl",500,true)).toString()
        val authentication=input["authentication"]?.toString()?:"bearer"
        val status=input["status"]?.toString()?:"enabled"
        val cap=input["outputLimitParameter"]?.toString()?:"max_completion_tokens"
        val format=input["responseFormat"]?.toString()?:"text"
        val role=input["instructionRole"]?.toString()?:"system"
        val pdfMode=input["pdfInputMode"]?.toString()?:"text"
        if(input["imageInputEnabled"]!=null && input["imageInputEnabled"] !is Boolean)JobRules.fail("截图能力设置无效",400)
        if(pdfMode !in setOf("text","file"))JobRules.fail("PDF输入方式无效",400)
        if(authentication !in setOf("bearer","none")||status !in setOf("enabled","disabled")||cap !in setOf("max_tokens","max_completion_tokens")||format !in setOf("text","json_object")||role !in setOf("system","developer"))JobRules.fail("模型枚举设置无效",400)
        val keyAction=input["keyAction"]?.toString()?:"keep"
        if(keyAction !in setOf("keep","replace","clear"))JobRules.fail("密钥操作无效",400)
        val secret=RecruitmentRules.text(input,"secret",4096)
        if(keyAction!="replace" && secret.isNotEmpty())JobRules.fail("请明确选择替换密钥",400)
        val settings=mapOf("code" to code,"name" to RecruitmentRules.text(input,"name",120,true),"baseUrl" to base,
            "modelName" to RecruitmentRules.text(input,"modelName",200,true),"authentication" to authentication,"status" to status,
            "maxInputChars" to JobRules.integer(input["maxInputChars"]?:60000,"输入文字上限",2000,200000),
            "maxOutputTokens" to JobRules.integer(input["maxOutputTokens"]?:4096,"输出token上限",128,16384),
            "timeoutSeconds" to JobRules.integer(input["timeoutSeconds"]?:45,"超时秒数",5,120),
            "concurrencyLimit" to JobRules.integer(input["concurrencyLimit"]?:2,"并发上限",1,8),
            "outputLimitParameter" to cap,"responseFormat" to format,"instructionRole" to role,"pdfInputMode" to pdfMode,"imageInputEnabled" to (input["imageInputEnabled"]?:false))
        val saved=RecruitmentDb.tx{db->
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("hr:${RecruitmentDb.scope[0]}:models"))
            val old=id?.let{internal(it,db,true)}
            if(old!=null){RecruitmentRules.checkRevision(old,input,"模型配置");if(old["code"]!=code)JobRules.fail("模型配置编号不可修改",400)}
            else if(input.containsKey("expectedRevision"))JobRules.fail("新增配置不需要修订号",400)
            val duplicate=RecruitmentDb.query(db,"select id from hr_llm_model where tenant_id=? and application_id=? and code=?",RecruitmentDb.scope+code).firstOrNull()
            if(duplicate!=null&&duplicate["id"].toString()!=id?.toString())JobRules.fail("模型配置编号已存在",409)
            val reference=when(keyAction){"replace"->secrets.store(secret,db,actor);"clear"->null;else->old?.get("credentialRef")}
            val data=settings+mapOf("credentialRef" to reference,"revision" to ((old?.get("revision")?.toString()?.toInt()?:0)+1),"lastTestState" to "untested","lastTestRevision" to null,"lastTestErrorCode" to null,"testRunId" to null,"testLeaseUntil" to null)
            val result=if(id==null)RecruitmentDb.insert(db,"hr_llm_model",data,actor) else {RecruitmentDb.update(db,"hr_llm_model",id,data,actor);id}
            public(internal(result,db),db)
        }
        secrets.clearCache()
        return saved
    }
    fun test(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision"))
        val id=JobRules.positiveId(input["id"]);val runId=UUID.randomUUID().toString()
        val model=RecruitmentDb.tx{db->val row=internal(id,db,true);RecruitmentRules.checkRevision(row,input,"模型配置")
            if(row["status"]!="enabled")JobRules.fail("模型配置已停用",409)
            if(row["lastTestState"]=="running" && row["testLeaseUntil"]!=null && RecruitmentDb.instant(row["testLeaseUntil"])>RecruitmentDb.now())JobRules.fail("已有模型测试正在执行",409)
            gateway.endpoint(row)
            RecruitmentDb.update(db,"hr_llm_model",id,mapOf("lastTestState" to "running","testRunId" to runId,"testLeaseUntil" to RecruitmentDb.now().plusMinutes(5)),actor);row}
        var state="succeeded";var code:String?=null;var testErrorMessage:String?=null;var result:Map<String,Any?> = emptyMap()
        val started=System.nanoTime()
        try {
            // Connectivity is not a business-output test: reasoning-only models can spend the
            // tiny probe budget before producing final JSON. Stop on the first valid text delta.
            gateway.previewStream(model+("maxOutputTokens" to 128),"这是无个人数据的接口连接测试，请简短回答。",LlmRules.json.writeValueAsString(mapOf("purpose" to "synthetic_connection_test")),emptyList(),null,emptyList(),{event->
                if(event["type"] in setOf("content","reasoning")&&(event["text"] as? String)?.isNotBlank()==true){
                    result=mapOf("latencyMs" to (System.nanoTime()-started)/1000000);throw ConnectionProbeComplete()
                }})
            JobRules.fail("模型没有返回可验证的流式输出",502)
        } catch(_:ConnectionProbeComplete){ /* Valid protocol output received; upstream is closed by the gateway. */ }
        catch(e:Exception){FailureLog.warn("model.test.failed",e,"modelId" to id);state=if(e is java.io.IOException || e is InterruptedException)"unknown" else "failed";code=if(state=="unknown")"TEST_RESULT_UNKNOWN" else "TEST_NOT_PASSED"
            testErrorMessage=(e as? com.zz.platform.sd.core.exception.ZZException)?.message?.take(400)?:"模型连接超时或中断，请检查服务地址、鉴权和超时配置"}
        val updated=RecruitmentDb.tx{db->val current=internal(id,db,true)
            if(current["revision"].toString()!=model["revision"].toString() || current["testRunId"]!=runId)JobRules.fail("测试中配置已修改，旧结果不生效",409)
            RecruitmentDb.update(db,"hr_llm_model",id,mapOf("lastTestState" to state,"lastTestAt" to RecruitmentDb.now(),"lastTestRevision" to if(state=="succeeded")current["revision"].toString().toInt() else null,"lastTestErrorCode" to code,"testLeaseUntil" to null),actor)
            public(internal(id,db),db)}
        return updated+mapOf("latencyMs" to result["latencyMs"],"usage" to result["usage"],"testData" to "synthetic_only","testErrorMessage" to testErrorMessage)
    }
}
