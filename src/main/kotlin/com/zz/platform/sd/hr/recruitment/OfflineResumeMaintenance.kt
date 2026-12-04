package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.offer.OfferLifecycle
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import java.util.UUID

object OfflineReviewRules {
    fun applicationVisibility(alias:String="t1")=listOf(
        com.zz.platform.sd.core.dataset.ConditionItem(var_="$alias.archived",values=listOf(false)),
        com.zz.platform.sd.core.dataset.ConditionItem(var_="coalesce($alias.snapshot->>'offlineReviewPending','false')",values=listOf("false"))
    )
    // Callers that mutate eligibility hold the application lock, as do scheduling entry points.
    fun arrangedSql(alias:String="app")="""(
        exists(select 1 from hr_appointment a where a.tenant_id=$alias.tenant_id and a.application_id=$alias.application_id and a.application_record_id=$alias.id
          and (a.state not in ('cancelled','expired','proposed') or a.state='proposed' and a.expires_at>current_timestamp at time zone 'UTC'))
        or exists(select 1 from hr_schedule_proposal p where p.tenant_id=$alias.tenant_id and p.application_id=$alias.application_id and p.application_record_id=$alias.id
          and p.state in ('awaiting_interviewer','awaiting_candidate') and p.expires_at>current_timestamp at time zone 'UTC')
        or exists(select 1 from hr_interview i where i.tenant_id=$alias.tenant_id and i.application_id=$alias.application_id and i.application_record_id=$alias.id and i.state<>'cancelled')
        or exists(select 1 from hr_interview_result r where r.tenant_id=$alias.tenant_id and r.application_id=$alias.application_id and r.application_record_id=$alias.id)
    )""".trimIndent()
    fun arranged(db:AnylineService<*>,id:Long)=RecruitmentDb.query(db,"select ${arrangedSql()} as arranged from hr_application app where app.tenant_id=? and app.application_id=? and app.id=?",RecruitmentDb.scope+id).single()["arranged"]==true
    fun canWithdraw(row:Map<String,Any?>)=row["state"] in setOf("ready","claimed")&&row["applicationRecordId"]!=null&&row["applicationArchived"]!=true&&row["applicationState"] !in RecruitmentRules.terminal&&row["interviewArranged"]==false&&row["acceptedOffer"]!=true
    fun canDeleteWithdrawn(row:Map<String,Any?>)=row["state"]=="awaiting_review"&&row["applicationRecordId"]!=null&&row["withdrawnForReview"]==true&&row["applicationState"]=="resume_manual"&&row["interviewArranged"]==false&&row["acceptedOffer"]!=true
}

@Component
class OfflineResumeMaintenance(private val applications:ApplicationService,private val assets:AssetService,private val merges:OfflineMergeApplications) {
    private val recordColumns="id,candidate_id,job_id,asset_id,parse_id,application_record_id,state,archived,revision,claimed_by,source"
    private fun record(db:AnylineService<*>,id:Long,actor:RecruitmentDb.Actor,lock:Boolean=false):Map<String,Any?> {
        val row=RecruitmentDb.row(db,"hr_offline_resume",id,recordColumns,lock)
        if(row["archived"]==true)JobRules.fail("收录记录已归档",409)
        OfflineIntakeAccess.require(row,actor,db)
        return row+("candidateId" to (row["claimedBy"]?:row["candidateId"]))
    }
    fun withdraw(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("action","id","expectedRevision","expectedApplicationRevision","confirmed"))
        if(input["confirmed"]!=true)JobRules.fail("请确认撤回至待核对资料",400)
        return RecruitmentDb.tx{db->
            val row=record(db,JobRules.positiveId(input["id"]),actor,true)
            RecruitmentRules.checkRevision(row,input)
            if(row["state"] !in setOf("ready","claimed")||row["applicationRecordId"]==null)JobRules.fail("此收录尚未确认或已撤回，请刷新列表",409)
            val id=JobRules.positiveId(row["applicationRecordId"])
            val app=applications.managed(db,id,actor,true)
            RecruitmentRules.checkRevision(app,mapOf("expectedRevision" to input["expectedApplicationRevision"]),"投递")
            if(app["state"] in RecruitmentRules.terminal)JobRules.fail("招聘流程已结束，不能撤回收录",409)
            if(app["candidateId"].toString()!=row["candidateId"].toString())JobRules.fail("投递归属已变化",409)
            if(OfflineReviewRules.arranged(db,id))JobRules.fail("已有待确认排期、面试安排或面试历史，不能撤回收录",409)
            OfferLifecycle.cancel(db,id,"线下收录撤回至资料核对",actor)
            merges.cancelAi(db,id,actor)
            RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled","leaseUntil" to null),"application_record_id=? and state in ('pending','running','blocked','failed','retry_wait')",listOf(id),actor)
            RecruitmentDb.updateWhere(db,"hr_schedule_proposal",mapOf("state" to "cancelled"),"application_record_id=? and state in ('awaiting_interviewer','awaiting_candidate')",listOf(id),actor,true)
            val parseRevision=row["parseId"]?.let{RecruitmentDb.row(db,"hr_resume_parse",JobRules.positiveId(it),"revision")["revision"]}
            val snapshot=RecruitmentDb.jsonMap(app["snapshot"])+mapOf("offlineReviewPending" to true,"offlineResumeId" to row["id"],"offlineReviewParseId" to row["parseId"],"offlineReviewParseRevision" to parseRevision)
            RecruitmentDb.update(db,"hr_application",id,mapOf("snapshot" to RecruitmentDb.encode(snapshot),"currentOfferId" to null,"currentAppointmentId" to null),actor)
            applications.event(db,app,"offline_withdrawn","resume_manual","HR撤回线下收录，退回资料核对，原投递和历史保留",actor,mapOf("offlineResumeId" to row["id"],"previousResumeVersionId" to app["resumeVersionId"]))
            RecruitmentDb.update(db,"hr_application",id,mapOf("archived" to true),actor)
            RecruitmentDb.update(db,"hr_offline_resume",JobRules.positiveId(row["id"]),mapOf("state" to "awaiting_review","jobId" to JobRules.positiveId(app["jobId"]),"claimHash" to null,"claimCode" to null,"expiresAt" to null,"revision" to row["revision"].toString().toInt()+1),actor)
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "offline_resume","entityId" to JobRules.positiveId(row["id"]),"operation" to "withdraw","reason" to "撤回资料确认，等待重新核对","metadata" to RecruitmentDb.encode(mapOf("previousState" to row["state"],"applicationRecordId" to id.toString(),"previousApplicationState" to app["state"]))),actor)
            mapOf("id" to row["id"],"applicationRecordId" to id.toString())
        }
    }
    private data class Document(val record:Map<String,Any?>,val app:Map<String,Any?>?,val root:Map<String,Any?>,val pages:List<Map<String,Any?>>)
    private fun document(db:AnylineService<*>,input:Map<String,Any?>,actor:RecruitmentDb.Actor,lock:Boolean):Document {
        if((input["offlineId"]==null)==(input["applicationRecordId"]==null))JobRules.fail("请选择收录或投递详情",400)
        val applicationId=input["applicationRecordId"]?.let{JobRules.positiveId(it)}
        val first=applicationId?.let{applications.managed(db,it,actor)}
        val offlineId=input["offlineId"]?.let{JobRules.positiveId(it)}?:RecruitmentDb.jsonMap(first?.get("snapshot"))["offlineResumeId"]?.let{JobRules.positiveId(it)}?:JobRules.fail("此简历不属于线下图片收录",409)
        val record=record(db,offlineId,actor,lock)
        if(record["state"]=="awaiting_file"||record["assetId"]==null)JobRules.fail("请先完成上传",409)
        val appId=record["applicationRecordId"]?.let{JobRules.positiveId(it)}
        val app=appId?.let{merges.reviewApplication(db,it,record,actor,lock)}
        if(applicationId!=null&&applicationId!=appId)JobRules.fail("当前投递与收录关联已变化",409)
        val root=RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(record["assetId"]),"id,candidate_id,kind,status,upload_context::text as upload_context")
        val context=RecruitmentDb.jsonMap(root["uploadContext"])
        if(root["candidateId"].toString()!=record["candidateId"].toString()||context["offlineId"].toString()!=record["id"].toString()||context["imageGroup"]!=true)JobRules.fail("此简历没有可排序的图片分组",409)
        val pendingMerge=record["state"]=="awaiting_review"&&context["mergedPrimaryApplicationId"]?.toString()==app?.get("id")?.toString()
        if(app!=null&&(app["candidateId"].toString()!=record["candidateId"].toString()||!pendingMerge&&RecruitmentDb.jsonMap(app["snapshot"])["assetId"].toString()!=root["id"].toString()))JobRules.fail("请在当前简历完成核对后调整页序",409)
        val pages=assets.offlinePages(db,offlineId,JobRules.positiveId(record["candidateId"]),context["imageGroupId"]?.toString())
        val count=JobRules.integer(context["pageCount"],"图片页数",2,30)
        if(pages.size!=count||pages.map{RecruitmentDb.jsonMap(it["uploadContext"])["pageIndex"].toString()}!=(0 until count).map{it.toString()}||pages.first()["id"].toString()!=root["id"].toString())JobRules.fail("简历图片缺页或页序无效",409)
        if(pages.any{it["status"]!="validated"||it["fileName"].toString().substringAfterLast('.').lowercase() !in setOf("pdf","doc","docx","png","jpg","jpeg")})JobRules.fail("仅支持有效PNG/JPG图片排序",409)
        return Document(record,app,root,pages)
    }
    private fun manifest(doc:Document)=mapOf("offlineId" to doc.record["id"],"assetId" to doc.root["id"],"expectedRevision" to doc.record["revision"],"expectedApplicationRevision" to doc.app?.get("revision"),"pages" to doc.pages.map{mapOf("assetId" to it["id"],"fileName" to it["fileName"])})
    fun orderMetadata(db:AnylineService<*>,offlineId:Long,actor:RecruitmentDb.Actor):Map<String,Any?>? = try {
        val doc=document(db,mapOf("offlineId" to offlineId),actor,false)
        manifest(doc)
    }catch(e:ZZException){if(e.code in setOf(400,403,404,409))null else throw e}
    fun orderPreview(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("action","offlineId","applicationRecordId"))
        return RecruitmentDb.tx{db->manifest(document(db,input,actor,false))}
    }
    fun reorder(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("action","offlineId","assetId","expectedRevision","expectedApplicationRevision","assetIds"))
        return RecruitmentDb.tx{db->
            val doc=document(db,mapOf("offlineId" to input["offlineId"]),actor,true)
            val record=doc.record;val app=doc.app
            RecruitmentRules.checkRevision(record,input)
            if(doc.root["id"].toString()!=input["assetId"]?.toString())JobRules.fail("简历图片已更新，请刷新后重试",409)
            if(app!=null)RecruitmentRules.checkRevision(app,mapOf("expectedRevision" to input["expectedApplicationRevision"]),"投递")
            val ids=(input["assetIds"] as? List<*>)?.map{JobRules.positiveId(it)}?:JobRules.fail("请提交完整图片页序",400)
            val original=doc.pages.map{JobRules.positiveId(it["id"])}
            if(ids.size!=original.size||ids.distinct().size!=ids.size||ids.toSet()!=original.toSet())JobRules.fail("页序清单缺页、重复或包含其他简历图片",409)
            if(ids==original)return@tx mapOf("id" to record["id"],"assetId" to doc.root["id"],"unchanged" to true)
            val oldParse=record["parseId"]?.let{RecruitmentDb.row(db,"hr_resume_parse",JobRules.positiveId(it),"id,state,revision,attempts,error_code,output::text as output,"+ResumeRecord.selectColumns,true)}
            if(oldParse!=null){
                val tasks=RecruitmentDb.query(db,"select t.id from hr_agent_task t join hr_agent_step_execution s on s.id=t.call_id and s.tenant_id=t.tenant_id and s.application_id=t.application_id where s.tenant_id=? and s.application_id=? and s.source_type='candidate_resume' and s.source_id=? and t.state in ('queued','running')",RecruitmentDb.scope+JobRules.positiveId(oldParse["id"]))
                if(oldParse["state"] in setOf("pending","running")||tasks.isNotEmpty())JobRules.fail("简历仍在排队或解析，请任务结束后调整页序",409)
            }
            val ordered=ids.map{id->doc.pages.single{JobRules.positiveId(it["id"])==id}}
            val hashes=ordered.map{it["sha256"].toString()};ResumeChecksums.lock(db,hashes)
            if(ResumeChecksums.exists(db,hashes,JobRules.positiveId(record["id"])))JobRules.fail("此完整页序的简历已收录，请核对已有记录",409)
            val groupId=UUID.randomUUID().toString()
            val newIds=ordered.mapIndexed{index,page->
                val context=RecruitmentDb.jsonMap(page["uploadContext"])+mapOf("imageGroupId" to groupId,"pageIndex" to index,"pageCount" to ids.size,"orderSourceAssetId" to page["id"],"resumeChecksum" to ResumeChecksums.document(hashes),"checksumAlgorithm" to "SHA-256")
                RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to JobRules.positiveId(record["candidateId"]),"kind" to "resume","fileName" to page["fileName"],"storageKey" to page["storageKey"],"mimeType" to page["mimeType"],"byteSize" to page["byteSize"].toString().toLong(),"sha256" to page["sha256"],"status" to "validated","uploadContext" to RecruitmentDb.encode(context)),actor)
            }
            val parseId=oldParse?.let{previous->
                if(previous["state"]=="unknown")RecruitmentDb.update(db,"hr_resume_parse",JobRules.positiveId(previous["id"]),mapOf("state" to "cancelled","revision" to previous["revision"].toString().toInt()+1,"leaseUntil" to null),actor)
                RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to JobRules.positiveId(record["candidateId"]),"assetId" to newIds.first(),"state" to previous["state"],"revision" to 1,"attempts" to 0,"output" to RecruitmentDb.encode(RecruitmentDb.jsonMap(previous["output"])),"errorCode" to previous["errorCode"],"parseTrace" to RecruitmentDb.encode(mapOf("revision" to 1,"phase" to "reordered","sourceParseId" to previous["id"],"message" to "仅调整图片页序，沿用既有解析结果；可按需重新解析")))+ResumeRecord.storage(ResumeRecord.fromRow(previous)),actor)
            }
            RecruitmentDb.update(db,"hr_offline_resume",JobRules.positiveId(record["id"]),mapOf("assetId" to newIds.first(),"fileName" to ordered.first()["fileName"],"parseId" to parseId,"revision" to record["revision"].toString().toInt()+1),actor)
            if(app!=null&&RecruitmentDb.jsonMap(app["snapshot"])["assetId"].toString()==doc.root["id"].toString()){
                val cid=JobRules.positiveId(record["candidateId"])
                RecruitmentDb.row(db,"hr_candidate",cid,"id",true)
                val oldVersion=RecruitmentDb.row(db,"hr_resume_version",JobRules.positiveId(app["resumeVersionId"]),"id,profile::text as profile,resume_text,confirmed,confirmation_source,contact_phone,resume_reviewed,"+ResumeRecord.selectColumns)
                val number=RecruitmentDb.query(db,"select coalesce(max(version_no),0)+1 as n from hr_resume_version where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+cid).single()["n"].toString().toInt()
                val version=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to cid,"assetId" to newIds.first(),"parseId" to parseId,"versionNo" to number,"profile" to oldVersion["profile"],"resumeText" to oldVersion["resumeText"],"confirmed" to oldVersion["confirmed"],"confirmationSource" to oldVersion["confirmationSource"],"contactPhone" to oldVersion["contactPhone"])+ResumeRecord.storage(ResumeRecord.fromRow(oldVersion),oldVersion["resumeReviewed"]==true),actor)
                val previousSnapshot=RecruitmentDb.jsonMap(app["snapshot"])
                val snapshot=previousSnapshot+mapOf("assetId" to newIds.first().toString(),"files" to newIds.mapIndexed{index,id->mapOf("assetId" to id.toString(),"fileName" to ordered[index]["fileName"])} )+(if(previousSnapshot["offlineReviewPending"]==true)mapOf("offlineReviewParseId" to parseId?.toString(),"offlineReviewParseRevision" to if(parseId!=null)1 else null)else emptyMap())
                RecruitmentDb.update(db,"hr_application",JobRules.positiveId(app["id"]),mapOf("resumeVersionId" to version,"snapshot" to RecruitmentDb.encode(snapshot)),actor)
                // Presentation-only ordering does not invalidate a pinned screening report or pending schedule.
                RecruitmentDb.insert(db,"hr_application_event",mapOf("applicationRecordId" to JobRules.positiveId(app["id"]),"eventType" to "resume_pages_reordered","fromState" to app["state"],"toState" to app["state"],"reason" to "HR调整简历图片页序，原资料、报告及流程保留","payload" to RecruitmentDb.encode(mapOf("previousResumeVersionId" to app["resumeVersionId"],"resumeVersionId" to version.toString()))),actor)
            }
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "offline_resume","entityId" to JobRules.positiveId(record["id"]),"operation" to "reorder_pages","reason" to "调整图片页序，不自动重新解析","metadata" to RecruitmentDb.encode(mapOf("previousAssetId" to doc.root["id"],"previousParseId" to record["parseId"],"assetIds" to ids.map{it.toString()},"newAssetId" to newIds.first().toString()))),actor)
            mapOf("id" to record["id"],"assetId" to newIds.first().toString(),"unchanged" to false)
        }
    }
}
