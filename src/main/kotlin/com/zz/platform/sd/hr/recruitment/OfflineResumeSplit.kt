package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.offer.OfferLifecycle
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import java.util.UUID

@Component
class OfflineResumeSplit(private val assets:AssetService,private val applications:ApplicationService,private val merges:OfflineMergeApplications) {
    private data class Source(val record:Map<String,Any?>,val app:Map<String,Any?>?,val parse:Map<String,Any?>?,val files:List<Map<String,Any?>>,val pdf:ByteArray?,val keys:List<String>)
    fun metadata(record:Map<String,Any?>):Map<String,Any?>? = if(record["assetId"]!=null&&record["state"] in setOf("awaiting_review","ready","claimed"))mapOf("offlineId" to record["id"])else null
    private fun record(db:AnylineService<*>,id:Long,actor:RecruitmentDb.Actor,lock:Boolean):Map<String,Any?> {
        val row=RecruitmentDb.row(db,"hr_offline_resume",id,"id,candidate_id,claimed_by,job_id,asset_id,parse_id,application_record_id,state,archived,revision,source,file_name,recommend_jobs",lock)
        OfflineIntakeAccess.require(row,actor,db)
        if(row["archived"]==true||row["state"] !in setOf("awaiting_review","ready","claimed")||row["assetId"]==null)JobRules.fail("请选择上传完整且尚未归档的收录记录",409)
        return row+("candidateId" to (row["claimedBy"]?:row["candidateId"]))
    }
    private fun source(db:AnylineService<*>,row:Map<String,Any?>,actor:RecruitmentDb.Actor,lock:Boolean):Source {
        val root=RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(row["assetId"]),"id,candidate_id,kind,status,file_name,storage_key,mime_type,byte_size,sha256,upload_context::text as upload_context")
        val context=RecruitmentDb.jsonMap(root["uploadContext"])
        if(root["candidateId"].toString()!=row["candidateId"].toString()||root["kind"]!="resume"||root["status"]!="validated")JobRules.fail("简历文件归属或状态已变化",409)
        val app=(row["applicationRecordId"]?:context["mergedPrimaryApplicationId"])?.let{merges.reviewApplication(db,JobRules.positiveId(it),row,actor,lock)}
        if(app!=null){
            if(app["candidateId"].toString()!=row["candidateId"].toString())JobRules.fail("投递归属已变化",409)
            val snapshot=RecruitmentDb.jsonMap(app["snapshot"])
            val pendingMerge=row["state"]=="awaiting_review"&&context["mergedPrimaryApplicationId"]?.toString()==app["id"].toString()
            if(!pendingMerge&&(snapshot["offlineResumeId"].toString()!=row["id"].toString()||snapshot["assetId"].toString()!=root["id"].toString()))JobRules.fail("当前投递已使用其他简历，请刷新后核对",409)
            if(OfflineReviewRules.arranged(db,JobRules.positiveId(app["id"])))JobRules.fail("已有排期、面试安排或面试历史，不能拆分简历",409)
            if(RecruitmentDb.query(db,"select id from hr_offer where tenant_id=? and application_id=? and application_record_id=? and state='accepted'",RecruitmentDb.scope+JobRules.positiveId(app["id"])).isNotEmpty())JobRules.fail("已有接受的Offer，不能拆分简历",409)
        }
        val parse=row["parseId"]?.let{RecruitmentDb.row(db,"hr_resume_parse",JobRules.positiveId(it),"id,candidate_id,asset_id,state,revision",lock)}
        if(parse!=null){
            if(parse["candidateId"].toString()!=row["candidateId"].toString()||parse["assetId"].toString()!=root["id"].toString())JobRules.fail("解析归属已变化",409)
            val active=RecruitmentDb.query(db,"select t.id from hr_agent_task t join hr_agent_step_execution s on s.id=t.call_id and s.tenant_id=t.tenant_id and s.application_id=t.application_id where s.tenant_id=? and s.application_id=? and s.source_type='candidate_resume' and s.source_id=? and t.state in ('queued','running')",RecruitmentDb.scope+JobRules.positiveId(parse["id"]))
            if(parse["state"] in setOf("pending","running")||active.isNotEmpty())JobRules.fail("简历仍在排队或解析，请任务结束后再拆分",409)
        }
        if(context["imageGroup"]==true){
            if(context["offlineId"].toString()!=row["id"].toString())JobRules.fail("图片分组归属已变化",409)
            val pages=assets.offlinePages(db,JobRules.positiveId(row["id"]),JobRules.positiveId(row["candidateId"]),context["imageGroupId"]?.toString())
            val count=JobRules.integer(context["pageCount"],"页数",2,30)
            if(pages.size!=count||pages.first()["id"].toString()!=root["id"].toString()||pages.map{RecruitmentDb.jsonMap(it["uploadContext"])["pageIndex"].toString()}!=(0 until count).map{it.toString()})JobRules.fail("简历缺页或页序无效",409)
            if(pages.any{it["status"]!="validated"||it["fileName"].toString().substringAfterLast('.').lowercase() !in setOf("pdf","doc","docx","png","jpg","jpeg")})JobRules.fail("分组中含有无效图片",409)
            return Source(row,app,parse,pages,null,pages.map{it["id"].toString()})
        }
        if(root["fileName"].toString().substringAfterLast('.').lowercase()!="pdf")JobRules.fail("多图简历可按图片拆分；文档请使用多页PDF，Word需先转换成PDF",409)
        val bytes=assets.resumeBytes(JobRules.positiveId(root["id"]),RecruitmentDb.Actor(JobRules.positiveId(row["candidateId"]),"","candidate")).second
        return Source(row,app,parse,listOf(root),bytes,(1..OfflineSplitRules.pdfPageCount(bytes)).map{it.toString()})
    }
    fun preview(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("action","offlineId"))
        return RecruitmentDb.tx{db->
            val doc=source(db,record(db,JobRules.positiveId(input["offlineId"]),actor,false),actor,false)
            mapOf("requestKey" to UUID.randomUUID().toString(),"offlineId" to doc.record["id"],"assetId" to doc.record["assetId"],"expectedRevision" to doc.record["revision"],"expectedApplicationRevision" to doc.app?.get("revision"),"parseId" to doc.parse?.get("id"),"parseRevision" to doc.parse?.get("revision"),"applicationRecordId" to doc.app?.get("id"),"claimed" to (doc.record["claimedBy"]!=null),"kind" to if(doc.pdf==null)"images"else"pdf","pages" to doc.keys.mapIndexed{index,key->mapOf("key" to key,"assetId" to if(doc.pdf==null)key else doc.record["assetId"],"fileName" to if(doc.pdf==null)doc.files[index]["fileName"]else "${doc.record["fileName"]} · 第${index+1}页")},"files" to doc.files.map{mapOf("assetId" to it["id"],"fileName" to it["fileName"])})
        }
    }
    fun split(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("action","offlineId","assetId","expectedRevision","expectedApplicationRevision","parseId","parseRevision","requestKey","groups","confirmed","duplicateChoices"))
        if(input["confirmed"]!=true)JobRules.fail("请核对每页归属并确认拆分",400)
        val id=JobRules.positiveId(input["offlineId"])
        val requestKey=RecruitmentRules.text(input,"requestKey",80,true)
        if(!Regex("[A-Za-z0-9_-]{1,80}").matches(requestKey))JobRules.fail("拆分请求标识无效",400)
        if(input["duplicateChoices"] is List<*>&&(input["duplicateChoices"] as List<*>).size>30)JobRules.fail("重复收录处理最多30份",400)
        val choices=(input["duplicateChoices"] as? List<*>)?.map{raw->
            if(raw !is Map<*,*>)JobRules.fail("重复收录处理格式无效",400)
            val choice=RecruitmentDb.jsonMap(raw)
            JobRules.rejectUnknown(choice,setOf("group","keepOriginal","offlineId","expectedRevision","assetId"))
            val group=JobRules.integer(choice["group"],"拆分份数",1,30)
            if(group==1){
                if(choice["keepOriginal"]!=true||choice["offlineId"]!=null)JobRules.fail("第1份必须保留当前收录",400)
                mapOf("group" to 1,"keepOriginal" to true)
            }else mapOf("group" to group,"offlineId" to JobRules.positiveId(choice["offlineId"]).toString(),"assetId" to JobRules.positiveId(choice["assetId"]).toString(),"expectedRevision" to JobRules.integer(choice["expectedRevision"],"已有收录修订",1,Int.MAX_VALUE))
        }?:if(input["duplicateChoices"]==null)emptyList()else JobRules.fail("重复收录处理格式无效",400)
        if(choices.map{it["group"]}.distinct().size!=choices.size)JobRules.fail("重复收录处理不能重复",400)
        val reuseIds=choices.filter{it["group"]!=1}.map{JobRules.positiveId(it["offlineId"])}
        if(reuseIds.distinct().size!=reuseIds.size||id in reuseIds)JobRules.fail("每份须对应不同的收录记录",400)
        val fingerprint=ResumeChecksums.sha256(RecruitmentDb.encode(listOf(input["assetId"]?.toString(),input["expectedRevision"]?.toString(),input["expectedApplicationRevision"]?.toString(),input["parseId"]?.toString(),input["parseRevision"]?.toString(),input["groups"])+(if(choices.isEmpty())emptyList()else listOf(choices.sortedBy{it["group"].toString().toInt()}))).toByteArray())
        val createdFiles=mutableListOf<String>()
        try{return RecruitmentDb.tx{db->
            // Lock source and explicitly chosen reuse targets in one order.
            val locked=(reuseIds+id).sorted().associateWith{target->
                val record=RecruitmentDb.row(db,"hr_offline_resume",target,"id,job_id,asset_id,revision,state,archived",true)
                OfflineIntakeAccess.require(record,actor,db)
                record
            }
            val row=record(db,id,actor,true)
            val previous=RecruitmentDb.query(db,"select metadata::text as metadata from hr_audit where tenant_id=? and application_id=? and entity_type='offline_resume' and entity_id=? and operation='split' and metadata->>'requestKey'=?",RecruitmentDb.scope+listOf(id,requestKey)).firstOrNull()
            if(previous!=null){val saved=RecruitmentDb.jsonMap(previous["metadata"]);if(saved["requestHash"]!=fingerprint)JobRules.fail("拆分请求内容已变化，请重新打开",409);return@tx RecruitmentDb.jsonMap(saved["result"])}
            val doc=source(db,row,actor,true)
            RecruitmentRules.checkRevision(row,input)
            if(row["assetId"].toString()!=input["assetId"]?.toString()||doc.parse?.get("id")?.toString()!=input["parseId"]?.toString()||doc.parse?.get("revision")?.toString()!=input["parseRevision"]?.toString())JobRules.fail("原简历或解析结果已更新，请重新打开拆分",409)
            if(doc.app!=null)RecruitmentRules.checkRevision(doc.app,mapOf("expectedRevision" to input["expectedApplicationRevision"]),"投递")
            val groups=OfflineSplitRules.groups(input["groups"],doc.keys)
            val pdfGroups=doc.pdf?.let{OfflineSplitRules.pdfGroups(it,groups)}
            val byKey=doc.keys.zip(doc.files).toMap()
            val groupFiles=groups.mapIndexed{index,keys->if(pdfGroups==null)keys.map{byKey.getValue(it)}else{
                val bytes=pdfGroups[index]
                listOf(mapOf("id" to row["assetId"],"fileName" to RecruitmentRules.filename(row["fileName"].toString().substringBeforeLast('.').take(150)+"-拆分${index+1}.pdf"),"mimeType" to "application/pdf","byteSize" to bytes.size,"sha256" to ResumeChecksums.sha256(bytes)))
            }}
            // All document checksum locks use the same order to avoid opposite-group deadlocks.
            val groupHashes=groupFiles.map{it.map{page->page["sha256"].toString()}}
            if(groupHashes.map{ResumeChecksums.document(it)}.distinct().size!=groups.size)JobRules.fail("拆分后的多份简历内容相同，请将同一人的页面归为一份",409)
            groupHashes.sortedBy{ResumeChecksums.document(it)}.forEach{ResumeChecksums.lock(db,it)}
            val matches=groupHashes.map{ResumeChecksums.matches(db,it,id)}
            fun visible(match:Map<String,Any?>):Boolean = try{OfflineIntakeAccess.require(match,actor,db);true}catch(e:com.zz.platform.sd.core.exception.ZZException){if(e.code!=403)throw e;false}
            val conflicts=matches.mapIndexedNotNull{index,rows->if(rows.isEmpty())null else mapOf(
                "group" to index+1,"keepOriginal" to (index==0),
                "restricted" to rows.any{!visible(it)},
                "matches" to rows.filter{visible(it)}.map{match->
                    mapOf("offlineId" to match["id"],"assetId" to match["assetId"],"expectedRevision" to match["revision"],"fileName" to match["fileName"],"jobTitle" to match["jobTitle"],"source" to match["source"],"state" to match["state"],"canReuse" to (index>0&&match["jobId"].toString()==row["jobId"].toString()&&match["state"] in setOf("awaiting_review","ready","claimed")))
                })}
            val byGroup=choices.associateBy{it["group"].toString().toInt()}
            if(choices.any{it["group"].toString().toInt()>groups.size})JobRules.fail("重复收录分组已变化，请重新核对",409)
            val reused=mutableMapOf<Int,Long>()
            for(choice in choices){
                val index=choice["group"].toString().toInt()-1
                if(index==0)continue
                val target=locked.getValue(JobRules.positiveId(choice["offlineId"]))
                if(target["archived"]==true||target["state"] !in setOf("awaiting_review","ready","claimed"))JobRules.fail("第${index+1}份对应的已有收录状态已变化，请重新检查重复收录",409)
                if(target["jobId"].toString()!=row["jobId"].toString())JobRules.fail("仅能复用当前岗位的已有收录",409)
                if(target["revision"].toString()!=choice["expectedRevision"].toString()||target["assetId"].toString()!=choice["assetId"].toString()||matches[index].none{it["id"].toString()==target["id"].toString()})JobRules.fail("第${index+1}份对应的已有收录已变化，请重新检查重复收录",409)
                reused[index]=JobRules.positiveId(target["id"])
            }
            if(conflicts.any{it["group"].toString().toInt() !in byGroup})return@tx mapOf("needsResolution" to true,"conflicts" to conflicts)

            if(doc.parse?.get("state")=="unknown")RecruitmentDb.update(db,"hr_resume_parse",JobRules.positiveId(doc.parse["id"]),mapOf("state" to "cancelled","revision" to doc.parse["revision"].toString().toInt()+1,"leaseUntil" to null),actor)
            val resultIds=groupFiles.mapIndexed{index,preparedFiles->
                reused[index]?.let{return@mapIndexed it.toString()}
                val files=if(pdfGroups==null)preparedFiles else {
                    val key=assets.storeResumeFragment(pdfGroups[index]);createdFiles+=key
                    preparedFiles.map{it+("storageKey" to key)}
                }
                val cid=if(index==0)JobRules.positiveId(row["candidateId"])else RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "待核对线下简历","profile" to "{}","status" to "offline","revision" to 1),actor)
                val target=if(index==0)id else RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to cid,"jobId" to row["jobId"]?.let{JobRules.positiveId(it)},"recommendJobs" to row["recommendJobs"],"source" to row["source"],"importKey" to "split:${ResumeChecksums.sha256("$id:$requestKey".toByteArray())}:$index","fileName" to files.first()["fileName"],"state" to "awaiting_review","revision" to 1),actor)
                val groupId=UUID.randomUUID().toString();val hashes=files.map{it["sha256"].toString()}
                val newAssets=files.mapIndexed{pageIndex,page->
                    val context=mapOf("offlineId" to target.toString(),"offlineAutoParse" to false,"recommendJobIds" to RecruitmentDb.jsonMap(doc.files.first()["uploadContext"])["recommendJobIds"],"mailCapture" to RecruitmentDb.jsonMap((if(doc.pdf==null)page else doc.files.first())["uploadContext"])["mailCapture"],"splitSourceOfflineId" to id.toString(),"splitSourceAssetId" to row["assetId"],"splitSourcePageKeys" to groups[index],"resumeChecksum" to ResumeChecksums.document(hashes),"checksumAlgorithm" to "SHA-256")+(if(doc.pdf==null)mapOf("imageGroup" to true,"imageGroupId" to groupId,"pageIndex" to pageIndex,"pageCount" to files.size)else emptyMap())
                    RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to page["fileName"],"storageKey" to page["storageKey"],"mimeType" to page["mimeType"],"byteSize" to page["byteSize"].toString().toLong(),"sha256" to page["sha256"],"status" to "validated","uploadContext" to RecruitmentDb.encode(context)),actor)
                }
                val parse=RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to cid,"assetId" to newAssets.first(),"state" to "needs_manual","revision" to 1,"attempts" to 0,"output" to "{}","parseTrace" to RecruitmentDb.encode(mapOf("revision" to 1,"phase" to "split","message" to "拆分后请分别重新解析或人工核对，未沿用原混合资料"))),actor)
                RecruitmentDb.update(db,"hr_offline_resume",target,mapOf("assetId" to newAssets.first(),"parseId" to parse,"fileName" to files.first()["fileName"],"state" to "awaiting_review","claimHash" to null,"claimCode" to null,"expiresAt" to null,"revision" to if(index==0)row["revision"].toString().toInt()+1 else 1),actor)
                if(index==0&&doc.app!=null)resetApplication(db,doc.app,target,cid,newAssets,files,parse,actor)
                if(index>0)RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "offline_resume","entityId" to target,"operation" to "split_created","reason" to "从误合并简历拆分，等待独立核对","metadata" to RecruitmentDb.encode(mapOf("sourceOfflineId" to id.toString(),"pageKeys" to groups[index]))),actor)
                target.toString()
            }
            val result=mapOf("id" to id.toString(),"ids" to resultIds,"count" to resultIds.size,"reusedIds" to reused.toSortedMap().values.map{it.toString()},"createdCount" to groups.size-1-reused.size)
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "offline_resume","entityId" to id,"operation" to "split","reason" to "HR按页面拆分误合并简历，保留原文件与历史","metadata" to RecruitmentDb.encode(mapOf("requestKey" to requestKey,"requestHash" to fingerprint,"result" to result,"groups" to groups,"duplicateChoices" to choices,"previousRecord" to row,"previousApplication" to doc.app))),actor)
            result
        }}catch(cause:Exception){createdFiles.forEach{key->try{assets.discardResumeFragment(key)}catch(cleanup:Exception){cause.addSuppressed(cleanup)}};throw cause}
    }
    private fun resetApplication(db:AnylineService<*>,app:Map<String,Any?>,offlineId:Long,cid:Long,newAssets:List<Long>,files:List<Map<String,Any?>>,parse:Long,actor:RecruitmentDb.Actor) {
        val id=JobRules.positiveId(app["id"])
        OfferLifecycle.cancel(db,id,"线下简历拆分，退回资料核对",actor)
        merges.cancelAi(db,id,actor)
        RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled","leaseUntil" to null),"application_record_id=? and state in ('pending','running','blocked','failed','retry_wait')",listOf(id),actor)
        RecruitmentDb.updateWhere(db,"hr_schedule_proposal",mapOf("state" to "cancelled"),"application_record_id=? and state in ('awaiting_interviewer','awaiting_candidate')",listOf(id),actor,true)
        RecruitmentDb.row(db,"hr_candidate",cid,"id",true)
        val number=RecruitmentDb.query(db,"select coalesce(max(version_no),0)+1 as n from hr_resume_version where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+cid).single()["n"].toString().toInt()
        val version=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to cid,"assetId" to newAssets.first(),"parseId" to parse,"versionNo" to number,"profile" to "{}","resumeText" to "","confirmed" to false,"confirmationSource" to "hr_split_pending"),actor)
        val snapshot=RecruitmentDb.jsonMap(app["snapshot"])+mapOf("assetId" to newAssets.first().toString(),"files" to newAssets.mapIndexed{index,asset->mapOf("assetId" to asset.toString(),"fileName" to files[index]["fileName"])},"resumeData" to null,"resumeFields" to emptyMap<String,Any?>(),"resumeText" to "","profile" to emptyMap<String,Any?>(),"contactPhone" to null,"offlineResumeId" to offlineId.toString(),"offlineReviewPending" to true)
        RecruitmentDb.update(db,"hr_application",id,mapOf("resumeVersionId" to version,"snapshot" to RecruitmentDb.encode(snapshot),"currentOfferId" to null,"currentAppointmentId" to null),actor)
        applications.event(db,app,"offline_split","resume_manual","HR拆分误合并简历，第一组保留原投递，待重新核对和初筛",actor,mapOf("offlineResumeId" to offlineId.toString(),"previousResumeVersionId" to app["resumeVersionId"],"previousSnapshot" to RecruitmentDb.jsonMap(app["snapshot"])))
    }
}
