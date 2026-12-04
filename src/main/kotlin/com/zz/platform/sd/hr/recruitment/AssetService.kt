package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component
import org.noear.solon.core.handle.DownloadedFile
import org.noear.solon.core.handle.UploadedFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID
import java.util.zip.ZipInputStream

@Component
class AssetService(private val auth:CandidateAuth) {
    private val base=Path.of(".local/private-assets").toAbsolutePath().normalize()
    fun uploadTicket(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("fileName","size","purpose","interviewId","jobId","isReferral","referrerName"))
        val name=RecruitmentRules.filename(RecruitmentRules.text(input,"fileName",180,true))
        val purpose=input["purpose"]?.toString()?:"resume"
        val max=if(purpose=="photo")2*1024*1024 else 10*1024*1024
        val size=JobRules.integer(input["size"],"文件大小",1,max)
        if(purpose !in setOf("resume","photo"))JobRules.fail("文件用途无效",400)
        val extension=name.substringAfterLast('.',"").lowercase()
        if(purpose=="resume" && extension !in setOf("pdf","docx","doc","png","jpg","jpeg") || purpose=="photo" && extension !in setOf("png","jpg","jpeg"))JobRules.fail("不支持此文件格式",400)
        val interviewId=input["interviewId"]?.let{JobRules.positiveId(it)}
        if(purpose=="photo") {
            if(interviewId==null)JobRules.fail("缺少面试归属",400)
            val interview=RecruitmentDb.query("select id from hr_interview where tenant_id=? and application_id=? and id=? and candidate_id=? and state='active'",RecruitmentDb.scope+listOf(interviewId,actor.id)).firstOrNull()?:JobRules.fail("面试未开始或不属于本人",403)
            val count=RecruitmentDb.query("select count(*) as n from hr_asset where tenant_id=? and application_id=? and interview_id=? and kind='photo' and status='validated'",RecruitmentDb.scope+interview["id"]?.toString()?.toLong()).first()["n"].toString().toInt()
            if(count>=3)JobRules.fail("本场面试照片数量已达上限",400)
            if(RecruitmentDb.query("select id from hr_consent where tenant_id=? and application_id=? and candidate_id=? and purpose='interview_capture' and interview_id=? and accepted=true",RecruitmentDb.scope+listOf(actor.id,interviewId)).isEmpty())JobRules.fail("尚未同意本次面试采集",403)
        }
        if(RecruitmentDb.query("select id from hr_candidate_identity where tenant_id=? and application_id=? and candidate_id=? and provider in ('wechat_mp','phone_sms')",RecruitmentDb.scope+actor.id).isNotEmpty()&&RecruitmentDb.query("select c.id from hr_consent c join hr_recruitment_policy p on p.id=c.policy_id and p.tenant_id=c.tenant_id and p.application_id=c.application_id where c.tenant_id=? and c.application_id=? and c.candidate_id=? and c.purpose='recruitment' and c.accepted=true and p.kind='privacy' and p.status='published' and p.version_no=(select max(version_no) from hr_recruitment_policy where tenant_id=p.tenant_id and application_id=p.application_id and kind='privacy' and status='published')",RecruitmentDb.scope+actor.id).isEmpty())JobRules.fail("上传前请核对并同意招聘资料告知",400)
        val principal=CandidateHolder.get()
        if(actor.type!="candidate"||principal.id!=actor.id||principal.identityProvider !in setOf("wechat_mp","phone_sms"))JobRules.fail("上传身份不匹配",403)
        val token=auth.secret();RecruitmentDb.tx{db->
            val context=linkedMapOf<String,Any?>("identityProvider" to principal.identityProvider)
            if(purpose=="resume"){context["autoSave"]=true;context.putAll(ApplicationReferral.fields(input))}
            if(principal.identityProvider=="wechat_mp"){
                val identity=RecruitmentDb.query(db,"select i.appid,i.openid from hr_candidate_identity i join hr_candidate_session s on s.candidate_id=i.candidate_id and s.tenant_id=i.tenant_id and s.application_id=i.application_id and s.identity_provider=i.provider and s.identity_appid=i.appid where i.tenant_id=? and i.application_id=? and i.candidate_id=? and i.provider='wechat_mp' and s.id=? and s.revoked_at is null and s.expires_at>?",RecruitmentDb.scope+listOf(actor.id,principal.sessionId,RecruitmentDb.now())).singleOrNull()?:JobRules.fail("请从公众号重新进入后上传简历",401)
                context.putAll(mapOf("wechatAppid" to identity["appid"],"wechatOpenid" to identity["openid"]))
            }
            input["jobId"]?.let{raw->
                if(purpose!="resume")JobRules.fail("仅简历上传可关联职位",400)
                val job=RecruitmentDb.query(db,"select j.id,j.published_version_id,v.snapshot::text as snapshot from hr_job j join hr_job_version v on v.id=j.published_version_id and v.job_id=j.id and v.tenant_id=j.tenant_id and v.application_id=j.application_id where j.tenant_id=? and j.application_id=? and j.id=? and j.archived=false and j.status='published'",RecruitmentDb.scope+JobRules.positiveId(raw)).firstOrNull()?:JobRules.fail("职位暂未开放",409)
                val snapshot=RecruitmentDb.jsonMap(job["snapshot"])
                context.putAll(mapOf("jobId" to job["id"],"jobVersionId" to job["publishedVersionId"],"jobTitle" to snapshot["title"],"jobSnapshot" to snapshot))
            }
            RecruitmentDb.insert(db,"hr_asset_ticket",mapOf("candidateId" to actor.id,"tokenHash" to auth.hash(token),"kind" to "upload","metadata" to RecruitmentDb.encode(mapOf("fileName" to name,"purpose" to purpose,"size" to size,"interviewId" to interviewId,"sourceSessionId" to principal.sessionId,"uploadContext" to context)),"expiresAt" to RecruitmentDb.now().plusMinutes(5)),actor)
        }
        return mapOf("ticket" to token,"path" to "/candidate-assets/upload","maxBytes" to max)
    }
    fun offlineUploadTicket(offlineId:Long,candidateId:Long,input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val name=RecruitmentRules.filename(RecruitmentRules.text(input,"fileName",180,true))
        val size=JobRules.integer(input["size"],"文件大小",1,ResumeFileLimits.MAX_BYTES)
        val checksum=input["sha256"]?.let{ResumeChecksums.hash(it)}
        if(name.substringAfterLast('.').lowercase() !in setOf("pdf","docx","doc","png","jpg","jpeg"))JobRules.fail("不支持此简历格式",400)
        val token=auth.secret()
        RecruitmentDb.tx{db->
            val record=RecruitmentDb.row(db,"hr_offline_resume",offlineId,"id,candidate_id,job_id,state,asset_id,founder",true)
            OfflineIntakeAccess.require(record,actor,db)
            if(record["state"]!="awaiting_file"||record["assetId"]!=null||record["candidateId"].toString()!=candidateId.toString())JobRules.fail("此收录已有文件或状态已变化",409)
            if(RecruitmentDb.query(db,"select id from hr_asset_ticket where tenant_id=? and application_id=? and candidate_id=? and metadata->>'offlineId'=? and metadata->'files' is not null limit 1",RecruitmentDb.scope+listOf(candidateId,offlineId.toString())).isNotEmpty())JobRules.fail("此收录为多页图片，请保留原分组重试",409)
            val prior=RecruitmentDb.query(db,"select metadata::text as metadata from hr_asset_ticket where tenant_id=? and application_id=? and candidate_id=? and kind='upload' and metadata->>'offlineId'=? order by found_time,id limit 1",RecruitmentDb.scope+listOf(candidateId,offlineId.toString())).firstOrNull()?.let{RecruitmentDb.jsonMap(it["metadata"])}
            val recommendJobIds=OfflineRecommendationScope.ids(input["recommendJobIds"])
            if(prior!=null)OfflineRecommendationScope.checkRetry(RecruitmentDb.jsonMap(prior["uploadContext"]),recommendJobIds)
            if(prior?.get("sha256")!=null&&prior["sha256"]!=checksum)JobRules.fail("收录重试的文件内容已变化，请新建收录",409)
            RecruitmentDb.insert(db,"hr_asset_ticket",mapOf("candidateId" to candidateId,"tokenHash" to auth.hash(token),"kind" to "upload","metadata" to RecruitmentDb.encode(mapOf("fileName" to name,"size" to size,"sha256" to checksum,"purpose" to "resume","offlineId" to offlineId.toString(),"employeeId" to actor.id.toString(),"employeeName" to actor.name,"uploadContext" to mapOf("offlineId" to offlineId.toString(),"offlineAutoParse" to true,"intakeName" to RecruitmentRules.text(input,"intakeName",180).ifBlank{name},"recommendJobIds" to recommendJobIds))),"expiresAt" to RecruitmentDb.now().plusMinutes(5)),actor)
        }
        return mapOf("ticket" to token,"path" to "/candidate-assets/upload")
    }
    internal fun offlinePages(db:org.anyline.service.AnylineService<*>,offlineId:Long,candidateId:Long,imageGroupId:String?=null):List<Map<String,Any?>> {
        // Anyline treats an empty bound string as NULL; legacy groups need an explicit empty-group predicate.
        val group=if(imageGroupId.isNullOrEmpty())"coalesce(upload_context->>'imageGroupId','')=''"else"upload_context->>'imageGroupId'=?"
        return RecruitmentDb.query(db,"select id,candidate_id,kind,file_name,storage_key,mime_type,byte_size,sha256,status,upload_context::text as upload_context from hr_asset where tenant_id=? and application_id=? and candidate_id=? and kind='resume' and upload_context->>'offlineId'=? and upload_context->>'imageGroup'='true' and $group order by (upload_context->>'pageIndex')::int,id",RecruitmentDb.scope+listOf(candidateId,offlineId.toString())+listOfNotNull(imageGroupId?.takeIf{it.isNotEmpty()}))
    }

    internal fun offlinePageTickets(db:org.anyline.service.AnylineService<*>,record:Map<String,Any?>,pages:List<ResumeImageGroups.Page>,actor:RecruitmentDb.Actor,intakeName:String=pages.first().fileName,recommendJobIds:List<String> = emptyList()):List<Map<String,Any?>> {
        val offlineId=JobRules.positiveId(record["id"]);val candidateId=JobRules.positiveId(record["candidateId"])
        val manifest=pages.map{it.data()}
        val prior=RecruitmentDb.query(db,"select metadata::text as metadata from hr_asset_ticket where tenant_id=? and application_id=? and candidate_id=? and kind='upload' and metadata->>'offlineId'=? order by found_time,id limit 1",RecruitmentDb.scope+listOf(candidateId,offlineId.toString())).firstOrNull()
        if(prior!=null)OfflineRecommendationScope.checkRetry(RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(prior["metadata"])["uploadContext"]),recommendJobIds)
        if(prior!=null&&RecruitmentDb.jsonMap(prior["metadata"])["files"]!=manifest)JobRules.fail("收录重试的图片、顺序或内容已变化，请新建收录",409)
        val uploaded=offlinePages(db,offlineId,candidateId)
        if(record["assetId"]!=null&&uploaded.isEmpty())JobRules.fail("此收录是单文件，请新建多页收录",409)
        if(record["state"] !in setOf("awaiting_file","awaiting_review"))JobRules.fail("此收录已确认或关闭",409)
        return pages.mapIndexed{index,page->
            val existing=uploaded.firstOrNull{RecruitmentDb.jsonMap(it["uploadContext"])["pageKey"]==page.key}
            if(existing!=null){if(existing["status"]!="validated")JobRules.fail("图片已失效，请新建收录",409);mapOf("key" to page.key,"assetId" to existing["id"])}
            else {
                if(record["state"]!="awaiting_file")JobRules.fail("收录页数不完整，请核查原文件",409)
                val token=auth.secret()
                val context=mapOf("offlineId" to offlineId.toString(),"offlineAutoParse" to true,"imageGroup" to true,"pageKey" to page.key,"pageIndex" to index,"pageCount" to pages.size,"intakeName" to intakeName,"recommendJobIds" to recommendJobIds)
                RecruitmentDb.insert(db,"hr_asset_ticket",mapOf("candidateId" to candidateId,"tokenHash" to auth.hash(token),"kind" to "upload","metadata" to RecruitmentDb.encode(mapOf("fileName" to page.fileName,"size" to page.size,"sha256" to page.sha256,"purpose" to "resume","offlineId" to offlineId.toString(),"employeeId" to actor.id.toString(),"employeeName" to actor.name,"files" to manifest,"uploadContext" to context)),"expiresAt" to RecruitmentDb.now().plusMinutes(5)),actor)
                mapOf("key" to page.key,"permit" to mapOf("ticket" to token,"path" to "/candidate-assets/upload"))
            }
        }
    }
    fun offerUploadTicket(db:org.anyline.service.AnylineService<*>,offer:Map<String,Any?>,input:Map<String,Any?>,actor:RecruitmentDb.Actor,proof:Boolean):Map<String,Any?> {
        val name=RecruitmentRules.filename(RecruitmentRules.text(input,"fileName",180,true))
        val size=JobRules.integer(input["size"],"文件大小",1,10*1024*1024)
        if(name.substringAfterLast('.').lowercase() !in setOf("pdf","docx","png","jpg","jpeg"))JobRules.fail("支持 PDF、DOCX 或图片附件",400)
        val token=auth.secret()
        RecruitmentDb.insert(db,"hr_asset_ticket",mapOf("candidateId" to JobRules.positiveId(offer["candidateId"]),"tokenHash" to auth.hash(token),"kind" to "upload","metadata" to RecruitmentDb.encode(mapOf("fileName" to name,"size" to size,"purpose" to if(proof)"offer_proof"else"offer_document","offerId" to offer["id"],"employeeId" to actor.id.toString(),"employeeName" to actor.name,"uploadContext" to mapOf("offerId" to offer["id"]))),"expiresAt" to RecruitmentDb.now().plusMinutes(5)),actor)
        return mapOf("ticket" to token,"path" to "/candidate-assets/upload")
    }
    fun resumeFiles(assetId:Long):List<Map<String,Any?>> {
        val db=RecruitmentDb.db()
        val asset=RecruitmentDb.row(db,"hr_asset",assetId,"id,candidate_id,file_name,kind,upload_context::text as upload_context")
        val context=RecruitmentDb.jsonMap(asset["uploadContext"])
        if(asset["kind"]!="resume"||context["imageGroup"]!=true)return listOf(mapOf("assetId" to asset["id"].toString(),"fileName" to asset["fileName"]))
        return offlinePages(db,JobRules.positiveId(context["offlineId"]),JobRules.positiveId(asset["candidateId"]),context["imageGroupId"]?.toString())
            .map{mapOf("assetId" to it["id"].toString(),"fileName" to it["fileName"])}
    }
    fun downloadTicket(assetId:Long,actor:RecruitmentDb.Actor,offerReviewId:Long?=null,evaluationCopyId:Long?=null,resumePoolId:Long?=null,interviewAppointmentId:Long?=null):Map<String,Any?> {
        if(interviewAppointmentId!=null&&!com.zz.platform.sd.hr.interviewer.InterviewParticipantService.canReadResume(RecruitmentDb.db(),interviewAppointmentId,actor.id))JobRules.fail("无权查看本场面试简历",403)
        val poolCycle=resumePoolId?.let{InterviewInterests.requireAsset(it,assetId,actor,this)}
        if(resumePoolId!=null)Unit
        else if(evaluationCopyId!=null)EvaluationCopies.requireAsset(evaluationCopyId,assetId,actor,this)
        else if(offerReviewId==null)com.zz.platform.sd.hr.security.HrAccess.asset(actor,assetId)
        else com.zz.platform.sd.hr.offer.OfferReview.requireAsset(offerReviewId,assetId,actor,this)
        val asset=RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",assetId,"id,candidate_id,file_name,status,kind,upload_context::text as upload_context")
        if(asset["kind"]=="rtc_photo"&&actor.type!="employee")JobRules.fail("面试采集照片仅供授权面试人员查看",403)
        com.zz.platform.sd.hr.offer.OfferAssetAccess.check(actor,asset)
        if(actor.type=="candidate" && asset["candidateId"].toString()!=actor.id.toString() || asset["status"]!="validated")JobRules.fail("无权读取该文件",403)
        val token=auth.secret();RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_asset_ticket",mapOf("candidateId" to JobRules.positiveId(asset["candidateId"]),"assetId" to assetId,"tokenHash" to auth.hash(token),"kind" to "download","metadata" to RecruitmentDb.encode(if(actor.type=="candidate")mapOf("sourceSessionId" to CandidateHolder.get().sessionId) else mapOf("employeeId" to actor.id.toString(),"employeeName" to actor.name)+(if(interviewAppointmentId==null)emptyMap()else mapOf("interviewAppointmentId" to interviewAppointmentId.toString()))+(if(offerReviewId==null)emptyMap()else mapOf("offerReviewId" to offerReviewId.toString()))+(if(evaluationCopyId==null)emptyMap()else mapOf("evaluationCopyId" to evaluationCopyId.toString()))+(if(resumePoolId==null)emptyMap()else mapOf("resumePoolId" to resumePoolId.toString(),"poolCycle" to poolCycle.toString()))),"expiresAt" to RecruitmentDb.now().plusSeconds(60)),actor);RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "asset","entityId" to assetId,"operation" to "download_ticket","reason" to "","metadata" to "{}"),actor)}
        return mapOf("ticket" to token,"path" to "/candidate-assets/content","fileName" to asset["fileName"])+(if(asset["kind"]=="resume")mapOf("files" to resumeFiles(assetId))else emptyMap())
    }
    private fun ticket(db:org.anyline.service.AnylineService<*>,token:String,kind:String):Map<String,Any?> {
        if(token.length !in 40..100)JobRules.fail("文件授权无效",401)
        val record=RecruitmentDb.query(db,"select id,candidate_id,asset_id,kind,metadata::text as metadata,expires_at,used_at from hr_asset_ticket where tenant_id=? and application_id=? and token_hash=? and kind=? and expires_at>? and used_at is null for update",RecruitmentDb.scope+listOf(auth.hash(token),kind,RecruitmentDb.now())).firstOrNull()?:JobRules.fail("文件授权已失效，请重新打开",401)
        val info=RecruitmentDb.jsonMap(record["metadata"])
        if(kind=="download"&&info["employeeId"]!=null){
            val employee=RecruitmentDb.Actor(JobRules.positiveId(info["employeeId"]),info["employeeName"].toString(),"employee")
            val assetId=JobRules.positiveId(record["assetId"])
            if(info["interviewAppointmentId"]!=null&&!com.zz.platform.sd.hr.interviewer.InterviewParticipantService.canReadResume(db,JobRules.positiveId(info["interviewAppointmentId"]),employee.id))JobRules.fail("面试或邀请权限已变化，文件授权已退出",403)
            if(info["resumePoolId"]!=null)InterviewInterests.requireAsset(JobRules.positiveId(info["resumePoolId"]),assetId,employee,this,JobRules.positiveId(info["poolCycle"]))
            else if(info["evaluationCopyId"]!=null)EvaluationCopies.requireAsset(JobRules.positiveId(info["evaluationCopyId"]),assetId,employee,this)
            else if(info["offerReviewId"]!=null)com.zz.platform.sd.hr.offer.OfferReview.requireAsset(JobRules.positiveId(info["offerReviewId"]),assetId,employee,this)
            else com.zz.platform.sd.hr.security.HrAccess.asset(employee,assetId)
        }
        val sessionId=info["sourceSessionId"]?.toString()?.toLongOrNull()
        if(sessionId!=null && RecruitmentDb.query(db,"select id from hr_candidate_session where tenant_id=? and application_id=? and id=? and candidate_id=? and revoked_at is null and expires_at>?",RecruitmentDb.scope+listOf(sessionId,JobRules.positiveId(record["candidateId"]),RecruitmentDb.now())).isEmpty())JobRules.fail("登录已过期，文件授权已撤销",401)
        return record
    }
    fun upload(token:String,file:UploadedFile?,enqueue:((org.anyline.service.AnylineService<*>,Long,RecruitmentDb.Actor)->Long)?=null):Map<String,Any?> {
        if(file==null)JobRules.fail("请上传文件",400)
        var written:Path?=null
        try { return RecruitmentDb.tx { db->
            val permit=ticket(db,token,"upload");val info=RecruitmentDb.jsonMap(permit["metadata"])
            val name=info["fileName"].toString()
            val employee=info["employeeId"]?.let{RecruitmentDb.Actor(JobRules.positiveId(it),info["employeeName"].toString(),"employee")}
            val offline=info["offlineId"]?.let{RecruitmentDb.row(db,"hr_offline_resume",JobRules.positiveId(it),"id,job_id,candidate_id,state,asset_id,revision",true)}
            val pageContext=RecruitmentDb.jsonMap(info["uploadContext"]);val grouped=pageContext["imageGroup"]==true
            if(offline!=null){OfflineIntakeAccess.require(offline,requireNotNull(employee),db)
                if(offline["state"]!="awaiting_file"||!grouped&&offline["assetId"]!=null||offline["candidateId"].toString()!=permit["candidateId"].toString())JobRules.fail("收录已上传或已失效",409)
                if(grouped&&offlinePages(db,JobRules.positiveId(offline["id"]),JobRules.positiveId(offline["candidateId"])).any{RecruitmentDb.jsonMap(it["uploadContext"])["pageKey"]==pageContext["pageKey"]})JobRules.fail("该页已上传，请刷新后重试",409)}
            if(info["offerId"]!=null){
                if(!org.noear.solon.Solon.cfg().getBool("hr.offer.enabled",true))JobRules.fail("Offer 流程暂时维护中",503)
                val ref=RecruitmentDb.row(db,"hr_offer",JobRules.positiveId(info["offerId"]),"id,application_record_id")
                val app=RecruitmentDb.row(db,"hr_application",JobRules.positiveId(ref["applicationRecordId"]),"id,state",true)
                val offer=RecruitmentDb.row(db,"hr_offer",JobRules.positiveId(ref["id"]),"id,job_id,state,candidate_id,approval_round_id",true)
                com.zz.platform.sd.hr.security.HrAccess.requireEmployee(requireNotNull(employee))
                if(info["purpose"]!="offer_proof")com.zz.platform.sd.hr.offer.OfferApproval.editable(db,offer,requireNotNull(employee))
                val allowed=if(info["purpose"]=="offer_proof")"sent"else"draft"
                if(offer["state"]!=allowed||app["state"] in RecruitmentRules.terminal||offer["candidateId"].toString()!=permit["candidateId"].toString())JobRules.fail("Offer 已变化，文件上传授权失效",409)
            }
            val max=when {
                info["purpose"] in setOf("photo","rtc_photo") -> 2*1024*1024
                info["purpose"]=="resume" && offline!=null -> ResumeFileLimits.MAX_BYTES
                else -> 10*1024*1024
            }
            val bytes=file.content.use{it.readNBytes(max+1)};if(bytes.size>max || bytes.size!=info["size"].toString().toInt())JobRules.fail("文件大小与授权不一致",400)
            val checksum=ResumeChecksums.sha256(bytes)
            if((grouped||info["sha256"]!=null)&&checksum!=info["sha256"])JobRules.fail("文件内容与上传清单校验值不一致",409)
            if(info["purpose"]=="rtc_photo")RtcPhotoAccess.upload(db,permit,info)
            if(info["purpose"]=="photo") {
                val interview=RecruitmentDb.row(db,"hr_interview",JobRules.positiveId(info["interviewId"]),"id,candidate_id,state",true)
                if(interview["state"]!="active" || interview["candidateId"].toString()!=permit["candidateId"].toString())JobRules.fail("面试已结束，不能采集照片",409)
                if(RecruitmentDb.query(db,"select count(*) as n from hr_asset where interview_id=? and kind='photo' and status='validated'",listOf(JobRules.positiveId(interview["id"]))).first()["n"].toString().toInt()>=3)JobRules.fail("照片数量已达上限",400)
            }
            val extension=name.substringAfterLast('.').lowercase();val mime=validateBytes(extension,bytes)
            // Online and offline uploads take the same content lock before publishing a complete resume.
            if(info["purpose"]=="resume"&&offline==null){
                RecruitmentDb.row(db,"hr_candidate",JobRules.positiveId(permit["candidateId"]),"id",true)
                ResumeChecksums.lock(db,listOf(checksum))
                if(ResumeChecksums.exists(db,listOf(checksum)))JobRules.fail(ResumeChecksums.duplicateMessage,409)
            }
            Files.createDirectories(base);Files.setPosixFilePermissions(base,PosixFilePermissions.fromString("rwx------"))
            val storage=UUID.randomUUID().toString();val location=base.resolve(storage);Files.write(location,bytes);Files.setPosixFilePermissions(location,PosixFilePermissions.fromString("rw-------"));written=location
            val candidateId=JobRules.positiveId(permit["candidateId"]);val actor=employee?:RecruitmentDb.Actor(candidateId,"候选人","candidate")
            val assetId=RecruitmentDb.insert(db,"hr_asset",(if(info["rtcSessionId"]!=null)mapOf("rtcSessionId" to JobRules.positiveId(info["rtcSessionId"]))else emptyMap())+mapOf("candidateId" to candidateId,"interviewId" to info["interviewId"]?.toString()?.toLong(),"kind" to info["purpose"],"fileName" to name,"storageKey" to storage,"mimeType" to mime,"byteSize" to bytes.size.toLong(),"sha256" to checksum,"status" to "validated","uploadContext" to RecruitmentDb.encode(RecruitmentDb.jsonMap(info["uploadContext"]))),actor)
            if(info["purpose"]=="rtc_photo")RecruitmentDb.update(db,"hr_rtc_capture_task",JobRules.positiveId(info["captureTaskId"]),mapOf("state" to "saved","assetId" to assetId),actor)
            RecruitmentDb.update(db,"hr_asset_ticket",JobRules.positiveId(permit["id"]),mapOf("usedAt" to RecruitmentDb.now()),actor)
            var offlineReady=false;var resumeAssetId:Long?=null
            if(offline!=null){
                val uploaded=if(grouped)offlinePages(db,JobRules.positiveId(offline["id"]),candidateId)else emptyList()
                val manifest=if(grouped)ResumeImageGroups.files(info["files"])else emptyList()
                val ready=!grouped||uploaded.size==manifest.size&&uploaded.map{RecruitmentDb.jsonMap(it["uploadContext"])["pageKey"]}==manifest.map{it.key}
                val primary=if(grouped)uploaded.firstOrNull{RecruitmentDb.jsonMap(it["uploadContext"])["pageIndex"]==0}?.get("id") else assetId
                if(ready){
                    val hashes=if(grouped)uploaded.map{it["sha256"].toString()}else listOf(checksum)
                    ResumeChecksums.lock(db,hashes)
                    if(ResumeChecksums.exists(db,hashes,JobRules.positiveId(offline["id"])))JobRules.fail(ResumeChecksums.duplicateMessage,409)
                    val rootId=JobRules.positiveId(primary)
                    val root=RecruitmentDb.row(db,"hr_asset",rootId,"upload_context::text as upload_context")
                    RecruitmentDb.update(db,"hr_asset",rootId,mapOf("uploadContext" to RecruitmentDb.encode(RecruitmentDb.jsonMap(root["uploadContext"])+mapOf("resumeChecksum" to ResumeChecksums.document(hashes),"checksumAlgorithm" to "SHA-256"))),actor)
                }
                offlineReady=ready;resumeAssetId=primary?.let{JobRules.positiveId(it)}
                RecruitmentDb.update(db,"hr_offline_resume",JobRules.positiveId(offline["id"]),mapOf("state" to if(ready)"awaiting_review"else"awaiting_file","revision" to offline["revision"].toString().toInt()+1)+(primary?.let{mapOf("assetId" to JobRules.positiveId(it))}?:emptyMap()),actor)
            }
            if(offline==null&&info["purpose"]=="resume"&&pageContext["autoSave"]==true&&pageContext["jobId"]!=null){
                val candidate=RecruitmentDb.row(db,"hr_candidate",candidateId,"id,contact_phone,contact_status")
                ApplicationDedup.requireNew(db,assetId,candidateId,ApplicationDedup.confirmedPhone(candidate))
            }
            val parseId=if(offline==null&&info["purpose"]=="resume"&&enqueue!=null)enqueue(db,assetId,actor)else null
            val parse= parseId?.let{RecruitmentDb.row(db,"hr_resume_parse",it,"id,state,revision")}
            val context=RecruitmentDb.jsonMap(RecruitmentDb.row(db,"hr_asset",assetId,"upload_context::text as upload_context")["uploadContext"])
            mapOf("id" to assetId.toString(),"fileName" to name,"size" to bytes.size,"kind" to info["purpose"],"parseId" to parse?.get("id"),"parseRevision" to parse?.get("revision"),"parseState" to (parse?.get("state")?:"not_parsed"),"applicationRecordId" to context["applicationRecordId"],"autoSubmitted" to (context["documentSubmitted"]==true),"offlineResumeId" to offline?.get("id"),"offlineReady" to offlineReady,"resumeAssetId" to resumeAssetId?.toString())
        } } catch(e:Exception){written?.let{Files.deleteIfExists(it)};throw e}
    }
    fun content(token:String):DownloadedFile {
        val asset=RecruitmentDb.tx { db->
            val permit=ticket(db,token,"download");val row=RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(permit["assetId"]),"id,candidate_id,file_name,storage_key,mime_type,status")
            if(row["status"]!="validated" || row["candidateId"].toString()!=permit["candidateId"].toString())JobRules.fail("文件已失效",404)
            RecruitmentDb.update(db,"hr_asset_ticket",JobRules.positiveId(permit["id"]),mapOf("usedAt" to RecruitmentDb.now()),RecruitmentDb.system);row
        }
        val key=asset["storageKey"].toString();if(!Regex("[a-f0-9-]{36}").matches(key))JobRules.fail("文件路径无效",404)
        val location=base.resolve(key).normalize();if(!location.startsWith(base)||!Files.isRegularFile(location))JobRules.fail("文件不可用",404)
        return DownloadedFile(asset["mimeType"].toString(),Files.newInputStream(location),RecruitmentRules.filename(asset["fileName"].toString()))
    }
    internal fun localFileAvailable(key:Any?):Boolean = PrivateAssetFiles.available(base,key)
    internal fun storeResumeFragment(bytes:ByteArray):String {
        if(bytes.size !in 1..ResumeFileLimits.MAX_BYTES)JobRules.fail("拆分文件大小超限",413)
        Files.createDirectories(base)
        val key=UUID.randomUUID().toString();val location=base.resolve(key)
        try{Files.createFile(location,PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));Files.write(location,bytes)}
        catch(cause:Exception){Files.deleteIfExists(location);throw cause}
        return key
    }
    internal fun discardResumeFragment(key:String) {
        require(Regex("[a-f0-9-]{36}").matches(key));Files.deleteIfExists(base.resolve(key))
    }
    internal fun resumeFilesAvailable(assetId:Long,db:org.anyline.service.AnylineService<*>):Boolean {
        val asset=RecruitmentDb.row(db,"hr_asset",assetId,"id,candidate_id,storage_key,upload_context::text as upload_context")
        if(!localFileAvailable(asset["storageKey"]))return false
        val context=RecruitmentDb.jsonMap(asset["uploadContext"])
        if(context["imageGroup"]!=true)return true
        val pages=offlinePages(db,JobRules.positiveId(context["offlineId"]),JobRules.positiveId(asset["candidateId"]),context["imageGroupId"]?.toString())
        return pages.isNotEmpty()&&pages.all{localFileAvailable(it["storageKey"])}
    }
    /** Internal parsing path; never accepts a filesystem path or URL from the caller. */
    fun resumeBytes(assetId:Long,actor:RecruitmentDb.Actor):Pair<Map<String,Any?>,ByteArray> {
        val row=RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",assetId,"id,candidate_id,kind,status,file_name,storage_key,mime_type,sha256,upload_context::text as upload_context")
        if(actor.type!="candidate" || row["candidateId"].toString()!=actor.id.toString() || row["kind"]!="resume" || row["status"]!="validated")JobRules.fail("无权解析该简历",403)
        val key=row["storageKey"].toString();if(!Regex("[a-f0-9-]{36}").matches(key))JobRules.fail("文件不可用",404)
        val location=base.resolve(key).normalize();if(!location.startsWith(base)||Files.isSymbolicLink(location)||!Files.isRegularFile(location))JobRules.fail("文件不可用",404)
        val bytes=Files.newInputStream(location).use{it.readNBytes(ResumeFileLimits.MAX_BYTES+1)}
        if(bytes.size>ResumeFileLimits.MAX_BYTES || java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}!=row["sha256"])JobRules.fail("文件内容已变化，不能使用旧解析",409)
        return row to bytes
    }
    /** Page order and ownership are fixed by the upload manifest, not by model output. */
    fun resumeImages(asset:Map<String,Any?>,actor:RecruitmentDb.Actor):List<Pair<Map<String,Any?>,ByteArray>> {
        val context=RecruitmentDb.jsonMap(asset["uploadContext"])
        if(context["imageGroup"]!=true)return listOf(resumeBytes(JobRules.positiveId(asset["id"]),actor))
        val offlineId=JobRules.positiveId(context["offlineId"])
        val record=RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",offlineId,"id,candidate_id,claimed_by,asset_id,state,archived")
        if(record["archived"]==true||record["state"]=="awaiting_file"||record["assetId"].toString()!=asset["id"].toString()||(record["claimedBy"]?:record["candidateId"]).toString()!=actor.id.toString())JobRules.fail("简历图片尚未完整上传或归属已变化",409)
        val pages=offlinePages(RecruitmentDb.db(),offlineId,actor.id,context["imageGroupId"]?.toString())
        val count=JobRules.integer(context["pageCount"],"简历页数",1,30)
        if(pages.size!=count||pages.map{RecruitmentDb.jsonMap(it["uploadContext"])["pageIndex"]}!=(0 until count).toList())JobRules.fail("简历图片缺页或页序无效",409)
        return pages.map{resumeBytes(JobRules.positiveId(it["id"]),actor)}.also{if(it.sumOf{page->page.second.size.toLong()}>ResumeFileLimits.MAX_BYTES)JobRules.fail("简历图片合计超过20MB",413)}
    }
    companion object {
        private fun image(bytes:ByteArray,mime:String):String {
            try {javax.imageio.ImageIO.createImageInputStream(bytes.inputStream()).use{stream->
                val readers=javax.imageio.ImageIO.getImageReaders(stream)
                if(!readers.hasNext())JobRules.fail("照片文件无法解码",400)
                val reader=readers.next()
                try{reader.input=stream;val width=reader.getWidth(0);val height=reader.getHeight(0)
                    if(width !in 1..4096 || height !in 1..4096 || width.toLong()*height>12000000)JobRules.fail("照片尺寸超限",400)
                    if(reader.read(0)==null)JobRules.fail("照片内容损坏",400)
                }finally{reader.dispose()}
            }}catch(e:com.zz.platform.sd.core.exception.ZZException){throw e}catch(e:Exception){JobRules.fail("照片内容损坏",400)}
            return mime
        }
        fun validateBytes(extension:String,bytes:ByteArray):String {
            when(extension){
                "pdf"->if(bytes.size>=5 && bytes.take(5).toByteArray().decodeToString()=="%PDF-")return "application/pdf"
                "doc"->if(bytes.size>=8 && bytes.copyOfRange(0,8).contentEquals(byteArrayOf(-48,-49,17,-32,-95,-79,26,-31)))return "application/msword"
                "png"->if(bytes.size>=8 && bytes.take(8).toByteArray().contentEquals(byteArrayOf(-119,80,78,71,13,10,26,10)))return image(bytes,"image/png")
                "jpg","jpeg"->if(bytes.size>=3 && bytes[0]==(-1).toByte() && bytes[1]==(-40).toByte() && bytes[2]==(-1).toByte())return image(bytes,"image/jpeg")
                "docx"->{var document=false;var types=false;var count=0;var total=0L;ZipInputStream(bytes.inputStream()).use{zip->
                    var entry=zip.nextEntry;val buffer=ByteArray(8192)
                    while(entry!=null){count++;if(count>200 || entry.name.startsWith("/") || ".." in entry.name.split('/'))JobRules.fail("Word文件结构无效",400)
                        if(entry.name=="word/document.xml")document=true;if(entry.name=="[Content_Types].xml")types=true
                        var read=zip.read(buffer);while(read>0){total+=read;if(total>20*1024*1024)JobRules.fail("Word解压大小超限",400);read=zip.read(buffer)};entry=zip.nextEntry}
                };if(document&&types)return "application/vnd.openxmlformats-officedocument.wordprocessingml.document"}
            }
            JobRules.fail("文件内容与扩展名不符",400)
        }
    }
}
