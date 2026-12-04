package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component

/** The uploaded document is submitted by its owner; model extraction is never marked as a human review. */
@Component
class ResumeUploadSubmission(private val applications:ApplicationService) {
    private fun documentPhone(data:Map<String,Any?>):String? = ResumeRecord.fields(data)["phone"]?.toString()?.replace(Regex("[ ()-]"),"")?.takeIf{Regex("\\+?[1-9][0-9]{5,14}").matches(it)}
    internal fun lockParents(db:AnylineService<*>,assetId:Long,candidateId:Long) {
        RecruitmentDb.row(db,"hr_candidate",candidateId,"id",true)
        val source=RecruitmentDb.row(db,"hr_asset",assetId,"candidate_id,upload_context::text as upload_context")
        if(source["candidateId"].toString()!=candidateId.toString())return
        val context=RecruitmentDb.jsonMap(source["uploadContext"])
        if(context["autoSave"]==true)context["applicationRecordId"]?.let{raw->RecruitmentDb.row(db,"hr_application",JobRules.positiveId(raw),"id",true)}
    }
    private fun asset(db:AnylineService<*>,id:Long)=RecruitmentDb.row(db,"hr_asset",id,"id,candidate_id,status,upload_context::text as upload_context",true)
    private fun version(db:AnylineService<*>,cid:Long,assetId:Long,parseId:Long,data:Map<String,Any?>,text:String,profile:Map<String,Any?>):Long {
        val next=RecruitmentDb.query(db,"select coalesce(max(version_no),0)+1 as n from hr_resume_version where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+cid).single()["n"].toString().toInt()
        return RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to cid,"assetId" to assetId,"parseId" to parseId,"versionNo" to next,"confirmed" to true,"profile" to RecruitmentDb.encode(profile),"resumeText" to text,"contactPhone" to documentPhone(data))+ResumeRecord.storage(data,false),RecruitmentDb.system)
    }
    internal fun prepare(db:AnylineService<*>,assetId:Long,parseId:Long,actor:RecruitmentDb.Actor):Long? {
        val source=asset(db,assetId);val context=RecruitmentDb.jsonMap(source["uploadContext"]).toMutableMap()
        if(context["autoSave"]!=true)return null
        if(actor.type!="candidate"||source["candidateId"].toString()!=actor.id.toString())JobRules.fail("简历上传归属不匹配",403)
        val candidate=RecruitmentDb.row(db,"hr_candidate",actor.id,"id,name,status,contact_phone,contact_status",true)
        if(candidate["status"]!="active")JobRules.fail("应聘资料不可用",403)
        val parse=RecruitmentDb.row(db,"hr_resume_parse",parseId,"id,candidate_id,asset_id,state")
        if(parse["candidateId"].toString()!=actor.id.toString()||parse["assetId"].toString()!=assetId.toString())JobRules.fail("解析任务归属不匹配",403)
        val jobId=context["jobId"]?.let{JobRules.positiveId(it)}
        // A retry of this same upload returns its original submission, rather than comparing with itself.
        if(context["documentSubmitted"]==true)return context["applicationRecordId"]?.let{JobRules.positiveId(it)}
        val contact=ApplicationDedup.confirmedPhone(candidate)
        if(jobId!=null)ApplicationDedup.requireNew(db,assetId,actor.id,contact)
        var job:Map<String,Any?> = emptyMap();var policy:Map<String,Any?>?=null
        if(jobId!=null){
            val row=RecruitmentDb.query(db,"select j.id,v.snapshot::text as snapshot from hr_job j join hr_job_version v on v.job_id=j.id and v.tenant_id=j.tenant_id and v.application_id=j.application_id where j.tenant_id=? and j.application_id=? and v.id=? and v.job_id=? and j.status='published' and j.archived=false for update of j",RecruitmentDb.scope+listOf(JobRules.positiveId(context["jobVersionId"]),jobId)).firstOrNull()?:JobRules.fail("职位已停止接收投递",409)
            job=RecruitmentDb.jsonMap(row["snapshot"])
            val notice=RecruitmentDb.query(db,"select id from hr_recruitment_policy where tenant_id=? and application_id=? and kind='privacy' and status='published' order by version_no desc limit 1",RecruitmentDb.scope).firstOrNull()?:JobRules.fail("招聘告知尚未发布",503)
            if(RecruitmentDb.query(db,"select id from hr_consent where tenant_id=? and application_id=? and candidate_id=? and policy_id=? and purpose='recruitment' and accepted=true",RecruitmentDb.scope+listOf(actor.id,JobRules.positiveId(notice["id"]))).isEmpty())JobRules.fail("请先同意当前招聘资料告知",409)
            if(RecruitmentDb.query(db,"select id from hr_application where tenant_id=? and application_id=? and candidate_id=? and job_id=? and archived=false and state not in ('withdrawn','closed','hired','not_hired')",RecruitmentDb.scope+listOf(actor.id,jobId)).isNotEmpty())JobRules.fail("已投递该岗位，请查看已有申请",409)
            policy=RecruitmentDb.query(db,"select id,snapshot::text as snapshot from hr_recruitment_policy where tenant_id=? and application_id=? and kind='job' and job_id=? and status='published' order by version_no desc limit 1",RecruitmentDb.scope+jobId).firstOrNull()
        }
        val data=ResumeRecord.data(null);val profile=mapOf("name" to candidate["name"])
        val raw=version(db,actor.id,assetId,parseId,data,"",profile)
        val app=jobId?.let{
            val snapshot=ApplicationReferral.fields(context)+mapOf("sourceType" to ApplicationSource.WECHAT,"job" to job,"profile" to profile,"resumeText" to "","assetId" to assetId.toString(),"contactPhone" to contact,"contactConfirmed" to (contact!=null),"resumeData" to data,"resumeFields" to ResumeRecord.fields(data),"policy" to policy?.let{RecruitmentDb.jsonMap(it["snapshot"])}.orEmpty(),"submission" to mapOf("source" to "uploaded_document","parseId" to parseId.toString(),"resumeReviewed" to false))
            val state=if(parse["state"]=="blocked")"resume_manual"else"resume_pending"
            val id=RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to actor.id,"jobId" to it,"jobVersionId" to JobRules.positiveId(context["jobVersionId"]),"resumeVersionId" to raw,"policyId" to policy?.get("id")?.let{JobRules.positiveId(it)},"state" to state,"revision" to 1,"idempotencyKey" to "upload:$assetId","snapshot" to RecruitmentDb.encode(snapshot)),actor)
            RecruitmentDb.insert(db,"hr_application_event",mapOf("applicationRecordId" to id,"eventType" to "submitted","fromState" to null,"toState" to state,"reason" to "","payload" to RecruitmentDb.encode(mapOf("publicLabel" to "投递已提交，简历后台处理中","assetId" to assetId.toString(),"parseId" to parseId.toString()))),actor)
            id
        }
        context.putAll(mapOf("parseId" to parseId.toString(),"rawResumeVersionId" to raw.toString(),"resumeVersionId" to raw.toString(),"applicationRecordId" to app?.toString(),"documentSubmitted" to true))
        RecruitmentDb.update(db,"hr_asset",assetId,mapOf("uploadContext" to RecruitmentDb.encode(context)),actor)
        return app
    }
    internal fun finish(db:AnylineService<*>,assetId:Long,parseId:Long,parseRevision:Int,output:Map<String,Any?>) {
        val source=asset(db,assetId);val context=RecruitmentDb.jsonMap(source["uploadContext"]).toMutableMap()
        if(context["autoSave"]!=true||context["parseId"].toString()!=parseId.toString()||context["savedParseRevision"]?.toString()==parseRevision.toString())return
        val cid=JobRules.positiveId(source["candidateId"]);val candidate=RecruitmentDb.row(db,"hr_candidate",cid,"id,name,status,contact_status,revision",true)
        if(candidate["status"]!="active"||source["status"]!="validated")return
        val data=ResumeRecord.data(null,output);val fields=ResumeRecord.fields(data);val profile=ResumeRecord.profile(data)
        val text=output["resumeText"]?.toString().orEmpty()
        val saved=version(db,cid,assetId,parseId,data,text,profile)
        // Contact details came from the document, not an OTP or a candidate review.
        val changes=mutableMapOf<String,Any?>("profile" to RecruitmentDb.encode(profile),"revision" to candidate["revision"].toString().toInt()+1)
        if(candidate["contactStatus"]!="self_confirmed"){
            fields["name"]?.toString()?.takeIf{it.isNotBlank()&&it.length<=80}?.let{changes["name"]=it}
            documentPhone(data)?.let{changes.putAll(mapOf("contactPhone" to it,"contactStatus" to "model_extracted","contactConfirmedAt" to null))}
        }
        RecruitmentDb.update(db,"hr_candidate",cid,changes,RecruitmentDb.system)
        context["applicationRecordId"]?.let{raw->
            val app=RecruitmentDb.row(db,"hr_application",JobRules.positiveId(raw),ApplicationService.APP_COLUMNS,true)
            if(app["candidateId"].toString()!=cid.toString())JobRules.fail("投递归属已变化",409)
            if(app["archived"]!=true&&app["state"] in setOf("resume_pending","resume_manual")){
                val snapshot=RecruitmentDb.jsonMap(app["snapshot"])+mapOf("profile" to profile,"resumeText" to text,"resumeData" to data,"resumeFields" to fields,"submission" to mapOf("source" to "uploaded_document","parseId" to parseId.toString(),"parseRevision" to parseRevision,"resumeReviewed" to false))
                RecruitmentDb.update(db,"hr_application",JobRules.positiveId(app["id"]),mapOf("resumeVersionId" to saved,"snapshot" to RecruitmentDb.encode(snapshot)),RecruitmentDb.system)
                applications.event(db,app,"resume_parsed","screening_pending","",RecruitmentDb.system,mapOf("publicLabel" to "简历已解析保存，等待招聘处理","resumeVersionId" to saved.toString()))
            }
        }
        context.putAll(mapOf("resumeVersionId" to saved.toString(),"savedParseRevision" to parseRevision))
        RecruitmentDb.update(db,"hr_asset",assetId,mapOf("uploadContext" to RecruitmentDb.encode(context)),RecruitmentDb.system)
    }
    internal fun incomplete(db:AnylineService<*>,assetId:Long,parseId:Long) {
        val source=asset(db,assetId);val context=RecruitmentDb.jsonMap(source["uploadContext"])
        if(context["autoSave"]!=true||context["parseId"].toString()!=parseId.toString())return
        context["applicationRecordId"]?.let{raw->
            val app=RecruitmentDb.row(db,"hr_application",JobRules.positiveId(raw),ApplicationService.APP_COLUMNS,true)
            if(app["archived"]!=true&&app["state"]=="resume_pending")applications.event(db,app,"resume_processing_incomplete","resume_manual","",RecruitmentDb.system,mapOf("publicLabel" to "简历已收到，等待招聘人员处理"))
        }
    }
}
