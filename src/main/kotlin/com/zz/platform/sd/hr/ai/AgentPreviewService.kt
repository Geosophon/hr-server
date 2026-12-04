package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.noear.solon.annotation.Component
import java.util.UUID

/** Submit before subscribing: closing the SSE connection never cancels a durable task. */
@Component
class AgentPreviewService(private val agents:AgentService,private val models:ModelService,private val documents:ResumeDocuments,private val calls:AgentCallService,private val router:AgentModelRouter) {
    fun preview(input:Map<String,Any?>,actor:RecruitmentDb.Actor=RecruitmentDb.system):Map<String,Any?> {
        val accepted=submit(input,actor)
        return calls.awaitPreview(JobRules.positiveId(accepted["callId"]),null){false}+accepted
    }
    fun submit(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","kind","modelId","modelIds","prompt","text","history","attachments","requestKey"))
        val id=JobRules.positiveId(input["id"],"请先保存智能体草稿")
        val agent=agents.row(id);RecruitmentRules.checkRevision(agent,input,"智能体草稿")
        val kind=input["kind"]?.toString()?.takeIf{it in AgentContracts.names}?:JobRules.fail("智能体用途无效",400)
        if(agent["kind"]!=kind||agent["status"]=="disabled")JobRules.fail("智能体用途已变化或已停用",409)
        val prompt=AgentContracts.instructions(kind,RecruitmentRules.text(input,"prompt",16000).ifBlank{AgentContracts.prompt(kind)})
        val text=RecruitmentRules.text(input,"text",20000);val history=AgentPreviewRules.history(input["history"])
        val attachments=AgentPreviewRules.attachments(input["attachments"])
        if(text.isBlank()&&attachments.isEmpty())JobRules.fail("请输入文字或选择附件",400)
        val key=input["requestKey"]?.let{RecruitmentRules.text(input,"requestKey",100,true)}?:UUID.randomUUID().toString()
        val ids=if(input.containsKey("modelIds")||input.containsKey("modelId"))AgentModels.inputIds(input)else AgentModels.ids(agent)
        val pool=ids.map{models.internal(it)}
        val hasImages=attachments.any{it.extension in setOf("png","jpg","jpeg")}
        val nativePdf=attachments.any{it.extension=="pdf"&&documents.inspect("pdf",it.bytes)["textAvailable"]!=true}
        val model=router.select(id,pool,"debug:$id:$key"){candidate->
            (!hasImages||candidate["imageInputEnabled"]==true)&&(!nativePdf||candidate["pdfInputMode"]=="file")&&
            !(hasImages&&candidate["pdfInputMode"]=="file"&&attachments.any{it.extension=="pdf"})}
        val media=AgentPreviewRules.media(attachments,model,documents)
        val call=calls.start(id,null,kind,"agent_debug",id,agent["revision"].toString().toInt(),prompt=prompt,input=mapOf("text" to text,"history" to history,"files" to media.files,"extractedText" to media.text),model=model,actor=actor,requestKey="debug:$id:$key")
        val task=calls.queuedPreview(call,model,prompt,text.ifBlank{"请分析本次附件。"}+media.text,history,media.pdf,media.images)
        return mapOf("taskId" to task.toString(),"callId" to call.toString(),"state" to "queued","modelName" to model["name"],"files" to media.files,"debugOnly" to true)
    }
    fun stream(input:Map<String,Any?>,emit:(Map<String,Any?>)->Unit,detached:()->Boolean,actor:RecruitmentDb.Actor=RecruitmentDb.system) {
        val accepted=submit(input,actor);emit(accepted+("type" to "metadata"))
        val result=calls.awaitPreview(JobRules.positiveId(accepted["callId"]),emit,detached)
        emit(result+("type" to "done"))
    }
}
