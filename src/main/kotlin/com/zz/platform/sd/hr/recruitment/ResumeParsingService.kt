package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component
import org.noear.solon.annotation.Destroy
import org.noear.solon.Solon
import com.zz.platform.sd.core.holder.PlatformHolder
import java.util.concurrent.Executors

/** Parsing precedes an application; it must not create fictitious applications or candidate identities. */
@Component
class ResumeParsingService(private val agents:AgentService,private val models:ModelService,private val assets:AssetService,private val documents:ResumeDocuments,private val calls:com.zz.platform.sd.hr.ai.AgentCallService,private val submissions:ResumeUploadSubmission,private val router:AgentModelRouter=AgentModelRouter(models)){
    private val executor=Executors.newSingleThreadExecutor{r->Thread(r,"hr-resume-parse").apply{isDaemon=true}}
    private val workers=java.util.concurrent.ThreadPoolExecutor(8,8,0,java.util.concurrent.TimeUnit.SECONDS,java.util.concurrent.SynchronousQueue(),{r->Thread(r,"hr-resume-orchestration").apply{isDaemon=true}},java.util.concurrent.ThreadPoolExecutor.AbortPolicy())
    private val slots=java.util.concurrent.Semaphore(8)
    @Destroy fun destroy(){executor.shutdownNow();workers.shutdownNow()}
    private val columns="id,candidate_id,asset_id,agent_version_id,state,revision,attempts,lease_until,output::text as output,parse_trace::text as parse_trace,error_code,found_time,update_time"
    private fun owned(id:Long,actor:RecruitmentDb.Actor,lock:Boolean=false,db:org.anyline.service.AnylineService<*> = RecruitmentDb.db()):Map<String,Any?> {
        val row=RecruitmentDb.row(db,"hr_resume_parse",id,columns,lock)
        if(actor.type=="employee")com.zz.platform.sd.hr.security.HrAccess.asset(actor,JobRules.positiveId(row["assetId"]))
        else if(actor.type!="candidate"||row["candidateId"].toString()!=actor.id.toString())JobRules.fail("无权查看该简历解析",403)
        return row
    }
    private fun reviewMessage(output:Map<String,Any?>):String? {
        val issues=(output["validationWarnings"] as? List<*>)?.filterIsInstance<String>().orEmpty()
        return issues.takeIf{it.isNotEmpty()}?.joinToString("；",prefix="已保存可用资料。",postfix="。请对照原简历核对。")
    }
    fun detail(id:Long,actor:RecruitmentDb.Actor):Map<String,Any?> = owned(id,actor).let{row->
        val output=RecruitmentDb.jsonMap(row["output"])
        mapOf("id" to row["id"],"assetId" to row["assetId"],"state" to row["state"],"revision" to row["revision"],"phase" to RecruitmentDb.jsonMap(row["parseTrace"])["phase"],
            "result" to output.takeIf{row["state"]=="needs_review"||it.containsKey("baseInfo")}?.let{
                val data=ResumeRecord.data(null,it)
                it+mapOf("resumeData" to data,"resumeFields" to ResumeRecord.fields(data))
            },
            "errorCode" to row["errorCode"],"message" to if(row["errorCode"]=="PDF_PASSWORD_REQUIRED")"PDF需要打开密码，请使用正确密码解锁后重新上传"else when(row["state"]){"needs_review"->reviewMessage(output)?:"解析完成，请核对资料";"pending","running"->"正在解析简历";"unknown"->"解析结果尚未确认，请联系招聘人员核对";else->"自动解析暂未完成，可以手工补充资料"})
    }
    fun uploads(actor:RecruitmentDb.Actor,assetId:Long?=null):List<Map<String,Any?>> {
        if(actor.type!="candidate")JobRules.fail("请查看本人的简历",403)
        return RecruitmentDb.query("select a.id,a.file_name,a.found_time,a.upload_context->>'jobId' as job_id,a.upload_context->>'jobTitle' as job_title,a.upload_context->>'documentSubmitted' as auto_submitted,p.id as parse_id,p.state as parse_state,p.revision as parse_revision,(select r.id from hr_resume_version r where r.tenant_id=a.tenant_id and r.application_id=a.application_id and r.candidate_id=a.candidate_id and r.asset_id=a.id and r.confirmed=true order by r.version_no desc limit 1) as resume_version_id,(select app.id from hr_application app where app.tenant_id=a.tenant_id and app.application_id=a.application_id and app.candidate_id=a.candidate_id and app.snapshot->>'assetId'=a.id::text and app.archived=false order by app.found_time desc limit 1) as submitted_application_id from hr_asset a left join hr_resume_parse p on p.tenant_id=a.tenant_id and p.application_id=a.application_id and p.candidate_id=a.candidate_id and p.asset_id=a.id where a.tenant_id=? and a.application_id=? and a.candidate_id=? and a.kind='resume' and a.status='validated'"+(if(assetId==null)""else" and a.id=?")+" order by a.found_time desc,a.id desc limit 50",RecruitmentDb.scope+actor.id+(assetId?.let{listOf(it)}?:emptyList())).map{row->
            val submitted=row["autoSubmitted"]=="true"
            row+mapOf("autoSubmitted" to submitted,"stateLabel" to when(row["parseState"]){"pending","running"->"后台解析中";"needs_review"->if(submitted)"已解析保存"else if(row["resumeVersionId"]!=null)"已保存"else"待核对简历";"cancelled"->"已取消";null->"已上传";else->"等待招聘人员处理"})
        }
    }
    fun progress(id:Long,actor:RecruitmentDb.Actor):Map<String,Any?> {
        owned(id,actor)
        val task=RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_parse",id,"id,state,revision,parse_trace::text as parse_trace")
        val trace=RecruitmentDb.jsonMap(task["parseTrace"])
        return trace+mapOf("state" to task["state"],"revision" to task["revision"],"message" to (trace["message"]?:when(task["state"]){"pending"->"等待解析任务启动";"running"->"正在解析简历";"needs_review"->"解析完成，请核对资料";else->"解析未完成或没有过程记录，可重新解析后查看"}))
    }
    fun enqueue(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val id=RecruitmentDb.tx{db->enqueueTask(db,input,actor)}
        start(id)
        return detail(id,actor)
    }
    internal fun enqueueTask(db:org.anyline.service.AnylineService<*>,input:Map<String,Any?>,actor:RecruitmentDb.Actor,forcePdfImages:Boolean=false):Long {
        JobRules.rejectUnknown(input,setOf("assetId","id","expectedRevision"))
        val assetId=JobRules.positiveId(input["assetId"])
        val asset=RecruitmentDb.row(db,"hr_asset",assetId,"id,candidate_id,kind,status",true)
        if(actor.type=="employee")com.zz.platform.sd.hr.security.HrAccess.asset(actor,assetId)
        val offlineSystem=actor==RecruitmentDb.system&&RecruitmentDb.query(db,"select r.id from hr_offline_resume r join hr_asset a on a.id=r.asset_id and a.candidate_id=coalesce(r.claimed_by,r.candidate_id) and a.tenant_id=r.tenant_id and a.application_id=r.application_id where r.tenant_id=? and r.application_id=? and r.asset_id=? and r.state='awaiting_review' and r.archived=false and a.upload_context->>'offlineAutoParse'='true'",RecruitmentDb.scope+assetId).isNotEmpty()
        if((!offlineSystem&&actor.type!="employee"&&(asset["candidateId"].toString()!=actor.id.toString()||actor.type!="candidate"))||asset["kind"]!="resume"||asset["status"]!="validated")JobRules.fail("无权解析该简历",403)
        val existing=RecruitmentDb.query(db,"select id from hr_resume_parse where tenant_id=? and application_id=? and asset_id=?",RecruitmentDb.scope+assetId).firstOrNull()
        if(existing!=null && input["id"]==null)return JobRules.positiveId(existing["id"])
        if(input["id"]!=null){
            val current=owned(JobRules.positiveId(input["id"]),actor,true,db);RecruitmentRules.checkRevision(current,input)
            if(current["assetId"].toString()!=assetId.toString()||current["state"] !in setOf("blocked","failed","needs_manual","needs_review"))JobRules.fail("当前解析不能重启；解析中请等待，未知结果须先核对",409)
        }else if(input.containsKey("expectedRevision"))JobRules.fail("新增解析不需要修订号",400)
        val version=agents.current("parse",db)
        val nextRevision=if(existing==null)1 else owned(JobRules.positiveId(existing["id"]),actor,true,db)["revision"].toString().toInt()+1
        val queued=mapOf("revision" to nextRevision,"phase" to "queued","message" to if(version==null)"解析智能体尚未发布"else"等待解析任务启动")+
            (if(forcePdfImages)mapOf("forcePdfImages" to true)else emptyMap())
        val data=mapOf("candidateId" to JobRules.positiveId(asset["candidateId"]),"assetId" to assetId,"agentVersionId" to version?.get("id")?.let{JobRules.positiveId(it)},
            "state" to if(version==null)"blocked"else"pending","errorCode" to if(version==null)"PARSER_NOT_PUBLISHED"else null,"leaseUntil" to null,"parseTrace" to RecruitmentDb.encode(queued))
        return if(existing==null)RecruitmentDb.insert(db,"hr_resume_parse",data+mapOf("output" to null,"revision" to 1,"attempts" to 0),actor)
        else{val task=owned(JobRules.positiveId(existing["id"]),actor,true,db);RecruitmentDb.update(db,"hr_resume_parse",JobRules.positiveId(task["id"]),data+("revision" to task["revision"].toString().toInt()+1),actor);JobRules.positiveId(task["id"])}
    }
    internal fun start(id:Long) {
        if(!(Solon.cfg().get("solon.env")=="test"&&!Solon.cfg().getBool("hr.worker.enabled",false)))try{executor.execute{try{CandidateHolder.clear();PlatformHolder.clear();runOnce(id)}catch(e:Exception){FailureLog.warn("resume.parse.wake.failed",e,"parseId" to id)}finally{CandidateHolder.clear();PlatformHolder.clear()}}}catch(e:java.util.concurrent.RejectedExecutionException){FailureLog.warn("resume.parse.wake.rejected",e,"parseId" to id)}
    }
    /** The persisted completed intake is the outbox. No browser request is required to resume it. */
    internal fun enqueueOfflineUploads(onlyAssetId:Long?=null):List<Long> {
        val rows=RecruitmentDb.query("select r.id from hr_offline_resume r join hr_asset a on a.id=r.asset_id and a.candidate_id=coalesce(r.claimed_by,r.candidate_id) and a.tenant_id=r.tenant_id and a.application_id=r.application_id where r.tenant_id=? and r.application_id=? and r.state='awaiting_review' and r.archived=false and r.parse_id is null and a.status='validated' and a.upload_context->>'offlineAutoParse'='true'"+(if(onlyAssetId!=null)" and a.id=?"else"")+" order by r.found_time,r.id limit 30",RecruitmentDb.scope+(onlyAssetId?.let{listOf(it)}?:emptyList()))
        return rows.mapNotNull{item->RecruitmentDb.tx{db->
            val record=RecruitmentDb.query(db,"select id,asset_id from hr_offline_resume where tenant_id=? and application_id=? and id=? and state='awaiting_review' and archived=false and parse_id is null for update skip locked",RecruitmentDb.scope+JobRules.positiveId(item["id"])).firstOrNull()?:return@tx null
            val id=enqueueTask(db,mapOf("assetId" to record["assetId"]),RecruitmentDb.system)
            RecruitmentDb.update(db,"hr_offline_resume",JobRules.positiveId(record["id"]),mapOf("parseId" to id),RecruitmentDb.system)
            id
        }}
    }
    fun startOffline(assetId:Long) {
        if(Solon.cfg().get("solon.env")=="test"&&!Solon.cfg().getBool("hr.worker.enabled",false))return
        try{executor.execute{try{CandidateHolder.clear();PlatformHolder.clear();enqueueOfflineUploads(assetId).forEach{runOnce(it)}}catch(e:Exception){FailureLog.warn("resume.offline.enqueue.failed",e,"assetId" to assetId)}finally{CandidateHolder.clear();PlatformHolder.clear()}}}catch(e:java.util.concurrent.RejectedExecutionException){FailureLog.warn("resume.offline.enqueue.rejected",e,"assetId" to assetId)}
    }
    fun runOnce(onlyId:Long?=null){
        if(onlyId==null)enqueueOfflineUploads()
        val synchronous=Solon.cfg().get("solon.env")=="test"&&!Solon.cfg().getBool("hr.worker.enabled",false)
        if(!synchronous&&!slots.tryAcquire())return
        val claimed=try{listOfNotNull(claimNext(onlyId))}catch(e:Exception){if(!synchronous)slots.release();throw e}
        if(synchronous){claimed.forEach{process(it)};return}
        if(claimed.isEmpty()){slots.release();return}
        try{workers.execute{try{CandidateHolder.clear();PlatformHolder.clear();claimed.forEach{process(it)}}catch(e:Exception){FailureLog.error("resume.parse.worker.failed",e,"parseId" to claimed.firstOrNull()?.get("id"))}finally{CandidateHolder.clear();PlatformHolder.clear();slots.release()}}}
        catch(e:java.util.concurrent.RejectedExecutionException){slots.release();FailureLog.warn("resume.parse.submit.failed",e,"parseId" to claimed.firstOrNull()?.get("id"))}
    }
    /** Local private files are not shared just because the task database is shared. */
    internal fun claimNext(onlyId:Long?=null):Map<String,Any?>? {
        var cursor:Map<String,Any?>?=null
        while(true){
            val after=cursor
            val rows=RecruitmentDb.query("select p.id,p.found_time,a.storage_key from hr_resume_parse p join hr_asset a on a.id=p.asset_id and a.tenant_id=p.tenant_id and a.application_id=p.application_id where p.tenant_id=? and p.application_id=? and (p.state='pending' or p.state='running' and p.lease_until<=?)"+
                (if(onlyId!=null)" and p.id=?"else"")+(if(after!=null)" and (p.found_time,p.id)>(?,?)"else"")+" order by p.found_time,p.id limit 30",
                RecruitmentDb.scope+listOf(RecruitmentDb.now())+(onlyId?.let{listOf(it)}?:emptyList())+(after?.let{listOf(RecruitmentDb.instant(it["foundTime"]),JobRules.positiveId(it["id"]))}?:emptyList()))
            for(item in rows){
                if(!assets.localFileAvailable(item["storageKey"]))continue
                val claimed=RecruitmentDb.tx{db->
                    val task=RecruitmentDb.query(db,"select $columns from hr_resume_parse where tenant_id=? and application_id=? and id=? for update skip locked",RecruitmentDb.scope+JobRules.positiveId(item["id"])).firstOrNull()?:return@tx null
                    if(task["state"] !in setOf("pending","running"))return@tx null
                    // Check every image page before changing state, attempts or the lease.
                    if(!assets.resumeFilesAvailable(JobRules.positiveId(task["assetId"]),db))return@tx null
                    if(task["state"]=="running"){
                        if(task["leaseUntil"]==null||RecruitmentDb.instant(task["leaseUntil"])>RecruitmentDb.now())return@tx null
                        val durable=RecruitmentDb.query(db,"select s.id from hr_agent_step_execution s join hr_agent_task t on t.call_id=s.id and t.tenant_id=s.tenant_id and t.application_id=s.application_id where s.tenant_id=? and s.application_id=? and s.source_type='candidate_resume' and s.source_id=? and s.source_revision=? and s.attempt=? limit 1",RecruitmentDb.scope+listOf(JobRules.positiveId(task["id"]),task["revision"],task["attempts"])).isNotEmpty()
                        if(durable){RecruitmentDb.update(db,"hr_resume_parse",JobRules.positiveId(task["id"]),mapOf("leaseUntil" to RecruitmentDb.now().plusMinutes(5)),RecruitmentDb.system);return@tx task}
                        RecruitmentDb.update(db,"hr_resume_parse",JobRules.positiveId(task["id"]),mapOf("state" to "unknown","leaseUntil" to null,"errorCode" to "PARSE_RESULT_UNKNOWN"),RecruitmentDb.system)
                        RecruitmentDb.updateWhere(db,"hr_agent_step_execution",mapOf("state" to "unknown","errorCode" to "PARSE_LEASE_EXPIRED"),"source_type='candidate_resume' and source_id=? and state='running'",listOf(JobRules.positiveId(task["id"])),RecruitmentDb.system)
                        return@tx null
                    }
                    val attempt=task["attempts"].toString().toInt()+1
                    RecruitmentDb.update(db,"hr_resume_parse",JobRules.positiveId(task["id"]),mapOf("state" to "running","attempts" to attempt,"leaseUntil" to RecruitmentDb.now().plusMinutes(5)),RecruitmentDb.system)
                    task+("attempts" to attempt)
                }
                if(claimed!=null)return claimed
            }
            if(rows.size<30||onlyId!=null)return null
            cursor=rows.last()
        }
    }
    private fun process(task:Map<String,Any?>){
        val id=JobRules.positiveId(task["id"]);var stepId:Long?=null;var writebackReady=false
        val forcePdfImages=RecruitmentDb.jsonMap(task["parseTrace"])["forcePdfImages"]==true
        val trace=ResumeParseTrace(task["revision"].toString().toInt(),task["attempts"].toString().toInt(),forcePdfImages);var lastWrite=0L
        fun progress(force:Boolean=false){val now=System.nanoTime();if(!force&&now-lastWrite<300000000)return;lastWrite=now
            RecruitmentDb.tx{db->RecruitmentDb.updateWhere(db,"hr_resume_parse",mapOf("parseTrace" to RecruitmentDb.encode(trace.snapshot())),"id=? and revision=? and attempts=? and state in ('running','unknown')",listOf(id,task["revision"],task["attempts"]),RecruitmentDb.system)}}
        try {
            trace.metadata(mapOf("message" to "正在读取简历原文件"));progress(true)
            val actor=RecruitmentDb.Actor(JobRules.positiveId(task["candidateId"]),"候选人","candidate")
            val (asset,bytes)=assets.resumeBytes(JobRules.positiveId(task["assetId"]),actor)
            val version=RecruitmentDb.row(RecruitmentDb.db(),"hr_agent_version",JobRules.positiveId(task["agentVersionId"]),"id,agent_id,kind,prompt,contract_version,model_snapshot::text as model_snapshot,model_snapshots::text as model_snapshots")
            val agent=agents.row(JobRules.positiveId(version["agentId"]))
            if(version["kind"]!="parse"||version["contractVersion"]!="hr-ai-v1"||agent["status"]!="published")JobRules.fail("简历解析智能体尚未就绪",503)
            val extension=asset["fileName"].toString().substringAfterLast('.').lowercase()
            val grouped=RecruitmentDb.jsonMap(asset["uploadContext"])["imageGroup"]==true
            val groupFiles=if(grouped)assets.resumeImages(asset,actor)else emptyList()
            val mixed=groupFiles.any{it.first["fileName"].toString().substringAfterLast('.').lowercase() !in setOf("png","jpg","jpeg")}
            val groupMedia=if(mixed)ResumeFileGroupMedia.prepare(groupFiles,forcePdfImages,documents::inspect)else null
            if(groupMedia?.reason!=null){trace.metadata(mapOf("phase" to "incomplete","message" to if(groupMedia.reason=="PDF_PASSWORD_REQUIRED")"同组PDF需要打开密码，请先使用正确密码解锁该文件后重新上传"else "同组文件暂不能全部自动解析，需要人工核对"));complete(task,"needs_manual",groupMedia.reason,trace.snapshot("needs_manual"));return}
            val image=extension in setOf("png","jpg","jpeg")
            val document=when{
                image||mixed->emptyMap()
                forcePdfImages&&extension=="pdf"->mapOf("state" to "ready","requiresImages" to true,"imageReason" to "PDF_IMAGE_MODE_REQUESTED")
                else->documents.inspect(extension,bytes)
            }
            if(!image&&!mixed&&document["state"]!="ready"){trace.metadata(mapOf("phase" to "incomplete","message" to (document["message"]?:"文件暂不能自动解析，需要人工核对")));complete(task,"needs_manual",document["reason"].toString(),trace.snapshot("needs_manual"));return}
            val model=try{router.published(version,"resume:$id:${task["revision"]}:${task["attempts"]}"){candidate->
                if(groupMedia!=null)groupMedia.images.isEmpty()||candidate["imageInputEnabled"]==true else ResumeMedia.compatible(candidate,extension,document)}}catch(e:com.zz.platform.sd.core.exception.ZZException){
                if(e.code==503&&(document["requiresImages"]==true||forcePdfImages&&groupMedia?.images?.isNotEmpty()==true))JobRules.fail("此PDF需要转图解析，请绑定已通过连接测试且开启图片输入的模型",503)
                if(e.code==503&&extension=="pdf"&&document["textAvailable"]!=true)JobRules.fail("扫描PDF没有可用模型，请绑定已通过连接测试且开启图片输入或PDF直读的模型",503)
                throw e
            }
            trace.metadata(mapOf("agentName" to agent["name"],"modelName" to model["name"]))
            var pdf:LlmRules.PdfInput?=null;var images:List<LlmRules.ImageInput> = emptyList()
            val input:Map<String,Any?>;val native:Boolean
            if(groupMedia!=null){
                input=groupMedia.input;images=groupMedia.images;native=images.isNotEmpty()
            }else if(extension in setOf("png","jpg","jpeg")){
                if(model["imageInputEnabled"]!=true)JobRules.fail("绑定模型不支持截图解析",503)
                val pages=assets.resumeImages(asset,actor)
                input=ResumeMedia.input("image",pages.size)+mapOf("pages" to pages.mapIndexed{index,page->mapOf("page" to index+1,"fileName" to page.first["fileName"] )})
                images=pages.map{LlmRules.ImageInput(it.second,it.first["mimeType"].toString())};native=true
            }else{
                val pdfImages=extension=="pdf"&&(document["requiresImages"]==true||model["pdfInputMode"]!="file"&&document["textAvailable"]!=true)
                native=extension=="pdf"&&(model["pdfInputMode"]=="file"||pdfImages)
                if(pdfImages){
                    trace.metadata(mapOf("phase" to "converting","message" to "正在将PDF按页转换为图片"));progress(true)
                    val rendered=documents.inspect("pdf-images",bytes)
                    if(rendered["state"]!="ready"){trace.metadata(mapOf("phase" to "incomplete","message" to (rendered["message"]?:"PDF转图未完成，需要人工核对")));complete(task,"needs_manual",rendered["reason"].toString(),trace.snapshot("needs_manual"));return}
                    images=(rendered["images"] as List<*>).map{raw->val page=RecruitmentDb.jsonMap(raw);LlmRules.ImageInput(java.util.Base64.getDecoder().decode(page["data"].toString()),page["mimeType"].toString())}
                    input=ResumeMedia.input("pdf",images.size)+mapOf("inputMode" to "rendered_images","imageReason" to document["imageReason"])
                }
                else if(native){input=ResumeMedia.input("pdf",document["pageCount"].toString().toInt());pdf=LlmRules.PdfInput(bytes)}
                else{if(document["textAvailable"]!=true){trace.metadata(mapOf("phase" to "incomplete","message" to "未提取到文字，需要人工核对"));complete(task,"needs_manual","NO_EXTRACTABLE_TEXT",trace.snapshot("needs_manual"));return};input=mapOf("textBlocks" to document["textBlocks"])}
            }
            val prompt=version["prompt"].toString()+"\n"+if(native)ResumeMedia.instructionsFor(version["prompt"].toString())+ (if(mixed)" 文件按pages顺序排列；textBlocks为文档文字，imageIndex为附件图片从1开始的编号，证据使用pages中的page编号。"else "") else ResumeSections.textInstructions
            stepId=calls.start(JobRules.positiveId(version["agentId"]),JobRules.positiveId(version["id"]),"parse","candidate_resume",id,task["revision"].toString().toInt(),task["attempts"].toString().toInt(),prompt=prompt,input=input+mapOf("fileName" to asset["fileName"],"assetId" to asset["id"]),model=model)
            trace.metadata(mapOf("phase" to "calling","message" to "智能体正在流式解析简历"));progress(true)
            val result=calls.execute(requireNotNull(stepId),model,prompt,input,pdf,images)
            trace.metadata(mapOf("phase" to "validating","message" to "正在校验并保存解析结果"));progress(true)
            val modelOutput=RecruitmentDb.jsonMap(result["output"])
            ResumeSections.requireRequested(version["prompt"].toString(),modelOutput)
            val fieldIssues=linkedSetOf<String>()
            val checked=if(native)ResumeMedia.validate(modelOutput,input,fieldIssues::add)
                else AgentContracts.validate("parse",modelOutput,input,fieldIssues::add)+mapOf("evidenceSource" to "extracted_text","textBlocks" to input["textBlocks"],"requiresHumanReview" to true)
            val parsedOutput=if(fieldIssues.isEmpty())checked else checked+("validationWarnings" to fieldIssues.toList())
            writebackReady=true
            var output=parsedOutput
            // Persist extracted facts before the optional next stage. Provider results remain durable.
            RecruitmentDb.tx{db->RecruitmentDb.updateWhere(db,"hr_resume_parse",mapOf("output" to RecruitmentDb.encode(output)),"id=? and revision=? and attempts=? and state='running'",listOf(id,task["revision"],task["attempts"]),RecruitmentDb.system)}
            calls.finish(requireNotNull(stepId),"succeeded",result,output)
            val intake=RecruitmentDb.query("select id,job_id,recommend_jobs,founder,founder_name from hr_offline_resume where tenant_id=? and application_id=? and parse_id=? and state='awaiting_review' and archived=false",RecruitmentDb.scope+id).firstOrNull()
            if(intake?.get("recommendJobs")==true&&intake["jobId"]==null){
                trace.metadata(mapOf("phase" to "recommending","message" to "简历解析完成，正在推荐合适职位"));progress(true)
                output=output+("jobRecommendation" to recommend(task,intake,output))
            }
            RecruitmentDb.tx{db->submissions.lockParents(db,JobRules.positiveId(task["assetId"]),JobRules.positiveId(task["candidateId"]));val current=RecruitmentDb.row(db,"hr_resume_parse",id,columns,true);val source=RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(task["assetId"]),"id,status,candidate_id")
                val valid=current["state"] in setOf("running","unknown")&&current["revision"].toString()==task["revision"].toString()&&current["attempts"].toString()==task["attempts"].toString()&&source["status"]=="validated"&&source["candidateId"].toString()==task["candidateId"].toString()
                RecruitmentDb.update(db,"hr_agent_step_execution",requireNotNull(stepId),mapOf("state" to if(valid)"succeeded"else"stale_result","output" to RecruitmentDb.encode(parsedOutput),"usage" to RecruitmentDb.encode(result["usage"]),"providerReference" to result["providerReference"],"latencyMs" to result["latencyMs"],"finishedAt" to RecruitmentDb.now()),RecruitmentDb.system)
                RecruitmentDb.updateWhere(db,"hr_agent_task",mapOf("outcome" to if(valid)"succeeded"else"stale_result"),"call_id=? and state='completed' and outcome='succeeded'",listOf(requireNotNull(stepId)),RecruitmentDb.system)
                if(valid){trace.metadata(mapOf("phase" to "completed","message" to (reviewMessage(parsedOutput)?:"解析完成，已保存简历信息")));RecruitmentDb.update(db,"hr_resume_parse",id,mapOf("state" to "needs_review","output" to RecruitmentDb.encode(output),"leaseUntil" to null,"errorCode" to null,"parseTrace" to RecruitmentDb.encode(trace.snapshot("needs_review")))+ResumeRecord.storage(ResumeRecord.data(null,output)),RecruitmentDb.system);submissions.finish(db,JobRules.positiveId(task["assetId"]),id,current["revision"].toString().toInt(),output)}}
        }catch(e:Exception){
            FailureLog.warn("resume.parse.execute.failed",e,"parseId" to id,"assetId" to task["assetId"])
            if(writebackReady&&e is com.zz.platform.sd.core.exception.ZZException&&e.code==500){RecruitmentDb.tx{db->RecruitmentDb.updateWhere(db,"hr_resume_parse",mapOf("state" to "running","leaseUntil" to RecruitmentDb.now().plusSeconds(30),"errorCode" to "RESULT_WRITEBACK_PENDING"),"id=? and revision=? and attempts=? and state in ('running','unknown')",listOf(id,task["revision"],task["attempts"]),RecruitmentDb.system)};return}
            val state=if(e is java.io.IOException||e is InterruptedException||(e is com.zz.platform.sd.core.exception.ZZException&&e.code==504))"unknown"else if(e is com.zz.platform.sd.core.exception.ZZException&&e.code==503)"blocked"else"failed"
            stepId?.let{sid->calls.failure(sid,e)}
            trace.metadata(mapOf("phase" to "incomplete","message" to ((e as? com.zz.platform.sd.core.exception.ZZException)?.message?:"解析连接中断，已收到的内容不完整")))
            complete(task,state,"RESUME_PARSE_NOT_COMPLETED",trace.snapshot(state))}
    }
    internal fun recommend(task:Map<String,Any?>,intake:Map<String,Any?>,resume:Map<String,Any?>):Map<String,Any?> {
        val id=JobRules.positiveId(task["id"])
        val actor=RecruitmentDb.Actor(JobRules.positiveId(intake["founder"]),intake["founderName"].toString(),"employee")
        var activeCall:Long?=null
        return try {
            com.zz.platform.sd.hr.security.HrAccess.requireEmployee(actor)
            val allowed=com.zz.platform.sd.hr.security.HrAccess.jobIds(actor,setOf(com.zz.platform.sd.hr.security.HrAccess.RECRUITER))
            val assetId=task["assetId"]?:intake["assetId"]?:intake["id"]?.let{RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",JobRules.positiveId(it),"asset_id")["assetId"]}
            val context=assetId?.let{RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(it),"upload_context::text as upload_context")["uploadContext"])}.orEmpty()
            val selected=OfflineRecommendationScope.ids(context["recommendJobIds"])
            if(selected.isEmpty())JobRules.fail("未选择备选职位，请人工选择职位后确认收录",503)
            val jobs=RecruitmentDb.query("select j.id,j.revision,j.internal_note,j.published_version_id,v.snapshot::text as snapshot from hr_job j join hr_job_version v on v.id=j.published_version_id and v.job_id=j.id and v.tenant_id=j.tenant_id and v.application_id=j.application_id where j.tenant_id=? and j.application_id=? and j.status='published' and j.archived=false and j.id in (${selected.joinToString{"?"}})"+(if(allowed==null)""else" and j.id in (${allowed.ifEmpty{listOf(-1L)}.joinToString{"?"}})")+" order by j.id",RecruitmentDb.scope+selected.map{it.toLong()}+(allowed?.ifEmpty{listOf(-1L)}?:emptyList())).map{com.zz.platform.sd.hr.ai.AgentJobContext.capture(RecruitmentDb.jsonMap(it["snapshot"]),it["id"],it["publishedVersionId"],it)+mapOf("jobId" to it["id"].toString(),"jobVersionId" to it["publishedVersionId"].toString())}
            if(jobs.isEmpty())JobRules.fail("所选备选职位已停招或无权查看，请人工选择职位后确认收录",503)
            val version=agents.current("recommend")?:JobRules.fail("请先配置并发布“职位推荐”智能体；简历资料已保留，可人工选择职位",503)
            val rankings=mutableListOf<Map<String,Any?>>()
            for((index,batch) in jobs.chunked(JobRecommendationContract.MAX_JOBS).withIndex()){
                val key="offline-recommend:$id:${task["revision"]}:${task["attempts"]}:$index"
                val previous=RecruitmentDb.query("select s.id,s.input::text as input,s.prompt_snapshot,s.agent_version_id from hr_agent_step_execution s where s.tenant_id=? and s.application_id=? and s.idempotency_key=?",RecruitmentDb.scope+key).firstOrNull()
                val input=previous?.let{RecruitmentDb.jsonMap(it["input"])}?:AgentContracts.prepareInput("recommend",mapOf("jobs" to batch,"resumeData" to ResumeRecord.data(null,resume)))
                val inputJobs=(input["jobs"] as? List<*>)?.map{RecruitmentDb.jsonMap(it)["jobId"].toString()}.orEmpty()
                if(inputJobs.toSet()!=batch.map{it["jobId"].toString()}.toSet())JobRules.fail("备选职位授权或招聘状态已变化，请人工选择职位",503)
                val model=router.published(version,key)
                val prompt=previous?.get("promptSnapshot")?.toString()?:AgentContracts.instructions("recommend",version["prompt"].toString())
                activeCall=calls.start(JobRules.positiveId(version["agentId"]),JobRules.positiveId(version["id"]),"recommend","candidate_resume",id,task["revision"].toString().toInt(),task["attempts"].toString().toInt(),prompt=prompt,input=input,model=model,requestKey=key)
                val result=calls.execute(requireNotNull(activeCall),model,prompt,input)
                val report=AgentContracts.validate("recommend",RecruitmentDb.jsonMap(result["output"]),input)
                calls.finish(requireNotNull(activeCall),"succeeded",result,report)
                rankings+=(report["rankings"] as List<*>).map{RecruitmentDb.jsonMap(it)}
                activeCall=null
            }
            mapOf("state" to "succeeded","rankings" to rankings.sortedWith(compareByDescending<Map<String,Any?>>{(it["score"] as? Number)?.toDouble()?:-1.0}.thenBy{it["jobId"].toString()}),"message" to "推荐完成，请核对后选择具体职位")
        }catch(e:Exception){
            activeCall?.let{calls.failure(it,e)}
            FailureLog.warn("resume.offline.recommend.failed",e,"parseId" to id)
            mapOf("state" to (if(e is java.io.IOException||e is InterruptedException)"unknown"else if(e is com.zz.platform.sd.core.exception.ZZException&&e.code==503)"blocked"else"failed"),"message" to ((e as? com.zz.platform.sd.core.exception.ZZException)?.message?:"职位推荐未完成，请查看调用记录并人工选择职位"))
        }
    }
    private fun complete(task:Map<String,Any?>,state:String,code:String,trace:Map<String,Any?>){RecruitmentDb.tx{db->submissions.lockParents(db,JobRules.positiveId(task["assetId"]),JobRules.positiveId(task["candidateId"]));val id=JobRules.positiveId(task["id"]);val current=RecruitmentDb.row(db,"hr_resume_parse",id,columns,true)
        if(current["state"] in setOf("running","unknown")&&current["revision"].toString()==task["revision"].toString()&&current["attempts"].toString()==task["attempts"].toString()){
            RecruitmentDb.update(db,"hr_resume_parse",id,mapOf("state" to state,"leaseUntil" to null,"errorCode" to code,"parseTrace" to RecruitmentDb.encode(trace)),RecruitmentDb.system)
            submissions.incomplete(db,JobRules.positiveId(current["assetId"]),id)
        }}}
}
