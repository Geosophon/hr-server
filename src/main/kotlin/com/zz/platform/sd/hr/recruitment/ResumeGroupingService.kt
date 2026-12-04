package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.noear.solon.annotation.Component
import java.util.Base64
import java.security.MessageDigest

/** Preview-only grouping. Durable queue execution is separate from creating intake records. */
@Component
class ResumeGroupingService(private val agents:AgentService,private val calls:AgentCallService,private val queue:AgentQueueService,private val router:AgentModelRouter) {
    fun submit(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("action","jobId","requestKey","files"))
        val jobId=OfflineIntakeAccess.job(input["jobId"]);if(jobId==null)HrAccess.requireEmployee(actor)else HrAccess.requireEmployee(actor)
        val requestKey=RecruitmentRules.text(input,"requestKey",100,true)
        val entries=input["files"] as? List<*>?:JobRules.fail("分组图片清单无效",400)
        if(entries.size !in 2..30)JobRules.fail("智能分组支持2至30张图片",400)
        var total=0L
        val images=mutableListOf<LlmRules.ImageInput>()
        val files=entries.map{entry->
            if(entry !is Map<*,*>)JobRules.fail("分组图片清单无效",400)
            val item=RecruitmentDb.jsonMap(entry);JobRules.rejectUnknown(item,setOf("key","name","data"))
            val key=RecruitmentRules.text(item,"key",100,true)
            if(!Regex("[A-Za-z0-9_-]{1,100}").matches(key))JobRules.fail("图片编号无效",400)
            val name=RecruitmentRules.filename(RecruitmentRules.text(item,"name",180,true));val ext=name.substringAfterLast('.').lowercase()
            if(ext !in setOf("png","jpg","jpeg"))JobRules.fail("智能分组只支持图片，PDF/Word各自保留为一份",400)
            val encoded=item["data"] as? String?:JobRules.fail("图片内容无效",400)
            if(encoded.length>6*1024*1024*4/3)JobRules.fail("分组预览图片合计不能超过6MiB",413)
            val bytes=try{Base64.getDecoder().decode(encoded)}catch(_:IllegalArgumentException){JobRules.fail("图片编码无效",400)}
            total+=bytes.size;if(total>6*1024*1024)JobRules.fail("分组预览图片合计不能超过6MiB",413)
            val mime=AssetService.validateBytes(ext,bytes);images+=LlmRules.ImageInput(bytes,mime)
            mapOf("key" to key,"fileName" to name,"sha256" to MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)})
        }
        if(files.map{it["key"]}.distinct().size!=files.size)JobRules.fail("图片编号不能重复",400)
        val version=agents.current("parse")?:JobRules.fail("请先发布简历解析智能体，或手工调整分组",503)
        val model=router.published(version,"grouping:${actor.id}:$requestKey"){it["imageInputEnabled"]==true}
        val data=mapOf("jobId" to jobId?.toString(),"ownerId" to actor.id.toString(),"files" to files)
        val body=LlmRules.request(model,ResumeImageGroups.prompt,data,images=images)
        val callId=calls.start(JobRules.positiveId(version["agentId"]),JobRules.positiveId(version["id"]),"parse","offline_grouping",actor.id,1,prompt=ResumeImageGroups.prompt,input=data,model=model,actor=actor,requestKey="grouping:${actor.id}:$requestKey")
        val stored=RecruitmentDb.row(RecruitmentDb.db(),"hr_agent_step_execution",callId,"input::text as input")
        if(RecruitmentDb.jsonMap(stored["input"])!=data)JobRules.fail("分组重试的图片已变化，请重新发起",409)
        queue.enqueue(callId,model,body)
        return mapOf("callId" to callId.toString(),"state" to "queued")
    }
    fun status(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("action","callId"))
        val id=JobRules.positiveId(input["callId"])
        val call=RecruitmentDb.row(RecruitmentDb.db(),"hr_agent_step_execution",id,"id,source_type,source_id,state,input::text as input,output::text as output,error_message")
        if(call["sourceType"]!="offline_grouping"||call["sourceId"].toString()!=actor.id.toString())JobRules.fail("无权读取此分组建议",403)
        val data=RecruitmentDb.jsonMap(call["input"]);HrAccess.requireEmployee(actor)
        val state=call["state"].toString()
        if(state in setOf("queued","running"))return mapOf("state" to state,"callId" to id.toString())
        if(state !in setOf("result_ready","succeeded"))return mapOf("state" to "failed","message" to (call["errorMessage"]?:"分组未完成，请手工分组或重新发起"))
        return try{
            val keys=(data["files"] as List<*>).map{RecruitmentDb.jsonMap(it)["key"].toString()}
            val result=ResumeImageGroups.validate(RecruitmentDb.jsonMap(call["output"]),keys)
            calls.finish(id,"succeeded")
            mapOf("state" to "succeeded","suggestion" to result)
        }catch(e:com.zz.platform.sd.core.exception.ZZException){calls.finish(id,"failed",message=e.message);mapOf("state" to "failed","message" to e.message)}
    }
}
