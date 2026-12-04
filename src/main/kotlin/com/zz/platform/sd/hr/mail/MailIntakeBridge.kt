package com.zz.platform.sd.hr.mail

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.noear.solon.annotation.Component
import org.noear.solon.core.handle.UploadedFile
import java.util.UUID

/** Each existing upload transaction is independently recoverable through the immutable importKey. */
@Component
class MailIntakeBridge(private val capture:MailCaptureService,private val offline:OfflineResumeService,private val assets:AssetService,private val parsing:ResumeParsingService) {
    fun transfer(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","groups","excludedPartIds","idempotencyKey"))
        val id=JobRules.positiveId(input["id"]);val(message,connection)=capture.owned(id,actor)
        val mailbox=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(message["headerSnapshot"])["mailbox"])["email"]?.toString()?:connection["email"].toString()
        val parts=MailDb.parts(id).associateBy{it["id"].toString()}
        val groups=input["groups"] as? List<*>?:JobRules.fail("请确认简历分组",400)
        if(groups.size !in 1..30)JobRules.fail("每次转入1到30份简历",400)
        val seen=mutableSetOf<String>()
        val normalized=groups.map{raw->val group=RecruitmentDb.jsonMap(raw);JobRules.rejectUnknown(group,setOf("jobId","partIds"));val job=JobRules.positiveId(group["jobId"]);HrAccess.requireEmployee(actor)
            val ids=(group["partIds"] as? List<*>)?.map{JobRules.positiveId(it).toString()}?:JobRules.fail("简历分组缺少附件",400)
            if(ids.size !in 1..30||ids.any{!seen.add(it)||parts[it]?.get("storageKey")==null})JobRules.fail("分组附件不可用或重复",400)
            if(ids.size>1&&ids.any{parts[it]!!["fileName"].toString().substringAfterLast('.').lowercase() !in setOf("png","jpg","jpeg")})JobRules.fail("多页分组仅支持图片；PDF和Word请分别转入",400)
            if(ids.sumOf{parts[it]!!["byteSize"].toString().toLong()}>ResumeFileLimits.MAX_BYTES)JobRules.fail("单份简历合计超过20MiB",413)
            mapOf("jobId" to job.toString(),"partIds" to ids)
        }
        val excluded=(input["excludedPartIds"] as? List<*>)?.map{JobRules.positiveId(it).toString()}.orEmpty()
        if(excluded.any{it !in parts||!seen.add(it)}||seen!=parts.keys)JobRules.fail("请将每个附件分组或明确排除",400)
        val requestKey=RecruitmentRules.text(input,"idempotencyKey",100,true)
        val fingerprint=MailMime.hash(RecruitmentDb.encode(mapOf("groups" to normalized,"excluded" to excluded.sorted())).toByteArray())
        val token=UUID.randomUUID().toString()
        var manifest:Map<String,Any?> = emptyMap();var alreadyDone=false
        RecruitmentDb.tx{db->val row=MailDb.message(id,db,true);MailAccess.require(MailDb.connection(JobRules.positiveId(row["connectionId"]),db),actor)
            val existing=RecruitmentDb.jsonMap(row["transferManifest"])
            if(existing.isNotEmpty()){
                if(existing["fingerprint"]!=fingerprint||existing["requestKey"]!=requestKey)JobRules.fail("已开始的转入分组及岗位不可改变，请恢复原转入清单",409)
                if(row["state"]=="transferred"){manifest=existing;alreadyDone=true;return@tx}
                if(row["state"]=="transferring"&&row["leaseUntil"]!=null&&RecruitmentDb.instant(row["leaseUntil"])>RecruitmentDb.now())JobRules.fail("转入正在执行，请稍后查看",409)
                manifest=existing
            }else{
                RecruitmentRules.checkRevision(row,input,"采集邮件")
                if(row["decision"]!="resume"||row["state"] !in setOf("captured","needs_review","partial"))JobRules.fail("请先确认本邮件为简历并完成附件采集",409)
                manifest=mapOf("sourceDescription" to "邮箱收录：$mailbox","fingerprint" to fingerprint,"requestKey" to requestKey,"excluded" to excluded,"groups" to normalized.mapIndexed{index,g->g+mapOf("groupId" to "$index-${fingerprint.take(20)}","state" to "pending")})
            }
            RecruitmentDb.update(db,"hr_mail_message",id,mapOf("state" to "transferring","phase" to "transfer","transferManifest" to RecruitmentDb.encode(manifest),"leaseToken" to token,"leaseUntil" to RecruitmentDb.now().plusMinutes(10),"revision" to row["revision"].toString().toInt()+1),actor)
        }
        if(alreadyDone)return capture.detail(id,actor)
        fun persist(state:String){RecruitmentDb.tx{db->val row=MailDb.message(id,db,true);if(row["leaseToken"]!=token||row["leaseUntil"]==null||RecruitmentDb.instant(row["leaseUntil"])<=RecruitmentDb.now())JobRules.fail("转入执行已变化，请刷新",409);MailAccess.require(MailDb.connection(JobRules.positiveId(row["connectionId"]),db),actor)
            RecruitmentDb.update(db,"hr_mail_message",id,mapOf("transferManifest" to RecruitmentDb.encode(manifest),"state" to state,"reason" to if(state=="partial")"部分分组转入未完成，可恢复原转入清单"else if(state=="transferred")"转入完成，请在投递管理核对并确认收录"else"正在按原清单转入收录","errorCode" to if(state=="partial")"INTAKE_INCOMPLETE"else null,"leaseUntil" to if(state=="transferring")RecruitmentDb.now().plusMinutes(10)else null,"leaseToken" to if(state=="transferring")token else null),actor)
            if(state=="transferred"){
                for(partId in excluded)RecruitmentDb.update(db,"hr_mail_part",JobRules.positiveId(partId),mapOf("state" to "excluded"),actor)
                MailDb.event(db,JobRules.positiveId(connection["id"]),id,"transferred","分组转入已完成，资料仍须HR核对确认",actor)
            }
        }}
        val results=(manifest["groups"] as List<*>).map{RecruitmentDb.jsonMap(it).toMutableMap()}
        try{
            for(group in results){
                val job=JobRules.positiveId(group["jobId"]);HrAccess.requireEmployee(actor);capture.owned(id,actor)
                if(group["state"] in setOf("transferred","duplicate"))continue
                val ids=(group["partIds"] as List<*>).map{it.toString()};val selected=ids.map{parts[it]!!}
                val files=selected.mapIndexed{index,p->mapOf("key" to "mail$index","fileName" to p["fileName"],"size" to p["byteSize"],"sha256" to p["sha256"])}
                val source=manifest["sourceDescription"].toString()
                val prepare=offline.prepare(mapOf("jobId" to job,"source" to source,"importKey" to "mail:$id:${group["groupId"]}")+if(selected.size==1)mapOf("fileName" to selected[0]["fileName"],"size" to selected[0]["byteSize"],"sha256" to selected[0]["sha256"])else mapOf("files" to files),actor)
                if(prepare["duplicateContent"]==true){group["state"]="duplicate";manifest=manifest+("groups" to results);persist("transferring");continue}
                val offlineId=JobRules.positiveId(prepare["id"]);group["offlineId"]=offlineId.toString()
                val permits=if(selected.size==1)listOf(prepare)else (prepare["pages"] as List<*>).map{RecruitmentDb.jsonMap(it)}
                for((index,part) in selected.withIndex()){
                    val permit=permits[index]
                    val assetId=if(permit["assetId"]!=null)JobRules.positiveId(permit["assetId"])else{
                        val bytes=MailFileStore.read(part["storageKey"].toString());if(MailMime.hash(bytes)!=part["sha256"])JobRules.fail("暂存简历内容已变化",409)
                        val output=try{assets.upload(RecruitmentDb.jsonMap(permit["permit"])["ticket"].toString(),UploadedFile(part["mimeType"].toString(),bytes.inputStream(),part["fileName"].toString()))}catch(e:com.zz.platform.sd.core.exception.ZZException){if(e.code==409&&e.message==ResumeChecksums.duplicateMessage){group["state"]="duplicate";break}else throw e}
                        JobRules.positiveId(output["id"])
                    }
                    RecruitmentDb.tx{db->val row=MailDb.message(id,db,true);if(row["leaseToken"]!=token)JobRules.fail("转入租约已变化",409);MailAccess.require(MailDb.connection(JobRules.positiveId(row["connectionId"]),db),actor);HrAccess.requireEmployee(actor)
                        val asset=RecruitmentDb.row(db,"hr_asset",assetId,"upload_context::text as upload_context")
                        val metadata=mapOf("mailMessageId" to id.toString(),"connectionId" to connection["id"],"mailboxAddress" to mailbox,"mailboxName" to connection["name"],"scopeVersion" to message["scopeVersion"],"collectionChannel" to "email","platformSource" to "unknown","capturedAt" to message["foundTime"])
                        RecruitmentDb.update(db,"hr_asset",assetId,mapOf("uploadContext" to RecruitmentDb.encode(RecruitmentDb.jsonMap(asset["uploadContext"])+("mailCapture" to metadata))),actor)
                        RecruitmentDb.update(db,"hr_mail_part",JobRules.positiveId(part["id"]),mapOf("linkedAssetId" to assetId,"state" to "transferred"),actor)
                    }
                }
                if(group["state"]=="duplicate"){manifest=manifest+("groups" to results);persist("transferring");continue}
                val record=RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",offlineId,"asset_id,state")
                if(record["state"]=="awaiting_file")JobRules.fail("简历分组尚未完整导入",409)
                parsing.startOffline(JobRules.positiveId(record["assetId"]))
                group["state"]="transferred";manifest=manifest+("groups" to results);persist("transferring")
            }
            manifest=manifest+("groups" to results);persist("transferred")
        }catch(e:Exception){manifest=manifest+("groups" to results);persist("partial");throw e}
        return capture.detail(id,actor)
    }
}
