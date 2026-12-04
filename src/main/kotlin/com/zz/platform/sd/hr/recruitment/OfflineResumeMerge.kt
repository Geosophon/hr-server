package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import java.util.UUID

/** Rebuilds a document while preserving the chosen application and immutable source assets. */
@Component
class OfflineResumeMerge(private val assets:AssetService,private val parsing:ResumeParsingService,private val applications:OfflineMergeApplications) {
    private data class Snapshot(val records:List<Map<String,Any?>>,val pages:List<Map<String,Any?>>,val applications:List<Map<String,Any?>>)
    private fun ids(raw:Any?):List<Long> {
        val values=raw as? List<*>?:JobRules.fail("请选择需要合并的收录记录",400)
        if(values.size !in 2..30)JobRules.fail("每次请选择2至30条收录记录",400)
        val ids=values.map{JobRules.positiveId(it)}
        if(ids.distinct().size!=ids.size)JobRules.fail("收录记录不能重复",400)
        return ids
    }
    private fun snapshot(db:AnylineService<*>,ids:List<Long>,actor:RecruitmentDb.Actor,lock:Boolean):Snapshot {
        val records=ids.sorted().map{id->
            val row=RecruitmentDb.row(db,"hr_offline_resume",id,"id,candidate_id,job_id,asset_id,parse_id,application_record_id,state,archived,revision,source,claimed_by,file_name",lock)
            OfflineIntakeAccess.require(row,actor,db)
            if(row["archived"]==true||row["state"] !in setOf("awaiting_review","ready","claimed")||row["assetId"]==null)JobRules.fail("请选择上传完整且尚未归档的收录记录",409)
            val context=RecruitmentDb.jsonMap(RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(row["assetId"]),"upload_context::text as upload_context")["uploadContext"])
            row+mapOf("candidateId" to (row["claimedBy"]?:row["candidateId"]),"applicationRecordId" to (row["applicationRecordId"]?:context["mergedPrimaryApplicationId"]),"mergeClaimed" to (context["mergedPrimaryClaimed"]==true),"archivedApplicationIds" to (context["mergedArchivedApplicationIds"] as? List<*>).orEmpty())
        }
        val apps=applications.rows(db,records,actor,lock)
        val parses=records.mapNotNull{it["parseId"]?.let{raw->JobRules.positiveId(raw)}}.distinct().sorted().associateWith{id->
            val parse=RecruitmentDb.row(db,"hr_resume_parse",id,"id,state,revision,candidate_id,asset_id",lock)
            if(parse["state"] in setOf("pending","running"))JobRules.fail("所选简历仍在排队或解析，请待任务结束后合并",409)
            val active=RecruitmentDb.query(db,"select id from hr_agent_task where tenant_id=? and application_id=? and call_id in (select id from hr_agent_step_execution where tenant_id=? and application_id=? and source_type='candidate_resume' and source_id=?) and state in ('queued','running')"+(if(lock)" for update"else""),RecruitmentDb.scope+RecruitmentDb.scope+id)
            if(active.isNotEmpty())JobRules.fail("所选简历仍有执行中的解析任务，请稍后合并",409)
            parse
        }
        val ordered=ids.map{id->records.single{it["id"].toString()==id.toString()}}.map{record->
            val parse=record["parseId"]?.let{parses.getValue(JobRules.positiveId(it))}
            if(parse!=null&&(parse["candidateId"].toString()!=record["candidateId"].toString()||parse["assetId"].toString()!=record["assetId"].toString()))JobRules.fail("解析记录归属已变化，请刷新后重试",409)
            record+mapOf("parseRevision" to parse?.get("revision"),"parseState" to parse?.get("state"),"applicationRevision" to apps.firstOrNull{it["id"].toString()==record["applicationRecordId"]?.toString()}?.get("revision"))
        }
        val pages=ordered.flatMap{record->
            val root=RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(record["assetId"]),"id,candidate_id,kind,status,file_name,storage_key,mime_type,byte_size,sha256,upload_context::text as upload_context")
            val context=RecruitmentDb.jsonMap(root["uploadContext"])
            val stored=if(context["imageGroup"]==true){
                if(context["offlineId"].toString()!=record["id"].toString())JobRules.fail("图片分组归属已变化，请刷新",409)
                val group=assets.offlinePages(db,JobRules.positiveId(record["id"]),JobRules.positiveId(record["candidateId"]),context["imageGroupId"]?.toString())
                val count=JobRules.integer(context["pageCount"],"简历页数",1,30)
                if(group.size!=count||group.map{RecruitmentDb.jsonMap(it["uploadContext"])["pageIndex"]}!=(0 until count).toList()||group.first()["id"].toString()!=root["id"].toString())JobRules.fail("简历图片缺页或页序无效",409)
                group
            }else listOf(root)
            stored.map{page->
                if(page["candidateId"].toString()!=record["candidateId"].toString()||page["kind"]!="resume"||page["status"]!="validated"||page["fileName"].toString().substringAfterLast('.').lowercase() !in setOf("png","jpg","jpeg"))JobRules.fail("仅支持合并有效的PNG/JPG简历图片",409)
                page+mapOf("offlineId" to record["id"])
            }
        }
        ResumeImageGroups.files(pages.map{mapOf("key" to "asset_${it["id"]}","fileName" to it["fileName"],"size" to it["byteSize"],"sha256" to it["sha256"])})
        if(pages.map{it["sha256"]}.distinct().size!=pages.size)JobRules.fail("所选记录包含内容重复的图片，请取消勾选重复记录后重试",409)
        return Snapshot(ordered,pages,apps)
    }
    fun preview(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("action","ids"))
        val ids=ids(input["ids"])
        return RecruitmentDb.tx{db->val snapshot=snapshot(db,ids,actor,false)
            val resumes=snapshot.records.map{record->
                val job=record["jobId"]?.let{RecruitmentDb.query(db,"select title from hr_job where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+JobRules.positiveId(it)).firstOrNull()}?:mapOf("title" to "不确定")
                val app=snapshot.applications.firstOrNull{it["id"].toString()==record["applicationRecordId"]?.toString()}
                mapOf("id" to record["id"],"fileName" to record["fileName"],"jobId" to record["jobId"],"jobTitle" to job["title"],"source" to record["source"],"applicationRecordId" to app?.get("id"),"state" to app?.get("state"),"hasOffer" to (app?.get("currentOfferId")!=null))
            }
            mapOf("requestKey" to UUID.randomUUID().toString(),"records" to snapshot.records.map{mapOf("id" to it["id"],"expectedRevision" to it["revision"],"parseId" to it["parseId"],"parseRevision" to it["parseRevision"],"applicationRecordId" to it["applicationRecordId"],"applicationRevision" to it["applicationRevision"])},"resumes" to resumes,"applications" to snapshot.applications.map{mapOf("id" to it["id"],"state" to it["state"],"name" to RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(it["snapshot"])["profile"])["name"],"hasOffer" to (it["currentOfferId"]!=null))},"pages" to snapshot.pages.map{mapOf("assetId" to it["id"],"fileName" to it["fileName"],"offlineId" to it["offlineId"] )})}
    }
    fun merge(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("action","requestKey","records","assetIds","confirmed","primaryOfflineId"))
        if(input["confirmed"]!=true)JobRules.fail("请确认这些图片属于同一份简历并核对页序",400)
        val requestKey=RecruitmentRules.text(input,"requestKey",80,true)
        if(!Regex("[A-Za-z0-9_-]{1,100}").matches(requestKey))JobRules.fail("合并请求标识无效",400)
        val raw=input["records"] as? List<*>?:JobRules.fail("合并记录清单无效",400)
        val expected=raw.map{RecruitmentDb.jsonMap(it).also{row->JobRules.rejectUnknown(row,setOf("id","expectedRevision","parseId","parseRevision","applicationRecordId","applicationRevision"))}}
        val ids=ids(expected.map{it["id"]})
        val assetIds=(input["assetIds"] as? List<*>)?.map{JobRules.positiveId(it)}?:JobRules.fail("请核对图片页序",400)
        if(assetIds.size !in 2..30||assetIds.distinct().size!=assetIds.size)JobRules.fail("图片页数或页序无效",400)
        val primaryOfflineId=input["primaryOfflineId"]?.let{JobRules.positiveId(it)}?:JobRules.fail("请选择主简历，合并后沿用其职位和投递",400)
        if(primaryOfflineId !in ids)JobRules.fail("主简历不属于所选收录记录",400)
        val fingerprint=ResumeChecksums.sha256(RecruitmentDb.encode(mapOf("records" to expected,"assetIds" to assetIds.map{it.toString()},"primaryOfflineId" to primaryOfflineId.toString())).toByteArray())
        val result=RecruitmentDb.tx{db->
            val key="merge:$requestKey"
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("offline-import:$key"))
            val existing=RecruitmentDb.query(db,"select r.id,r.job_id,r.parse_id,r.archived,a.upload_context::text as upload_context from hr_offline_resume r join hr_asset a on a.id=r.asset_id and a.tenant_id=r.tenant_id and a.application_id=r.application_id where r.tenant_id=? and r.application_id=? and (r.import_key=? or a.upload_context->>'mergeRequestKey'=?)",RecruitmentDb.scope+listOf(key,key)).firstOrNull()
            if(existing!=null){if(existing["archived"]==true)JobRules.fail("该合并记录已归档，请刷新列表",409);OfflineIntakeAccess.require(existing,actor,db);if(RecruitmentDb.jsonMap(existing["uploadContext"])["mergeRequestHash"]!=fingerprint)JobRules.fail("合并请求内容已变化，请重新选择记录",409);return@tx mapOf("id" to existing["id"],"parseId" to existing["parseId"],"pageCount" to assetIds.size)}
            val snapshot=snapshot(db,ids,actor,true)
            val primaryRecord=snapshot.records.single{it["id"].toString()==primaryOfflineId.toString()}
            val primaryId=primaryRecord["applicationRecordId"]?.let{JobRules.positiveId(it)}
            for(record in snapshot.records){val revision=expected.single{it["id"].toString()==record["id"].toString()};RecruitmentRules.checkRevision(record,revision);if(record["parseId"]?.toString()!=revision["parseId"]?.toString()||record["parseRevision"]?.toString()!=revision["parseRevision"]?.toString()||record["applicationRecordId"]?.toString()!=revision["applicationRecordId"]?.toString()||record["applicationRevision"]?.toString()!=revision["applicationRevision"]?.toString())JobRules.fail("原解析记录已更新，请重新选择合并",409)}
            if(snapshot.pages.map{JobRules.positiveId(it["id"])}.toSet()!=assetIds.toSet())JobRules.fail("合并图片清单已变化或包含其他简历，请刷新后重试",409)
            val ordered=assetIds.map{id->snapshot.pages.single{JobRules.positiveId(it["id"])==id}}
            if(ordered.any{!assets.localFileAvailable(it["storageKey"])})JobRules.fail("原图片当前不可读取，请恢复文件后再合并",409)
            val hashes=ordered.map{it["sha256"].toString()};ResumeChecksums.lock(db,hashes)
            if(ResumeChecksums.exists(db,hashes))JobRules.fail("相同图片和页序的完整简历已收录，请核对已有记录",409)
            val candidate=JobRules.positiveId(primaryRecord["candidateId"])
            val id=primaryOfflineId
            val archivedApps=snapshot.applications.filter{it["id"].toString()!=primaryId?.toString()}
            val archivedIds=(archivedApps.map{JobRules.positiveId(it["id"])}+snapshot.records.flatMap{(it["archivedApplicationIds"] as? List<*>).orEmpty()}.map{JobRules.positiveId(it)}).distinct().filter{it!=primaryId}
            val newAssets=ordered.mapIndexed{index,page->
                val context=mapOf("offlineId" to id.toString(),"offlineAutoParse" to true,"imageGroup" to true,"imageGroupId" to requestKey,"pageKey" to "asset_${page["id"]}","pageIndex" to index,"pageCount" to ordered.size,"mailCapture" to RecruitmentDb.jsonMap(page["uploadContext"])["mailCapture"],"mergedFromAssetId" to page["id"],"mergedFromOfflineId" to page["offlineId"],"mergeRequestHash" to fingerprint,"mergeRequestKey" to key,"mergedPrimaryApplicationId" to primaryId?.toString(),"mergedSourceIds" to ids.map{it.toString()},"mergedArchivedApplicationIds" to archivedIds.map{it.toString()},"mergedPrimaryClaimed" to (primaryRecord["claimedBy"]!=null||primaryRecord["mergeClaimed"]==true),"resumeChecksum" to ResumeChecksums.document(hashes),"checksumAlgorithm" to "SHA-256")
                RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate,"kind" to "resume","fileName" to page["fileName"],"storageKey" to page["storageKey"],"mimeType" to page["mimeType"],"byteSize" to page["byteSize"].toString().toLong(),"sha256" to page["sha256"],"status" to "validated","uploadContext" to RecruitmentDb.encode(context)),actor)
            }
            RecruitmentDb.update(db,"hr_offline_resume",id,mapOf("assetId" to newAssets.first(),"fileName" to ordered.first()["fileName"],"state" to "awaiting_review","parseId" to null,"claimHash" to null,"claimCode" to null,"expiresAt" to null)+mapOf("revision" to primaryRecord["revision"].toString().toInt()+1),actor)
            archivedApps.forEach{applications.archive(db,it,primaryId,id,actor)}
            if(primaryId!=null)applications.pending(db,primaryId,id,ids,archivedIds,actor)
            for(record in snapshot.records){
                record["parseId"]?.takeIf{record["parseState"]=="unknown"}?.let{RecruitmentDb.update(db,"hr_resume_parse",JobRules.positiveId(it),mapOf("state" to "cancelled","revision" to record["parseRevision"].toString().toInt()+1,"leaseUntil" to null),actor)}
                if(record["id"].toString()!=id.toString())RecruitmentDb.update(db,"hr_offline_resume",JobRules.positiveId(record["id"]),mapOf("archived" to true,"state" to "closed","revision" to record["revision"].toString().toInt()+1,"claimHash" to null,"claimCode" to null,"expiresAt" to null),actor)
                RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "offline_resume","entityId" to JobRules.positiveId(record["id"]),"operation" to "merge_source","reason" to "HR确认多条图片收录属于同一份简历","metadata" to RecruitmentDb.encode(mapOf("mergedInto" to id.toString(),"previousRevision" to record["revision"],"previousRecord" to record))),actor)
            }
            val parseId=parsing.enqueueTask(db,mapOf("assetId" to newAssets.first()),actor)
            RecruitmentDb.update(db,"hr_offline_resume",id,mapOf("parseId" to parseId),actor)
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "offline_resume","entityId" to id,"operation" to "merge","reason" to "合并简历图片并重新解析","metadata" to RecruitmentDb.encode(mapOf("sourceIds" to ids.map{it.toString()},"sourceAssetIds" to assetIds.map{it.toString()},"parseId" to parseId.toString()))),actor)
            mapOf("id" to id.toString(),"parseId" to parseId.toString(),"pageCount" to ordered.size)
        }
        parsing.start(JobRules.positiveId(result["parseId"]))
        return result
    }
}
