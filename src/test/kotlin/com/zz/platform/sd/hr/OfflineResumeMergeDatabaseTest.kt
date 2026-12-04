package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class OfflineResumeMergeDatabaseTest {
    @Test fun `merges submitted image intakes into chosen application without losing recruiting history`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38118","--dubbo.protocol.port=22318","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val files=mutableListOf<Path>()
        try {IsolatedRecruitmentFixture().use {
            val root=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            val actor=RecruitmentDb.Actor(JobRules.positiveId(root["id"]),root["name"].toString(),"employee")
            val foreign=RecruitmentDb.Actor(RecruitmentDb.id(),"无权限合成员工","employee")
            val merger=Solon.context().getBean(OfflineResumeMerge::class.java)
            val offline=Solon.context().getBean(OfflineResumeService::class.java)
            val recruitment=Solon.context().getBean(RecruitmentService::class.java)
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val job=jobs.save(mapOf("jobCode" to "MERGE_${UUID.randomUUID()}","title" to "图片合并合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成验证","requirements" to "合成验证"),JobAccess.Actor(actor.id,actor.name))
            val jid=JobRules.positiveId(job["id"]);jobs.publish(jid,1,JobAccess.Actor(actor.id,actor.name))
            val jvid=JobRules.positiveId(jobs.detail(jid)["publishedVersionId"])
            val secondJob=jobs.save(mapOf("jobCode" to "MERGE_${UUID.randomUUID()}","title" to "跨职位合并合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成验证","requirements" to "合成验证"),JobAccess.Actor(actor.id,actor.name))
            val otherJobId=JobRules.positiveId(secondJob["id"]);jobs.publish(otherJobId,1,JobAccess.Actor(actor.id,actor.name))
            val otherVersionId=JobRules.positiveId(jobs.detail(otherJobId)["publishedVersionId"])
            val data=ResumeRecord.data(mapOf("baseInfo" to mapOf("name" to "合成多页测试","phone" to "19900000001"),"skills" to listOf("SQL")))
            var serial=0
            fun intake(submitted:Boolean=true,state:String="waiting_interview",jobId:Long=jid,source:String="合成验证"):Map<String,Long> {
                val n=++serial;val bytes=byteArrayOf(n.toByte());val key=UUID.randomUUID().toString()
                val path=Path.of(".local/private-assets",key).toAbsolutePath();Files.createDirectories(path.parent);Files.write(path,bytes);files.add(path)
                return RecruitmentDb.tx{db->
                    val cid=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "合成多页测试","profile" to "{}","status" to "offline","revision" to 1),actor)
                    val aid=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "synthetic-$n.png","storageKey" to key,"mimeType" to "image/png","byteSize" to 1,"sha256" to ResumeChecksums.sha256(bytes),"status" to "validated"),actor)
                    val pid=RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to cid,"assetId" to aid,"state" to "needs_review","revision" to 1,"attempts" to 1,"output" to RecruitmentDb.encode(data))+ResumeRecord.storage(data),actor)
                    val app=if(submitted){
                        val version=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to cid,"assetId" to aid,"parseId" to pid,"versionNo" to 1,"profile" to "{}","resumeText" to "原始单页","confirmed" to true)+ResumeRecord.storage(data),actor)
                        RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to cid,"jobId" to jobId,"jobVersionId" to if(jobId==jid)jvid else otherVersionId,"resumeVersionId" to version,"state" to state,"revision" to 1,"snapshot" to RecruitmentDb.encode(mapOf("assetId" to aid.toString(),"job" to mapOf("title" to "合成岗位"),"profile" to mapOf("name" to "合成多页测试"),"resumeData" to data)),"idempotencyKey" to "synthetic-$n"),actor)
                    }else 0L
                    val id=RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to cid,"jobId" to jobId,"assetId" to aid,"parseId" to pid,"applicationRecordId" to app.takeIf{it>0},"state" to if(submitted)"ready"else"awaiting_review","revision" to 1,"source" to source,"fileName" to "synthetic-$n.png","importKey" to UUID.randomUUID().toString()),actor)
                    // Legacy uploads have no imageGroupId; include them in every merge scenario.
                    RecruitmentDb.update(db,"hr_asset",aid,mapOf("uploadContext" to RecruitmentDb.encode(mapOf("offlineId" to id.toString(),"imageGroup" to true,"pageIndex" to 0,"pageCount" to 1))),actor)
                    mapOf("id" to id,"candidate" to cid,"asset" to aid,"parse" to pid,"app" to app)
                }
            }
            fun appointment(source:Map<String,Long>,state:String)=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to source.getValue("app"),"candidateId" to source.getValue("candidate"),"mode" to "human","roundNo" to 1,"startAt" to RecruitmentDb.now().plusDays(1),"endAt" to RecruitmentDb.now().plusDays(1).plusMinutes(30),"expiresAt" to RecruitmentDb.now().plusHours(6),"state" to state,"revision" to 1),actor)}
            val main=intake(state="interview_passed");val duplicate=intake(state="interview_scheduled",jobId=otherJobId,source="其他职位来源");val untouched=intake()
            val mainAppointment=appointment(main,"completed");val oldAppointment=appointment(duplicate,"completed");val futureAppointment=appointment(duplicate,"confirmed")
            val completedAi=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_ai_execution",mapOf("applicationRecordId" to duplicate.getValue("app"),"kind" to "screen","state" to "succeeded","sourceRevision" to 1,"payload" to "{}","report" to RecruitmentDb.encode(mapOf("summary" to "原始初筛记录")),"availableAt" to RecruitmentDb.now(),"idempotencyKey" to UUID.randomUUID().toString()),actor)}
            val queuedAi=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_ai_execution",mapOf("applicationRecordId" to duplicate.getValue("app"),"kind" to "recommend","state" to "pending","sourceRevision" to 1,"payload" to "{}","availableAt" to RecruitmentDb.now(),"idempotencyKey" to UUID.randomUUID().toString()),actor)}
            val initialAssets=Solon.context().getBean(AssetService::class.java)
            assertEquals(1,initialAssets.resumeFiles(main.getValue("asset")).size)
            assertTrue(initialAssets.resumeFilesAvailable(main.getValue("asset"),RecruitmentDb.db()))
            val ids=listOf(main.getValue("id"),duplicate.getValue("id"))
            fun preview()=merger.preview(mapOf("action" to "mergePreview","ids" to ids),actor)
            fun input(preview:Map<String,Any?>)=mapOf("action" to "merge","requestKey" to preview["requestKey"],"records" to preview["records"],"assetIds" to listOf(duplicate.getValue("asset").toString(),main.getValue("asset").toString()),"primaryOfflineId" to main.getValue("id").toString(),"confirmed" to true)
            assertEquals(403,assertFailsWith<ZZException>{merger.preview(mapOf("ids" to ids),foreign)}.code)
            val checked=preview();assertEquals(2,(checked["applications"] as List<*>).size)
            assertEquals(setOf(jid.toString(),otherJobId.toString()),(checked["resumes"] as List<*>).map{RecruitmentDb.jsonMap(it)["jobId"].toString()}.toSet())
            assertEquals(400,assertFailsWith<ZZException>{merger.merge(input(checked)+("primaryOfflineId" to untouched.getValue("id")),actor)}.code)
            assertEquals(400,assertFailsWith<ZZException>{merger.merge(input(checked)-"primaryOfflineId",actor)}.code)
            assertEquals(409,assertFailsWith<ZZException>{merger.merge(input(checked)+("assetIds" to listOf(main.getValue("asset"),untouched.getValue("asset"))),actor)}.code)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",main.getValue("app"),mapOf("revision" to 2),actor)}
            assertEquals(409,assertFailsWith<ZZException>{merger.merge(input(checked),actor)}.code)
            val request=input(preview());val merged=merger.merge(request,actor);val newId=JobRules.positiveId(merged["id"])
            assertEquals(newId.toString(),merger.merge(request,actor)["id"].toString())
            assertEquals(409,assertFailsWith<ZZException>{merger.merge(request+("primaryOfflineId" to duplicate.getValue("id")),actor)}.code)
            assertEquals(409,assertFailsWith<ZZException>{merger.merge(request+("assetIds" to (request["assetIds"] as List<*>).reversed()),actor)}.code)
            assertEquals(true,RecruitmentDb.row(RecruitmentDb.db(),"hr_application",duplicate.getValue("app"),"archived")["archived"])
            assertEquals(false,RecruitmentDb.row(RecruitmentDb.db(),"hr_application",main.getValue("app"),"archived")["archived"])
            assertEquals(false,RecruitmentDb.row(RecruitmentDb.db(),"hr_application",untouched.getValue("app"),"archived")["archived"])
            assertEquals("completed",RecruitmentDb.row(RecruitmentDb.db(),"hr_appointment",oldAppointment,"state")["state"])
            assertEquals("cancelled",RecruitmentDb.row(RecruitmentDb.db(),"hr_appointment",futureAppointment,"state")["state"])
            assertEquals("succeeded",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",completedAi,"state")["state"])
            assertEquals("cancelled",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",queuedAi,"state")["state"])
            val detail=offline.detail(newId,actor)
            assertEquals(main.getValue("id"),newId)
            assertEquals(jid.toString(),detail["jobId"].toString())
            assertEquals("合成验证",detail["source"])
            assertEquals(main.getValue("candidate").toString(),detail["candidateId"].toString())
            assertEquals(listOf("synthetic-2.png","synthetic-1.png"),(detail["pages"] as List<*>).map{RecruitmentDb.jsonMap(it)["fileName"]})
            val offer=RecruitmentDb.tx{db->
                val oid=RecruitmentDb.insert(db,"hr_offer",mapOf("applicationRecordId" to main.getValue("app"),"candidateId" to main.getValue("candidate"),"jobId" to jid,"ownerId" to actor.id,"ownerName" to actor.name,"state" to "draft","revision" to 1,"draftData" to "{}"),actor)
                RecruitmentDb.update(db,"hr_application",main.getValue("app"),mapOf("state" to "offer_pending","currentOfferId" to oid,"revision" to 3),actor)
                RecruitmentDb.update(db,"hr_resume_parse",JobRules.positiveId(merged["parseId"]),mapOf("state" to "needs_review","output" to RecruitmentDb.encode(data))+ResumeRecord.storage(data),actor)
                oid
            }
            val confirm=mapOf("id" to newId,"expectedRevision" to detail["revision"],"parseRevision" to RecruitmentDb.jsonMap(detail["parse"])["revision"],"expectedApplicationRevision" to 2,"name" to "合成多页测试","phone" to "19900000001","resumeData" to data,"confirmed" to true)
            assertEquals(409,assertFailsWith<ZZException>{offline.confirm(confirm,actor)}.code)
            val saved=offline.confirm(confirm+("expectedApplicationRevision" to 3),actor)
            assertEquals(main.getValue("app").toString(),saved["id"])
            assertEquals(true,offline.confirm(confirm+("expectedApplicationRevision" to 3),actor)["duplicate"])
            val app=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",main.getValue("app"),ApplicationService.APP_COLUMNS)
            assertEquals("offer_pending",app["state"]);assertEquals(offer.toString(),app["currentOfferId"].toString())
            assertEquals("completed",RecruitmentDb.row(RecruitmentDb.db(),"hr_appointment",mainAppointment,"state")["state"])
            assertEquals(3,RecruitmentDb.query("select count(*) as n from hr_application").single()["n"].toString().toInt())
            val history=recruitment.detail(main.getValue("app"),actor)["mergedApplications"] as List<*>
            assertEquals(duplicate.getValue("app").toString(),RecruitmentDb.jsonMap(history.single())["id"].toString())
            assertTrue(Solon.context().getBean(OfflineMergeApplications::class.java).history(RecruitmentDb.db(),app,foreign).isEmpty())
            // Repeated merges isolate each image generation, including historical previews.
            val firstRoot=JobRules.positiveId(RecruitmentDb.jsonMap(app["snapshot"])["assetId"])
            val extraPage=intake(false,jobId=otherJobId)
            val again=merger.preview(mapOf("ids" to listOf(newId,extraPage.getValue("id"))),actor)
            val againPages=(again["pages"] as List<*>).map{RecruitmentDb.jsonMap(it)["assetId"]}
            val againResult=merger.merge(mapOf("requestKey" to again["requestKey"],"records" to again["records"],"assetIds" to againPages,"primaryOfflineId" to main.getValue("id"),"confirmed" to true),actor)
            assertEquals(newId.toString(),againResult["id"].toString())
            assertEquals(3,(offline.detail(newId,actor)["pages"] as List<*>).size)
            val assetService=Solon.context().getBean(AssetService::class.java)
            assertEquals(2,assetService.resumeFiles(firstRoot).size)
            val secondRoot=JobRules.positiveId(offline.detail(newId,actor)["assetId"])
            assertEquals(3,assetService.resumeFiles(secondRoot).size)
            val group=RecruitmentDb.query("select sha256 from hr_asset where tenant_id=? and application_id=? and candidate_id=? and upload_context->>'imageGroupId'=? order by (upload_context->>'pageIndex')::int",RecruitmentDb.scope+listOf(main.getValue("candidate"),again["requestKey"]))
            assertTrue(ResumeChecksums.exists(RecruitmentDb.db(),group.map{it["sha256"].toString()}))
            // An accepted Offer must remain on the selected primary application.
            val accepted=intake(state="offer_accepted",jobId=otherJobId)
            val acceptedOffer=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_offer",mapOf("applicationRecordId" to accepted.getValue("app"),"candidateId" to accepted.getValue("candidate"),"jobId" to otherJobId,"ownerId" to actor.id,"ownerName" to actor.name,"state" to "accepted","revision" to 1,"draftData" to "{}"),actor)}
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",JobRules.positiveId(againResult["parseId"]),mapOf("state" to "needs_review","output" to RecruitmentDb.encode(data)),actor)}
            val finalPreview=merger.preview(mapOf("ids" to listOf(newId,accepted.getValue("id"))),actor)
            val finalInput=mapOf("requestKey" to finalPreview["requestKey"],"records" to finalPreview["records"],"assetIds" to (finalPreview["pages"] as List<*>).map{RecruitmentDb.jsonMap(it)["assetId"]},"primaryOfflineId" to main.getValue("id"),"confirmed" to true)
            assertEquals(409,assertFailsWith<ZZException>{merger.merge(finalInput,actor)}.code)
            assertEquals(false,RecruitmentDb.row(RecruitmentDb.db(),"hr_application",accepted.getValue("app"),"archived")["archived"])
            merger.merge(finalInput+("primaryOfflineId" to accepted.getValue("id")),actor)
            assertEquals("accepted",RecruitmentDb.row(RecruitmentDb.db(),"hr_offer",acceptedOffer,"state")["state"])
            assertEquals("revoked",RecruitmentDb.row(RecruitmentDb.db(),"hr_offer",offer,"state")["state"])
            val nestedHistory=recruitment.detail(accepted.getValue("app"),actor)["mergedApplications"] as List<*>
            assertEquals(setOf(main.getValue("app").toString(),duplicate.getValue("app").toString()),nestedHistory.map{RecruitmentDb.jsonMap(it)["id"].toString()}.toSet())
            // Unsubmitted sources remain supported, without manufacturing an application.
            val extra=intake(false);val other=intake(false,jobId=otherJobId,source="指定主简历来源")
            val simple=merger.preview(mapOf("ids" to listOf(extra.getValue("id"),other.getValue("id"))),actor)
            val fresh=merger.merge(mapOf("requestKey" to simple["requestKey"],"records" to simple["records"],"assetIds" to listOf(extra.getValue("asset"),other.getValue("asset")),"primaryOfflineId" to other.getValue("id"),"confirmed" to true),actor)
            val freshId=JobRules.positiveId(fresh["id"])
            val freshDetail=offline.detail(freshId,actor)
            assertEquals(other.getValue("id"),freshId)
            assertEquals(otherJobId.toString(),freshDetail["jobId"].toString())
            assertEquals("指定主简历来源",freshDetail["source"])
            assertNull(freshDetail["applicationRecordId"])
            // A primary resume without an application is allowed even when other sources have one.
            val submitted=intake()
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",JobRules.positiveId(fresh["parseId"]),mapOf("state" to "needs_review","output" to RecruitmentDb.encode(data)),actor)}
            val mixed=merger.preview(mapOf("ids" to listOf(submitted.getValue("id"),freshId)),actor)
            val mixedInput=mapOf("requestKey" to mixed["requestKey"],"records" to mixed["records"],"assetIds" to (mixed["pages"] as List<*>).map{RecruitmentDb.jsonMap(it)["assetId"]},"primaryOfflineId" to freshId,"confirmed" to true)
            val mixedResult=merger.merge(mixedInput,actor)
            assertEquals(freshId.toString(),mixedResult["id"].toString())
            assertEquals(true,RecruitmentDb.row(RecruitmentDb.db(),"hr_application",submitted.getValue("app"),"archived")["archived"])
            assertNull(offline.detail(freshId,actor)["applicationRecordId"])
            // Repeat before confirmation; deferred history must survive another merge.
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",JobRules.positiveId(mixedResult["parseId"]),mapOf("state" to "needs_review","output" to RecruitmentDb.encode(data)),actor)}
            val lastPage=intake(false)
            val deferred=merger.preview(mapOf("ids" to listOf(lastPage.getValue("id"),freshId)),actor)
            val deferredResult=merger.merge(mapOf("requestKey" to deferred["requestKey"],"records" to deferred["records"],"assetIds" to (deferred["pages"] as List<*>).map{RecruitmentDb.jsonMap(it)["assetId"]},"primaryOfflineId" to freshId,"confirmed" to true),actor)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",JobRules.positiveId(deferredResult["parseId"]),mapOf("state" to "needs_review","output" to RecruitmentDb.encode(data))+ResumeRecord.storage(data),actor)}
            val ready=offline.detail(freshId,actor)
            val newConfirm=mapOf("id" to freshId,"expectedRevision" to ready["revision"],"parseRevision" to RecruitmentDb.jsonMap(ready["parse"])["revision"],"name" to "合成多页测试","phone" to "19900000001","resumeData" to data,"confirmed" to true)
            assertEquals(409,assertFailsWith<ZZException>{offline.confirm(newConfirm+("jobId" to jid),actor)}.code)
            val created=offline.confirm(newConfirm,actor)
            val createdId=JobRules.positiveId(created["id"])
            assertEquals(otherJobId.toString(),RecruitmentDb.row(RecruitmentDb.db(),"hr_application",createdId,"job_id")["jobId"].toString())
            val deferredHistory=recruitment.detail(createdId,actor)["mergedApplications"] as List<*>
            assertEquals(submitted.getValue("app").toString(),RecruitmentDb.jsonMap(deferredHistory.single())["id"].toString())
        }} finally {
            files.forEach{Files.deleteIfExists(it)}
            try{Solon.stopBlock()}finally{redis.shutdown(0,5,java.util.concurrent.TimeUnit.SECONDS)}
        }
    }
}
