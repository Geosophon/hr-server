package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import org.noear.solon.core.handle.UploadedFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class OfflineResumeDedupDatabaseTest {
    @Test fun `checksums reject renamed legacy forged concurrent and grouped duplicates without parsing`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38102","--dubbo.protocol.port=22302","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.mail-capture.enabled=false","--hr.livekit.enabled=false","--hr.rtcTranscription.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val fixture=IsolatedRecruitmentFixture();val paths=java.util.concurrent.CopyOnWriteArrayList<Path>()
        val assets=Solon.context().getBean(AssetService::class.java);val offline=Solon.context().getBean(OfflineResumeService::class.java)
        val jobs=Solon.context().getBean(JobRepository::class.java)
        val root=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
        val hr=RecruitmentDb.Actor(JobRules.positiveId(root["id"]),root["name"].toString(),"employee")
        fun count(table:String)=RecruitmentDb.query("select count(*) as n from $table").single()["n"].toString().toInt()
        fun upload(permit:Any?,name:String,bytes:ByteArray):Map<String,Any?> {
            val result=assets.upload(RecruitmentDb.jsonMap(permit)["ticket"].toString(),UploadedFile("application/octet-stream",bytes.inputStream(),name))
            val key=RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(result["id"]),"storage_key")["storageKey"].toString()
            paths.add(Path.of(".local/private-assets",key));return result
        }
        try {
            val category=RecruitmentDb.query("select c.id from hr_job_category c join hr_job_category p on p.id=c.parent_id where c.tenant_id=? and c.application_id=? and c.status='enabled' and p.status='enabled' order by c.id limit 1",RecruitmentDb.scope).single()
            val job=jobs.save(mapOf("jobCode" to "DEDUP_${UUID.randomUUID().toString().take(8)}","title" to "校验去重合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "校验去重测试","requirements" to "仅合成资料","categoryId" to category["id"],"firstInterviewMode" to "human"),JobAccess.Actor(hr.id,hr.name))
            val jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(hr.id,hr.name))
            fun prepare(name:String,bytes:ByteArray,sha:String?=ResumeChecksums.sha256(bytes),intakeName:String?=null)=offline.prepare(mapOf("jobId" to jobId,"source" to "合成测试","importKey" to UUID.randomUUID().toString(),"fileName" to name,"size" to bytes.size)+(sha?.let{mapOf("sha256" to it)}?:emptyMap())+(intakeName?.let{mapOf("intakeName" to it)}?:emptyMap()),hr)
            val a="%PDF-1.7\nsynthetic A\n".toByteArray();val b="%PDF-1.7\nsynthetic B\n".toByteArray()
            val title="弹窗填写的收录名称（未解析）"
            val first=prepare("a.pdf",a,intakeName=title)
            assertEquals("文件大小与授权不一致",assertFailsWith<ZZException>{upload(first["permit"],"a-renamed.pdf",a.copyOf(a.size-1))}.message)
            val result=upload(first["permit"],"a-renamed.pdf",a)
            assertEquals("a.pdf",result["fileName"],"The ticket name remains authoritative when the multipart name changes")
            val id=JobRules.positiveId(first["id"]);val assetId=JobRules.positiveId(result["id"])
            assertEquals(ResumeChecksums.sha256(a),offline.detail(id,hr)["resumeChecksum"])
            val named=offline.detail(id,hr)
            assertEquals(title,named["intakeName"]);assertEquals("a.pdf",named["fileName"])
            assertEquals("待核对线下简历",named["name"],"Document titles never become candidate names")
            assertEquals(ResumeChecksums.sha256(a),named["resumeChecksum"])
            val found=offline.list(mapOf("keyword" to title),hr)["data"] as List<*>
            assertEquals(1,found.size);assertEquals(title,RecruitmentDb.jsonMap(found.single())["intakeName"])
            assertEquals(400,assertFailsWith<ZZException>{prepare("too-long.pdf",b,intakeName="名".repeat(181))}.code)
            val context=RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",assetId,"upload_context::text as upload_context")["uploadContext"])
            assertEquals(ResumeChecksums.sha256(a),context["resumeChecksum"])
            val candidates=count("hr_candidate");val records=count("hr_offline_resume")
            assertEquals(true,prepare("renamed.pdf",a)["duplicateContent"])
            assertEquals(candidates,count("hr_candidate"));assertEquals(records,count("hr_offline_resume"))
            // Old records already carry verified file hashes; no backfill is required.
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_asset",assetId,mapOf("uploadContext" to RecruitmentDb.encode(context-setOf("resumeChecksum","checksumAlgorithm"))),hr)}
            assertEquals(true,prepare("legacy.pdf",a)["duplicateContent"])
            // Old clients without a preflight hash cannot bypass authoritative byte checks.
            val legacy=prepare("old-client.pdf",a,null)
            assertEquals(ResumeChecksums.duplicateMessage,assertFailsWith<ZZException>{upload(legacy["permit"],"old-client.pdf",a)}.message)
            assertEquals(1,count("hr_asset"))
            val forged=prepare("forged.pdf",a,ResumeChecksums.sha256(b))
            assertEquals(409,assertFailsWith<ZZException>{upload(forged["permit"],"forged-renamed.pdf",a)}.code)
            assertEquals(1,count("hr_asset"))
            // Both preparations succeed before either upload. Exactly one final transaction wins.
            val concurrent=List(2){index->prepare("race$index.pdf",b)};val pool=Executors.newFixedThreadPool(2)
            try {
                val gate=java.util.concurrent.CountDownLatch(1)
                val futures=concurrent.mapIndexed{index,record->pool.submit<String>{gate.await();try{upload(record["permit"],"race$index.pdf",b);"uploaded"}catch(e:ZZException){assertEquals(409,e.code);assertEquals(ResumeChecksums.duplicateMessage,e.message);"duplicate"}}}
                gate.countDown();assertEquals(listOf("duplicate","uploaded"),futures.map{it.get(15,TimeUnit.SECONDS)}.sorted())
            } finally{pool.shutdownNow()}
            assertEquals(2,count("hr_asset"))
            val defaults=(offline.list(emptyMap(),hr)["data"] as List<*>).map{RecruitmentDb.jsonMap(it)}.single{it["id"].toString()!=id.toString()}
            assertEquals(defaults["fileName"],defaults["intakeName"])
            fun image(color:Int):ByteArray {val bitmap=java.awt.image.BufferedImage(2,2,java.awt.image.BufferedImage.TYPE_INT_RGB);bitmap.setRGB(0,0,color);return java.io.ByteArrayOutputStream().use{javax.imageio.ImageIO.write(bitmap,"png",it);it.toByteArray()}}
            val p=image(0xff0000);val q=image(0x00ff00);val s=image(0x0000ff)
            fun group(pages:List<ByteArray>,complete:Boolean=true,intakeName:String="分组简历名称"):Map<String,Any?> {
                val manifest=pages.mapIndexed{index,bytes->mapOf("key" to "page$index","fileName" to "page$index.png","size" to bytes.size,"sha256" to ResumeChecksums.sha256(bytes))}
                val prepared=offline.prepare(mapOf("jobId" to jobId,"source" to "合成测试","importKey" to UUID.randomUUID().toString(),"files" to manifest,"intakeName" to intakeName),hr)
                if(prepared["duplicateContent"]!=true&&complete){val permits=(prepared["pages"] as List<*>).map{RecruitmentDb.jsonMap(it)};pages.forEachIndexed{index,bytes->upload(permits[index]["permit"],"page$index.png",bytes)}}
                return prepared
            }
            val grouped=group(listOf(p,q));assertEquals("分组简历名称",offline.detail(JobRules.positiveId(grouped["id"]),hr)["intakeName"]);assertEquals(ResumeChecksums.document(listOf(ResumeChecksums.sha256(p),ResumeChecksums.sha256(q))),offline.detail(JobRules.positiveId(grouped["id"]),hr)["resumeChecksum"])
            val before=count("hr_asset");assertEquals(true,group(listOf(p,q))["duplicateContent"]);assertEquals(before,count("hr_asset"))
            assertNotNull(group(listOf(p,s))["id"],"One shared page does not duplicate the complete resume")
            assertNotNull(group(listOf(q,p))["id"],"Page order is part of document identity")
            val singleton=prepare("single.png",p);upload(singleton["permit"],"single.png",p)
            assertEquals(true,group(listOf(p))["duplicateContent"],"Single image and single-page group are equivalent")
            val visible=offline.list(emptyMap(),hr)["data"] as List<*>
            assertEquals(6,visible.size,"Rejected attempts stay hidden and never form intake records")
            assertEquals(0,count("hr_resume_parse"));assertEquals(0,count("hr_agent_task"))
            // Deleted legacy intakes must release exact-content dedup without a data migration.
            RecruitmentDb.tx{db->
                RecruitmentDb.update(db,"hr_offline_resume",id,mapOf("archived" to true,"state" to "closed"),hr)
                RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "offline_resume","entityId" to id,"operation" to "delete","reason" to "旧版删除合成记录","metadata" to "{}"),hr)
            }
            // An active intake referencing the same old asset must still be protected.
            val retained=RecruitmentDb.tx{db->
                val candidate=RecruitmentDb.row(db,"hr_asset",assetId,"candidate_id")["candidateId"]
                val placeholder=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "有效引用占位","profile" to "{}","status" to "offline","revision" to 1),hr)
                RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to placeholder,"claimedBy" to JobRules.positiveId(candidate),"jobId" to jobId,"source" to "有效引用合成测试","importKey" to UUID.randomUUID().toString(),"fileName" to "retained.pdf","state" to "awaiting_review","revision" to 1,"assetId" to assetId),hr)
            }
            assertEquals(true,prepare("still-in-use.pdf",a)["duplicateContent"])
            assertTrue(RecruitmentDb.tx{db->OfflineResumeDeletion.retire(db,id,hr)}.isEmpty())
            assertEquals("validated",RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",assetId,"status")["status"])
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_offline_resume",retained,mapOf("archived" to true,"state" to "closed"),hr)}
            val replacement=prepare("deleted-reupload.pdf",a)
            assertNotEquals(true,replacement["duplicateContent"],"Archived deleted files must not block re-upload")
            val replacementAsset=upload(replacement["permit"],"deleted-reupload.pdf",a)
            val replacementId=JobRules.positiveId(replacement["id"])
            val replacementAssetId=JobRules.positiveId(replacementAsset["id"])
            val replacementKey=RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",replacementAssetId,"storage_key")["storageKey"].toString()
            val resumeData=ResumeRecord.data(mapOf("baseInfo" to mapOf("name" to "删除回归合成候选人","phone" to "19900009991")))
            val replacementParse=RecruitmentDb.tx{db->
                val candidate=RecruitmentDb.row(db,"hr_asset",replacementAssetId,"candidate_id")["candidateId"]
                val parseId=RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to JobRules.positiveId(candidate),"assetId" to replacementAssetId,"state" to "needs_review","revision" to 1,"attempts" to 1,"output" to RecruitmentDb.encode(resumeData))+ResumeRecord.storage(resumeData),hr)
                RecruitmentDb.update(db,"hr_offline_resume",replacementId,mapOf("parseId" to parseId),hr)
                parseId
            }
            val readyReview=offline.detail(replacementId,hr)
            val application=offline.confirm(mapOf("id" to replacementId,"expectedRevision" to readyReview["revision"],"parseRevision" to 1,"name" to "删除回归合成候选人","phone" to "19900009991","resumeData" to resumeData,"confirmed" to true),hr)
            val appId=JobRules.positiveId(application["id"])
            val versionId=JobRules.positiveId(RecruitmentDb.row(RecruitmentDb.db(),"hr_application",appId,"resume_version_id")["resumeVersionId"])
            val ready=offline.detail(replacementId,hr)
            Solon.context().getBean(OfflineResumeMaintenance::class.java).withdraw(mapOf("id" to replacementId,"expectedRevision" to ready["revision"],"expectedApplicationRevision" to ready["applicationRevision"],"confirmed" to true),hr)
            val replacementReview=offline.detail(replacementId,hr)
            val replacementCandidate=JobRules.positiveId(replacementReview["candidateId"])
            val otherCandidate=JobRules.positiveId(RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",assetId,"candidate_id")["candidateId"])
            assertTrue(ApplicationDedup.recent(RecruitmentDb.db(),replacementCandidate,null),"Withdrawal alone must still count as a submission")
            assertTrue(ApplicationDedup.recent(RecruitmentDb.db(),otherCandidate,"19900009991"))
            offline.delete(mapOf("id" to replacementId,"expectedRevision" to replacementReview["revision"],"expectedApplicationRevision" to replacementReview["applicationRevision"]),hr)
            assertEquals("{}",RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_parse",replacementParse,"output::text as output")["output"])
            assertEquals("",RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_version",versionId,"resume_text")["resumeText"])
            assertEquals(true,RecruitmentDb.row(RecruitmentDb.db(),"hr_application",appId,"archived")["archived"])
            assertEquals("deleted",RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",replacementAssetId,"status")["status"])
            assertFalse(Files.exists(Path.of(".local/private-assets",replacementKey)),"Deleting an exclusive intake removes its file bytes")
            assertFalse(ApplicationDedup.recent(RecruitmentDb.db(),replacementCandidate,null),"Explicit deletion must release the original candidate's submission")
            assertFalse(ApplicationDedup.recent(RecruitmentDb.db(),otherCandidate,"+86 19900009991"),"Explicit deletion must release checked-phone dedup across accounts")
            val afterDelete=prepare("after-delete.pdf",a)
            assertNotEquals(true,afterDelete["duplicateContent"])
            val afterDeleteAsset=upload(afterDelete["permit"],"after-delete.pdf",a)
            val afterDeleteId=JobRules.positiveId(afterDelete["id"])
            RecruitmentDb.tx{db->
                val candidate=RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(afterDeleteAsset["id"]),"candidate_id")["candidateId"]
                val parseId=RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to JobRules.positiveId(candidate),"assetId" to JobRules.positiveId(afterDeleteAsset["id"]),"state" to "needs_review","revision" to 1,"attempts" to 1,"output" to RecruitmentDb.encode(resumeData))+ResumeRecord.storage(resumeData),hr)
                RecruitmentDb.update(db,"hr_offline_resume",afterDeleteId,mapOf("parseId" to parseId),hr)
            }
            val afterDeleteReview=offline.detail(afterDeleteId,hr)
            val resubmitted=offline.confirm(mapOf("id" to afterDeleteId,"expectedRevision" to afterDeleteReview["revision"],"parseRevision" to 1,"name" to "删除回归合成候选人","phone" to "19900009991","resumeData" to resumeData,"confirmed" to true),hr)
            assertNotEquals(appId,JobRules.positiveId(resubmitted["id"]),"Re-upload and confirmation create a fresh submission after deletion")
            assertTrue(ApplicationDedup.recent(RecruitmentDb.db(),otherCandidate,"19900009991"),"Another live submission must still block the same checked phone")

            // A grouped deletion clears all its pages while preserving another document's shared bytes.
            val groupId=JobRules.positiveId(grouped["id"])
            val groupAssets=RecruitmentDb.query("select id,storage_key from hr_asset where upload_context->>'offlineId'=? order by id",listOf(groupId.toString()))
            val shared=groupAssets.first()
            val sharedAsset=RecruitmentDb.tx{db->
                val source=RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(shared["id"]),"candidate_id,file_name,storage_key,mime_type,byte_size,sha256")
                RecruitmentDb.insert(db,"hr_asset",source+mapOf("candidateId" to JobRules.positiveId(source["candidateId"]),"byteSize" to source["byteSize"].toString().toLong(),"kind" to "resume","status" to "validated","uploadContext" to "{}"),hr)
            }
            val groupReview=offline.detail(groupId,hr)
            offline.delete(mapOf("id" to groupId,"expectedRevision" to groupReview["revision"]),hr)
            assertTrue(Files.exists(Path.of(".local/private-assets",shared["storageKey"].toString())),"A different valid asset still uses these bytes")
            assertEquals("validated",RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",sharedAsset,"status")["status"])
            assertTrue(groupAssets.all{RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(it["id"]),"status")["status"]=="deleted"})
            assertNotEquals(true,group(listOf(p,q),complete=false)["duplicateContent"],"A shared page must not block re-upload of the deleted complete group")

        } finally{try{paths.forEach{Files.deleteIfExists(it)};fixture.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}}
    }
}
