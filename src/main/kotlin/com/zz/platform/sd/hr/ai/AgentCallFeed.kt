package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.noear.solon.annotation.Component

/** A read-only view of the shared call ledger, scoped by its authorized business parent. */
@Component
class AgentCallFeed(private val calls:AgentCallService,private val parsing:ResumeParsingService,private val offline:OfflineResumeService,private val applications:ApplicationService,private val interviews:InterviewService,private val agents:InternalAgents,private val digest:com.zz.platform.sd.hr.digest.AiDigestService,private val interviewQuestions:com.zz.platform.sd.hr.interviewer.InterviewQuestionService) {
    private fun taskStatus(scope:String,id:Long,actor:RecruitmentDb.Actor):Map<String,Any?> {
        if(scope=="application"){
            val parse=RecruitmentDb.query("select p.id,p.state,p.revision from hr_application app join hr_resume_parse p on p.asset_id=(app.snapshot->>'assetId')::bigint and p.candidate_id=app.candidate_id and p.tenant_id=app.tenant_id and p.application_id=app.application_id where app.tenant_id=? and app.application_id=? and app.id=? and app.state in ('resume_pending','resume_manual')",RecruitmentDb.scope+id).firstOrNull()
            if(parse!=null)return parsing.progress(JobRules.positiveId(parse["id"]),actor).let{it+mapOf("statusText" to when(parse["state"]){"pending"->"简历解析排队中";"running"->"简历解析中";else->"简历待处理"})}
        }
        val column=if(scope=="application")"application_record_id"else"interview_id"
        val tasks=RecruitmentDb.query("select id,kind,state,error_code,error_message,payload::text as payload from hr_ai_execution where tenant_id=? and application_id=? and $column=? order by found_time desc,id desc limit 20",RecruitmentDb.scope+id)
        val task=tasks.firstOrNull{it["state"] in setOf("pending","running","retry_wait")}?:tasks.firstOrNull()
            ?:return mapOf("statusText" to "尚未发起智能体调用","emptyMessage" to "尚未发起智能体调用。")
        val kind=task["kind"].toString();val name=AgentContracts.names[kind]?:"智能体"
        val state=task["state"].toString()
        if(task["errorCode"]=="RESULT_WRITEBACK_PENDING")return mapOf("state" to state,"statusText" to "结果保存中","message" to "智能体执行已完成，系统正在恢复保存结果。")
        if(kind=="screen"&&state=="blocked"&&task["errorCode"]=="AGENT_VERSION_NOT_BOUND"&&agents.bound(RecruitmentDb.jsonMap(task["payload"]),kind))return mapOf("state" to state,"statusText" to "需重新发起${name}","message" to "原任务因旧的智能体依赖被阻塞。当前初筛已改为仅调用简历初筛智能体，请重新发起初筛。","emptyMessage" to "这次任务未调用模型，因此没有流式输出。")
        val text=when(state){"pending","retry_wait"->"${name}排队中";"running"->"${name}进行中";"blocked"->"${name}待配置";"failed"->"${name}失败";"unknown"->"${name}结果待核查";"succeeded","needs_review"->"${name}已完成";"cancelled"->"${name}已取消";else->"调用记录"}
        val message=when(state){"pending","retry_wait"->"任务已提交，等待智能体开始调用。";"running"->"智能体正在处理，收到的输出将实时追加。";"blocked","failed","unknown"->task["errorMessage"]?.toString().orEmpty().ifBlank{"任务未完成，请检查调用配置或错误记录。"};else->"可展开查看已保存的调用过程和结果。"}
        val empty=when(state){"pending","running","retry_wait"->"等待智能体开始输出。";"blocked"->"任务在调用模型前被阻塞，没有流式输出。";else->"本次任务没有保存智能体调用过程。"}
        return mapOf("state" to state,"statusText" to text,"message" to message,"emptyMessage" to empty)
    }
    fun snapshot(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        if(actor.type!="employee")JobRules.fail("调用记录仅在管理端查看",403)
        JobRules.rejectUnknown(input,setOf("scope","id","parseId","parseRevision"))
        val scope=input["scope"]?.toString();val id=JobRules.positiveId(input["id"])
        val metadata:Map<String,Any?>;val records:List<Map<String,Any?>>
        when(scope){
            "ai_digest"->{
                val progress=digest.progress(id,actor)
                val sources=(progress["sources"] as List<*>).map{RecruitmentDb.jsonMap(it)}
                val labels=mapOf("pending" to "等待采集","collecting" to "正在读取","ready" to "采集完成","failed" to "采集失败")
                val status=mapOf("queued" to "等待采集","collecting" to "采集中","generating" to "总结中","ready" to "采集总结完成，可发送","published" to "已发送","failed" to "生成失败","blocked" to "待配置","expired" to "已过期")
                metadata=progress.filterKeys{it !in setOf("items","categories")}+mapOf("statusText" to (status[progress["state"]]?:"采集进度"),"message" to (progress["errorMessage"]?:sources.joinToString("\n"){"${it["code"]} · ${labels[it["state"]]?:it["state"]} · ${it["candidateCount"]}条"}),"emptyMessage" to "正在采集资讯，模型开始总结后会在此实时输出。")
                records=calls.source("ai_digest",id)
            }
            "interview_questions"->return interviewQuestions.feed(id,actor)
            "agent"->{if(actor.type!="employee")JobRules.fail("无权读取智能体调用记录",403);HrAccess.requireEmployee(actor);RecruitmentDb.row(RecruitmentDb.db(),"hr_agent",id,"id");metadata=emptyMap();records=calls.source("agent",id)}
            "application"->{if(actor.type!="employee")JobRules.fail("无权读取招聘调用记录",403);applications.owned(RecruitmentDb.db(),id,actor);metadata=taskStatus("application",id,actor);records=calls.source("application",id)}
            "interview"->{if(actor.type!="employee")JobRules.fail("无权读取面试调用记录",403);interviews.row(id,actor);metadata=taskStatus("interview",id,actor);records=calls.source("interview",id)}
            "offline"->{if(actor.type!="employee")JobRules.fail("无权读取线下简历调用记录",403);metadata=offline.progress(input.filterKeys{it!="scope"},actor);records=calls.source("resume",JobRules.positiveId(input["parseId"]),JobRules.integer(input["parseRevision"],"解析修订号",1,Int.MAX_VALUE))}
            "resume"->{metadata=parsing.progress(id,actor);if(metadata["revision"].toString()!=input["parseRevision"]?.toString())JobRules.fail("解析结果已更新，请重新展开",409);records=calls.source("resume",id,metadata["revision"].toString().toInt())}
            else->JobRules.fail("调用记录来源无效",400)
        }
        return metadata.filterKeys{it !in setOf("content","reasoning")}+mapOf("calls" to records)
    }
}

/** Sends only changed call metadata and stream frames; grouped frames may extend their last text. */
class AgentCallFeedCursor {
    private val previous=mutableMapOf<String,Map<String,Any?>>()
    fun events(snapshot:Map<String,Any?>):List<Map<String,Any?>> {
        val calls=(snapshot["calls"] as? List<*>)?.map{RecruitmentDb.jsonMap(it)}.orEmpty()
        val events=mutableListOf<Map<String,Any?>>(snapshot.filterKeys{it!="calls"}+mapOf("type" to "feed","ids" to calls.map{it["id"]}))
        for(call in calls){
            val id=call["id"].toString();val old=previous[id]
            val prior=(old?.get("streamEvents") as? List<*>)?.associateBy{RecruitmentDb.jsonMap(it)["sequence"].toString()}.orEmpty()
            val frames=(call["streamEvents"] as? List<*>)?.filter{prior[RecruitmentDb.jsonMap(it)["sequence"].toString()]!=it}.orEmpty()
            val info=call.filterKeys{it!="streamEvents"}.let{if(call["state"]=="running")it-"outputText"-"output"else it}
            val changed=if(old==null)info else info.filter{(key,value)->old[key]!=value}
            if(old==null||changed.isNotEmpty()||frames.isNotEmpty())events+=mapOf("type" to "call","call" to (changed+mapOf("id" to call["id"],"streamEvents" to frames)),"reset" to (old==null))
            previous[id]=info+("streamEvents" to call["streamEvents"])
        }
        previous.keys.retainAll(calls.map{it["id"].toString()}.toSet())
        return events
    }
}
