package com.zz.platform.sd.hr.offer

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import com.zz.platform.sd.core.holder.PlatformHolder
import org.noear.solon.Solon
import org.noear.solon.core.event.AppLoadEndEvent
import org.noear.solon.core.event.EventListener
import org.noear.solon.annotation.*
import org.noear.solon.core.handle.DownloadedFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Durable, bounded conversion queue; no conversion runs inside an Anyline transaction. */
// Anyline registers its default service in AppLoadEndEvent at index 0.
@Component(index = 1000)
class OfferDocumentJobs(private val offers:OfferService,private val auth:CandidateAuth) : EventListener<AppLoadEndEvent> {
    private val executor=Executors.newSingleThreadScheduledExecutor{r->Thread(r,"hr-offer-documents").apply{isDaemon=true}}
    private val base=Path.of(".local/private-offer-documents").toAbsolutePath().normalize()
    private val columns="id,source_scope,source_id,source_revision,content_hash,render_version,draft,payload::text as payload,state,attempts,lease_until,attempt_token,storage_key,error_message"
    override fun onEvent(event:AppLoadEndEvent){
        val interval=Solon.cfg().get("hr.offer.documents.interval-seconds","3").toLongOrNull()
        require(interval!=null&&interval>0){"hr.offer.documents.interval-seconds must be a positive integer"}
        executor.scheduleWithFixedDelay({runSafely()},3,interval,TimeUnit.SECONDS)
    }
    @Destroy fun destroy(){executor.shutdownNow()}
    private fun enabled()=Solon.cfg().getBool("hr.recruitment.enabled",false)&&Solon.cfg().getBool("hr.offer.documents.enabled",true)
    private fun runSafely(){if(!enabled())return;try{CandidateHolder.clear();PlatformHolder.clear();runOnce()}catch(e:Exception){FailureLog.warn("offer.document.poll.failed",e)}finally{CandidateHolder.clear();PlatformHolder.clear()}}
    fun create(input:Map<String,Any?>,actor:RecruitmentDb.Actor,candidate:Boolean=false):Map<String,Any?> {
        if(!enabled())JobRules.fail("文书导出暂未启用",503)
        JobRules.rejectUnknown(input,setOf("scope","id","versionId","expectedRevision","data","documentJson","content","name","retry"))
        val scope=input["scope"]?.toString()?:"version"
        if(candidate&&scope!="version")JobRules.fail("只能导出本人已发出的Offer",403)
        var sourceId=0L;var revision=0;var draft=true;var title="Offer模板";var doc:Map<String,Any?>
        when(scope){
            "template"->{HrAccess.requireEmployee(actor)
                val detail=input["id"]?.let{offers.templateDetail(mapOf("id" to it),actor)}
                if(detail!=null){sourceId=JobRules.positiveId(detail["id"]);revision=detail["revision"].toString().toInt();if(input["expectedRevision"]!=null&&input["expectedRevision"].toString()!=revision.toString())JobRules.fail("模板已更新，请刷新",409)}
                val version=(detail?.get("versions") as? List<*>)?.firstOrNull()?.let{OfferDocument.map(it)}.orEmpty()
                doc=OfferDocument.read(input["documentJson"]?:version["documentJson"],input["content"]?.toString()?:version["content"]?.toString().orEmpty())
                title=(input["name"]?.toString()?:detail?.get("name")?.toString()?:title).take(120)
            }
            "draft","version"->{sourceId=JobRules.positiveId(input["id"])
                val detail=offers.detail(mapOf("id" to sourceId)+(input["versionId"]?.let{mapOf("versionId" to it)}?:emptyMap()),actor,candidate)
                if(detail.isEmpty())JobRules.fail("Offer尚未发出",409)
                title="${detail["candidateName"]?:"录用"} Offer"
                if(scope=="draft"){
                    if(candidate||detail["state"]!="draft")JobRules.fail("只能预览当前草稿",409)
                    revision=detail["revision"].toString().toInt();if(input["expectedRevision"]?.toString()!=revision.toString())JobRules.fail("草稿已更新，请重新打开",409)
                    val rendered=offers.preview(mapOf("id" to sourceId)+(input["data"]?.let{mapOf("data" to it)}?:emptyMap()),actor)
                    doc=OfferDocument.read(rendered["documentJson"],normaliseVariables=false)
                    val saved=offers.preview(mapOf("id" to sourceId),actor)
                    draft=RecruitmentDb.jsonMap(detail["approval"])["status"]!="approved"||detail["approvedRevision"]?.toString()!=revision.toString()||saved["documentHash"]!=rendered["documentHash"]
                }else{
                    val version=OfferDocument.map(detail["version"]);if(version.isEmpty())JobRules.fail("版本不存在",404)
                    val snapshot=RecruitmentDb.jsonMap(version["snapshot"])
                    snapshot["documentExportId"]?.let{existing->val task=RecruitmentDb.row(RecruitmentDb.db(),"hr_offer_document_task",JobRules.positiveId(existing),columns);access(task,actor);if(task["state"]=="succeeded")return result(task)}
                    sourceId=JobRules.positiveId(version["id"]);revision=version["versionNo"].toString().toInt();draft=false
                    doc=OfferDocument.read(snapshot["documentJson"],snapshot["body"]?.toString().orEmpty(),normaliseVariables=false)
                }
            }
            else->JobRules.fail("文书来源无效",400)
        }
        if(OfferDocument.text(doc).isBlank())JobRules.fail("请先填写文书正文",400)
        if(scope=="template")OfferDocument.variables(doc)
        val hash=OfferDocument.hash(doc)
        val task=RecruitmentDb.tx{db->
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("offer-doc:$scope:$sourceId:$revision:$hash:$draft"))
            var current=RecruitmentDb.query(db,"select $columns from hr_offer_document_task where tenant_id=? and application_id=? and source_scope=? and source_id=? and source_revision=? and content_hash=? and render_version=? and draft=?",RecruitmentDb.scope+listOf(scope,sourceId,revision,hash,OfferDocument.RENDERER,draft)).firstOrNull()
            if(current==null){val id=RecruitmentDb.insert(db,"hr_offer_document_task",mapOf("sourceScope" to scope,"sourceId" to sourceId,"sourceRevision" to revision,"contentHash" to hash,"renderVersion" to OfferDocument.RENDERER,"draft" to draft,"payload" to RecruitmentDb.encode(mapOf("document" to doc,"title" to title)),"state" to "pending","attempts" to 0,"availableAt" to RecruitmentDb.now()),actor);current=RecruitmentDb.row(db,"hr_offer_document_task",id,columns)}
            else if(current["state"]=="failed"&&input["retry"]==true){RecruitmentDb.update(db,"hr_offer_document_task",JobRules.positiveId(current["id"]),mapOf("state" to "pending","attempts" to 0,"errorMessage" to null,"availableAt" to RecruitmentDb.now()),actor);current=current+("state" to "pending")}
            current
        }
        executor.execute{runSafely()}
        return result(task)
    }
    private fun access(task:Map<String,Any?>,actor:RecruitmentDb.Actor){
        val id=task["sourceId"].toString().toLongOrNull()?:JobRules.fail("文书来源无效",403)
        when(task["sourceScope"]){
            "template"->HrAccess.requireEmployee(actor)
            "draft"->{
                if(actor.type=="candidate"){
                    val version=RecruitmentDb.query("select offer_id,id from hr_offer_version where tenant_id=? and application_id=? and snapshot->>'documentExportId'=?",RecruitmentDb.scope+task["id"].toString()).firstOrNull()?:JobRules.fail("文书尚未发出",403)
                    offers.detail(mapOf("id" to version["offerId"],"versionId" to version["id"]),actor,true)
                }else offers.detail(mapOf("id" to id),actor)
            }
            "version"->{val version=RecruitmentDb.row(RecruitmentDb.db(),"hr_offer_version",id,"id,offer_id");offers.detail(mapOf("id" to version["offerId"],"versionId" to id),actor,actor.type=="candidate")}
            else->JobRules.fail("文书来源无效",403)
        }
    }
    private fun result(task:Map<String,Any?>)=mapOf("taskId" to task["id"],"state" to task["state"],"draft" to task["draft"],"contentHash" to task["contentHash"],"errorMessage" to task["errorMessage"])
    fun status(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("taskId","format"))
        val task=RecruitmentDb.row(RecruitmentDb.db(),"hr_offer_document_task",JobRules.positiveId(input["taskId"]),columns);access(task,actor)
        val format=input["format"]?.toString();if(format==null||task["state"]!="succeeded")return result(task)
        if(format !in setOf("pdf","docx"))JobRules.fail("导出格式无效",400)
        val token=auth.secret();RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_offer_document_ticket",mapOf("taskId" to JobRules.positiveId(task["id"]),"format" to format,"principalId" to actor.id,"principalName" to actor.name,"principalType" to actor.type,"sourceSessionId" to if(actor.type=="candidate")CandidateHolder.get().sessionId else null,"tokenHash" to auth.hash(token),"expiresAt" to RecruitmentDb.now().plusSeconds(60)),actor)}
        return result(task)+mapOf("ticket" to token,"path" to "/candidate-assets/offer-document","fileName" to (if(task["draft"]==true)"草稿-"else"")+"Offer-${task["id"]}.$format")
    }
    fun content(token:String):DownloadedFile {
        if(token.length !in 40..100)JobRules.fail("文书授权无效",401)
        val ticket=RecruitmentDb.query("select id,task_id,format,principal_id,principal_name,principal_type,source_session_id from hr_offer_document_ticket where tenant_id=? and application_id=? and token_hash=? and expires_at>? and used_at is null",RecruitmentDb.scope+listOf(auth.hash(token),RecruitmentDb.now())).firstOrNull()?:JobRules.fail("文书授权已过期，请重新下载",401)
        val actor=RecruitmentDb.Actor(JobRules.positiveId(ticket["principalId"]),ticket["principalName"].toString(),ticket["principalType"].toString())
        ticket["sourceSessionId"]?.let{if(RecruitmentDb.query("select id from hr_candidate_session where tenant_id=? and application_id=? and id=? and candidate_id=? and revoked_at is null and expires_at>?",RecruitmentDb.scope+listOf(JobRules.positiveId(it),actor.id,RecruitmentDb.now())).isEmpty())JobRules.fail("候选人登录已失效",401)}
        val task=RecruitmentDb.row(RecruitmentDb.db(),"hr_offer_document_task",JobRules.positiveId(ticket["taskId"]),columns);access(task,actor)
        if(task["state"]!="succeeded")JobRules.fail("文书尚未准备完成",409)
        val key=task["storageKey"].toString();if(!Regex("[a-f0-9-]{36}").matches(key))JobRules.fail("文书不可用",404)
        val format=ticket["format"].toString();val file=base.resolve(key).resolve("Offer.$format");if(!Files.isRegularFile(file)||Files.isSymbolicLink(file))JobRules.fail("文书文件不可用",404)
        RecruitmentDb.tx{db->val locked=RecruitmentDb.row(db,"hr_offer_document_ticket",JobRules.positiveId(ticket["id"]),"id,used_at,expires_at",true);if(locked["usedAt"]!=null||RecruitmentDb.instant(locked["expiresAt"])<=RecruitmentDb.now())JobRules.fail("文书授权已使用或过期",401);RecruitmentDb.update(db,"hr_offer_document_ticket",JobRules.positiveId(ticket["id"]),mapOf("usedAt" to RecruitmentDb.now()),actor)}
        return DownloadedFile(if(format=="pdf")"application/pdf"else"application/vnd.openxmlformats-officedocument.wordprocessingml.document",Files.newInputStream(file),(if(task["draft"]==true)"草稿-"else"")+"Offer.$format")
    }
    internal fun runOnce(){
        val task=RecruitmentDb.tx{db->
            val row=RecruitmentDb.query(db,"select $columns from hr_offer_document_task where tenant_id=? and application_id=? and ((state='pending' and available_at<=?) or (state='running' and lease_until<=?)) order by available_at,id limit 1 for update skip locked",RecruitmentDb.scope+listOf(RecruitmentDb.now(),RecruitmentDb.now())).firstOrNull()?:return@tx null
            val token=UUID.randomUUID().toString();val attempts=row["attempts"].toString().toInt()+1
            if(attempts>3){RecruitmentDb.update(db,"hr_offer_document_task",JobRules.positiveId(row["id"]),mapOf("state" to "failed","errorMessage" to "转换任务多次中断，请重新生成"),RecruitmentDb.system);return@tx null}
            RecruitmentDb.update(db,"hr_offer_document_task",JobRules.positiveId(row["id"]),mapOf("state" to "running","attempts" to attempts,"attemptToken" to token,"leaseUntil" to RecruitmentDb.now().plusMinutes(2)),RecruitmentDb.system)
            row+mapOf("attemptToken" to token,"attempts" to attempts)
        }?:return
        var work:Path?=null
        try{
            val payload=RecruitmentDb.jsonMap(task["payload"]);val doc=OfferDocument.read(payload["document"],normaliseVariables=false)
            Files.createDirectories(base);Files.setPosixFilePermissions(base,PosixFilePermissions.fromString("rwx------"))
            val key=UUID.randomUUID().toString();work=Files.createDirectory(base.resolve(key));Files.setPosixFilePermissions(work,PosixFilePermissions.fromString("rwx------"))
            val word=work.resolve("Offer.docx");Files.write(word,OfferDocumentWriter.docx(doc,task["draft"]==true,payload["title"].toString()));Files.setPosixFilePermissions(word,PosixFilePermissions.fromString("rw-------"))
            val executable=Solon.cfg().get("hr.offer.documents.soffice")?.takeIf{it.isNotBlank()}?:"soffice"
            OfferDocumentWriter.pdf(word,work,executable);val pdf=work.resolve("Offer.pdf");Files.setPosixFilePermissions(pdf,PosixFilePermissions.fromString("rw-------"))
            org.apache.pdfbox.Loader.loadPDF(pdf.toFile()).use{if(it.numberOfPages==0)error("PDF没有页面")}
            val saved=RecruitmentDb.tx{db->RecruitmentDb.updateWhere(db,"hr_offer_document_task",mapOf("state" to "succeeded","storageKey" to key,"errorMessage" to null,"leaseUntil" to null),"id=? and state='running' and attempt_token=?",listOf(JobRules.positiveId(task["id"]),task["attemptToken"]),RecruitmentDb.system)}
            if(saved>0)work=null
        }catch(e:Exception){
            FailureLog.warn("offer.document.convert.failed",e,"taskId" to task["id"],"attempt" to task["attempts"])
            val attempts=task["attempts"].toString().toInt();val message=if(e is java.io.IOException)"无法启动文书转换器，请检查LibreOffice配置"else "文书生成失败，请检查文档、转换器和中文字体后重试"
            RecruitmentDb.tx{db->RecruitmentDb.updateWhere(db,"hr_offer_document_task",mapOf("state" to if(attempts<3)"pending"else"failed","errorMessage" to message,"leaseUntil" to null,"availableAt" to RecruitmentDb.now().plusSeconds(10)),"id=? and state='running' and attempt_token=?",listOf(JobRules.positiveId(task["id"]),task["attemptToken"]),RecruitmentDb.system)}
        }finally{work?.let{dir->Files.walk(dir).use{paths->paths.sorted(Comparator.reverseOrder()).forEach{Files.deleteIfExists(it)}}}}
    }
}
