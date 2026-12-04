package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.apache.pdfbox.Loader
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class OfflineResumeSplitDatabaseTest {
    @Test fun `split images and PDF into independent intakes preserve history fence stale work and replay one result`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38129","--dubbo.protocol.port=22329","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        try{IsolatedRecruitmentFixture().use {
            val root=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            val actor=RecruitmentDb.Actor(JobRules.positiveId(root["id"]),root["name"].toString(),"employee")
            val outsider=RecruitmentDb.Actor(RecruitmentDb.id(),"合成无权限员工","employee")
            val splitter=Solon.context().getBean(OfflineResumeSplit::class.java);val offline=Solon.context().getBean(OfflineResumeService::class.java);val assets=Solon.context().getBean(AssetService::class.java)
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val saved=jobs.save(mapOf("jobCode" to "SPLIT_${UUID.randomUUID()}","title" to "简历拆分合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成验证","requirements" to "合成验证"),JobAccess.Actor(actor.id,actor.name))
            val jobId=JobRules.positiveId(saved["id"]);jobs.publish(jobId,1,JobAccess.Actor(actor.id,actor.name));val jobVersion=JobRules.positiveId(jobs.detail(jobId)["publishedVersionId"])
            val generated=mutableSetOf<String>()
            var serial=0
            fun intake(submitted:Boolean=false,pdf:Boolean=false):Map<String,Long> = RecruitmentDb.tx{db->
                val n=++serial;val cid=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "原混合姓名","profile" to "{}","contactPhone" to "19900000001","status" to "offline","revision" to 1),actor)
                val id=RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to cid,"jobId" to jobId,"source" to "拆分合成验证","importKey" to UUID.randomUUID().toString(),"fileName" to if(pdf)"mixed-$n.pdf"else"page-$n-1.png","state" to "awaiting_review","revision" to 1),actor)
                val pages=if(pdf){
                    val bytes=PDDocument().use{doc->doc.documentId=0L;repeat(3){doc.addPage(PDPage())};ByteArrayOutputStream().use{doc.save(it);it.toByteArray()}}
                    val key=assets.storeResumeFragment(bytes);generated+=key
                    listOf(RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "mixed-$n.pdf","storageKey" to key,"mimeType" to "application/pdf","byteSize" to bytes.size,"sha256" to ResumeChecksums.sha256(bytes),"status" to "validated","uploadContext" to RecruitmentDb.encode(mapOf("offlineId" to id.toString()))),actor))
                }else (0..2).map{index->RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "page-$n-${index+1}.png","storageKey" to UUID.randomUUID().toString(),"mimeType" to "image/png","byteSize" to 1,"sha256" to ResumeChecksums.sha256("split-$n-$index".toByteArray()),"status" to "validated","uploadContext" to RecruitmentDb.encode(mapOf("offlineId" to id.toString(),"imageGroup" to true,"pageIndex" to index,"pageCount" to 3))),actor)}
                val parse=RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to cid,"assetId" to pages.first(),"state" to "needs_review","revision" to 1,"attempts" to 1,"output" to RecruitmentDb.encode(mapOf("baseInfo" to mapOf("name" to "混合解析姓名","phone" to "19900000001")))),actor)
                val version=if(submitted)RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to cid,"assetId" to pages.first(),"parseId" to parse,"versionNo" to 1,"profile" to "{}","resumeText" to "混合简历文字","confirmed" to true,"confirmationSource" to "hr_checked_offline"),actor)else 0L
                val app=if(submitted)RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to cid,"jobId" to jobId,"jobVersionId" to jobVersion,"resumeVersionId" to version,"state" to "waiting_interview","revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("offlineResumeId" to id.toString(),"assetId" to pages.first().toString(),"profile" to mapOf("name" to "混合姓名"),"resumeText" to "混合简历文字"))),actor)else 0L
                RecruitmentDb.update(db,"hr_offline_resume",id,mapOf("assetId" to pages.first(),"parseId" to parse,"applicationRecordId" to app.takeIf{it>0},"state" to if(submitted)"ready"else"awaiting_review","claimHash" to UUID.randomUUID().toString(),"claimCode" to "000001","expiresAt" to RecruitmentDb.now().plusHours(1)),actor)
                mapOf("id" to id,"candidate" to cid,"root" to pages.first(),"second" to pages[1.coerceAtMost(pages.lastIndex)],"last" to pages.last(),"parse" to parse,"app" to app,"version" to version)
            }
            fun preview(source:Map<String,Long>)=splitter.preview(mapOf("offlineId" to source.getValue("id")),actor)
            fun command(preview:Map<String,Any?>):Map<String,Any?> {
                val keys=(preview["pages"] as List<*>).map{RecruitmentDb.jsonMap(it)["key"]}
                return preview.filterKeys{it in setOf("offlineId","assetId","expectedRevision","expectedApplicationRevision","parseId","parseRevision","requestKey")}+mapOf("groups" to listOf(listOf(keys[2],keys[0]),listOf(keys[1])),"confirmed" to true)
            }
            fun fail(code:Int,block:()->Unit){assertEquals(code,assertFailsWith<ZZException>{block()}.code)}
            try{
                val source=intake(true)
                // Merged image pages may originate in different emails; split must retain each page's own source.
                RecruitmentDb.tx{db->for(key in listOf("root","second","last")){
                    val assetId=source.getValue(key)
                    val asset=RecruitmentDb.row(db,"hr_asset",assetId,"upload_context::text as upload_context")
                    RecruitmentDb.update(db,"hr_asset",assetId,mapOf("uploadContext" to RecruitmentDb.encode(RecruitmentDb.jsonMap(asset["uploadContext"])+("mailCapture" to mapOf("mailMessageId" to assetId.toString())))),actor)
                }}
                val input=command(preview(source))
                assertNotNull(offline.detail(source.getValue("id"),actor)["resumeSplit"])
                fail(403){splitter.preview(mapOf("offlineId" to source.getValue("id")),outsider)}
                fail(403){splitter.split(input,outsider)}
                fail(400){splitter.split(input-"confirmed",actor)}
                fail(409){splitter.split(input+("expectedRevision" to 99),actor)}
                fail(409){splitter.split(input+("expectedApplicationRevision" to 99),actor)}
                fail(409){splitter.split(input+("parseRevision" to 99),actor)}
                fail(409){splitter.split(input+("groups" to listOf(listOf(source.getValue("root")),listOf("123456"))),actor)}
                val pendingAi=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_ai_execution",mapOf("applicationRecordId" to source.getValue("app"),"kind" to "screen","state" to "pending","sourceRevision" to 1,"payload" to "{}","availableAt" to RecruitmentDb.now(),"idempotencyKey" to UUID.randomUUID().toString()),actor)}
                val result=splitter.split(input,actor);val ids=(result["ids"] as List<*>).map{JobRules.positiveId(it)}
                assertEquals(2,ids.size);assertEquals(source.getValue("id"),ids.first());assertEquals(result,splitter.split(input,actor))
                fail(409){splitter.split(input+("groups" to (input["groups"] as List<*>).reversed()),actor)}
                val first=offline.detail(ids[0],actor);val second=offline.detail(ids[1],actor)
                assertEquals("awaiting_review",first["state"]);assertEquals("待核对线下简历",first["name"]);assertNull(first["phone"]);assertNull(first["resumeData"])
                assertEquals("needs_manual",RecruitmentDb.jsonMap(first["parse"])["state"]);assertEquals("needs_manual",RecruitmentDb.jsonMap(second["parse"])["state"])
                assertNotEquals(first["candidateId"],second["candidateId"]);assertNull(second["applicationRecordId"]);assertEquals(first["jobId"],second["jobId"]);assertEquals(first["source"],second["source"])
                assertEquals(listOf("page-1-3.png","page-1-1.png"),assets.resumeFiles(JobRules.positiveId(first["assetId"])).map{it["fileName"]})
                assertEquals(3,assets.resumeFiles(source.getValue("root")).size)
                fun mailSources(assetId:Long)=assets.resumeFiles(assetId).map{page->val asset=RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(page["assetId"]),"upload_context::text as upload_context");RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(asset["uploadContext"])["mailCapture"])["mailMessageId"]}
                assertEquals(listOf(source.getValue("last").toString(),source.getValue("root").toString()),mailSources(JobRules.positiveId(first["assetId"])))
                assertEquals(listOf(source.getValue("second").toString()),mailSources(JobRules.positiveId(second["assetId"])))
                val app=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",source.getValue("app"),ApplicationService.APP_COLUMNS)
                assertEquals("resume_manual",app["state"]);assertEquals("",RecruitmentDb.jsonMap(app["snapshot"])["resumeText"])
                assertEquals("cancelled",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",pendingAi,"state")["state"])
                assertNull(RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",ids.first(),"claim_code")["claimCode"])
                assertEquals("混合简历文字",RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_version",source.getValue("version"),"resume_text")["resumeText"])
                val reconfirm=offline.confirm(mapOf("id" to ids.first(),"expectedRevision" to first["revision"],"expectedApplicationRevision" to app["revision"],"parseRevision" to RecruitmentDb.jsonMap(first["parse"])["revision"],"name" to "拆分后独立姓名","phone" to "19900000002","resumeData" to mapOf("baseInfo" to mapOf("name" to "拆分后独立姓名","phone" to "19900000002")),"confirmed" to true),actor)
                assertEquals(source.getValue("app").toString(),reconfirm["id"])
                assertEquals("screening_pending",RecruitmentDb.row(RecruitmentDb.db(),"hr_application",source.getValue("app"),"state")["state"])

                val busy=intake();val stale=command(preview(busy))
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",busy.getValue("parse"),mapOf("state" to "running"),actor)}
                fail(409){splitter.split(stale,actor)}
                val arranged=intake(true);val old=command(preview(arranged))
                RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_interview",mapOf("applicationRecordId" to arranged.getValue("app"),"candidateId" to arranged.getValue("candidate"),"roundNo" to 1,"state" to "completed","revision" to 1),actor)}
                fail(409){splitter.split(old,actor)}

                val pdf=intake(pdf=true);val pdfInput=command(preview(pdf));val pdfResult=splitter.split(pdfInput,actor)
                val pdfIds=(pdfResult["ids"] as List<*>).map{JobRules.positiveId(it)}
                for((index,id) in pdfIds.withIndex()){
                    val detail=offline.detail(id,actor);val cid=JobRules.positiveId(detail["candidateId"])
                    val bytes=assets.resumeBytes(JobRules.positiveId(detail["assetId"]),RecruitmentDb.Actor(cid,"","candidate")).second
                    Loader.loadPDF(bytes).use{assertEquals(if(index==0)2 else 1,it.numberOfPages)}
                }
                assertEquals(3,OfflineSplitRules.pdfPageCount(assets.resumeBytes(pdf.getValue("root"),RecruitmentDb.Actor(pdf.getValue("candidate"),"","candidate")).second))
                assertEquals(pdfResult,splitter.split(pdfInput,actor))
                // Duplicate checks do not write PDF fragments or mutate any intake until choices are confirmed.
                val duplicate=intake(pdf=true);val duplicateInput=command(preview(duplicate))
                val base=Path.of(".local/private-assets");fun disk()=Files.list(base).use{paths->paths.map{it.fileName.toString()}.toList().toSet()}
                val before=disk();val count=RecruitmentDb.query("select count(*) as n from hr_offline_resume").single()["n"]
                val pdfConflicts=splitter.split(duplicateInput,actor)
                assertEquals(true,pdfConflicts["needsResolution"])
                assertEquals(listOf(1,2),(pdfConflicts["conflicts"] as List<*>).map{RecruitmentDb.jsonMap(it)["group"]})
                assertEquals(before,disk());assertEquals(count,RecruitmentDb.query("select count(*) as n from hr_offline_resume").single()["n"])
                assertEquals(1,offline.detail(duplicate.getValue("id"),actor)["revision"])
                fun choices(conflicts:Map<String,Any?>):List<Map<String,Any?>> = (conflicts["conflicts"] as List<*>).map{raw->
                    val conflict=RecruitmentDb.jsonMap(raw);val group=conflict["group"]
                    if(group==1)mapOf("group" to 1,"keepOriginal" to true) else {
                        val match=RecruitmentDb.jsonMap((conflict["matches"] as List<*>).first())
                        mapOf("group" to group,"offlineId" to match["offlineId"],"assetId" to match["assetId"],"expectedRevision" to match["expectedRevision"])
                    }
                }
                val pdfResolved=duplicateInput+("duplicateChoices" to choices(pdfConflicts))
                val pdfReused=offline.detail(pdfIds[1],actor)
                val reusedPdf=splitter.split(pdfResolved,actor)
                assertEquals(listOf(duplicate.getValue("id").toString(),pdfIds[1].toString()),reusedPdf["ids"])
                assertEquals(listOf(pdfIds[1].toString()),reusedPdf["reusedIds"])
                assertEquals(0,reusedPdf["createdCount"])
                assertEquals(before.size+1,disk().size,"Only the retained first group needs a PDF file")
                assertEquals(pdfReused,offline.detail(pdfIds[1],actor),"Reused PDF intake must be untouched")
                assertEquals(reusedPdf,splitter.split(pdfResolved,actor))
                assertEquals(before.size+1,disk().size,"Replaying must not create another file")
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_offline_resume",pdfIds[1],mapOf("archived" to true,"state" to "closed"),actor)}
                assertEquals(reusedPdf,splitter.split(pdfResolved,actor),"Committed results replay even if the reused record is later archived")

                // Reproduce a mixed image intake whose two groups already have independently confirmed intakes.
                val mixed=intake(true);val mixedInput=command(preview(mixed))
                fun existingGroup(pageIds:List<Long>):Map<String,Long> {
                    val existing=intake(true);val group=UUID.randomUUID().toString()
                    RecruitmentDb.tx{db->
                        pageIds.forEachIndexed{index,pageId->
                            val page=RecruitmentDb.row(db,"hr_asset",pageId,"sha256,storage_key")
                            val target=if(index==0)existing.getValue("root")else existing.getValue("second")
                            RecruitmentDb.update(db,"hr_asset",target,mapOf("sha256" to page["sha256"],"storageKey" to page["storageKey"],"uploadContext" to RecruitmentDb.encode(mapOf("offlineId" to existing.getValue("id").toString(),"imageGroup" to true,"imageGroupId" to group,"pageIndex" to index,"pageCount" to pageIds.size))),actor)
                        }
                    }
                    return existing
                }
                val existingFirst=existingGroup(listOf(mixed.getValue("last"),mixed.getValue("root")))
                val existingSecond=existingGroup(listOf(mixed.getValue("second")))
                fun app(source:Map<String,Long>)=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",source.getValue("app"),ApplicationService.APP_COLUMNS)
                val firstBefore=offline.detail(existingFirst.getValue("id"),actor);val secondBefore=offline.detail(existingSecond.getValue("id"),actor)
                val firstApp=app(existingFirst);val secondApp=app(existingSecond)
                val original=offline.detail(mixed.getValue("id"),actor);val originalApp=app(mixed)
                val imageCount=RecruitmentDb.query("select count(*) as n from hr_offline_resume").single()["n"]
                val imageConflicts=splitter.split(mixedInput,actor)
                assertEquals(true,imageConflicts["needsResolution"])
                assertEquals(original,offline.detail(mixed.getValue("id"),actor));assertEquals(originalApp,app(mixed))
                val decisions=choices(imageConflicts)
                val selected=decisions.last()
                fail(409){splitter.split(mixedInput+("duplicateChoices" to listOf(decisions.first(),selected+("expectedRevision" to 99))),actor)}
                fail(409){splitter.split(mixedInput+("duplicateChoices" to listOf(decisions.first(),selected+mapOf("offlineId" to existingFirst.getValue("id"),"assetId" to existingFirst.getValue("root")))),actor)}
                fail(400){splitter.split(mixedInput+("duplicateChoices" to listOf(mapOf("group" to 1,"offlineId" to existingFirst.getValue("id")))),actor)}
                val imageResolved=mixedInput+("duplicateChoices" to decisions)
                val imageResult=splitter.split(imageResolved,actor)
                assertEquals(listOf(mixed.getValue("id").toString(),existingSecond.getValue("id").toString()),imageResult["ids"])
                assertEquals(imageCount,RecruitmentDb.query("select count(*) as n from hr_offline_resume").single()["n"])
                assertEquals(firstBefore,offline.detail(existingFirst.getValue("id"),actor));assertEquals(firstApp,app(existingFirst))
                assertEquals(secondBefore,offline.detail(existingSecond.getValue("id"),actor));assertEquals(secondApp,app(existingSecond))
                assertEquals("resume_manual",app(mixed)["state"])
                assertEquals(imageResult,splitter.split(imageResolved,actor))
                fail(409){splitter.split(imageResolved+("duplicateChoices" to emptyList<Any>()),actor)}
                assertFalse(ResumeChecksums.exists(RecruitmentDb.db(),listOf(RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",existingSecond.getValue("root"),"sha256")["sha256"].toString()),existingSecond.getValue("id")),"A current intake must not conflict with itself")
                val fresh=intake();val archived=existingGroup(listOf(fresh.getValue("second")))
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_offline_resume",archived.getValue("id"),mapOf("archived" to true,"state" to "closed"),actor)}
                val archivedResult=splitter.split(command(preview(fresh)),actor)
                assertEquals(2,archivedResult["count"]);assertEquals(emptyList<String>(),archivedResult["reusedIds"])
                assertEquals(1,archivedResult["createdCount"],"Archived history must not block a new independent group")


            }finally{
                val keys=RecruitmentDb.query("select storage_key from hr_asset").map{it["storageKey"].toString()}.toSet()+generated
                keys.forEach{assets.discardResumeFragment(it)}
                assertTrue(keys.none{assets.localFileAvailable(it)})
            }
        }}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,java.util.concurrent.TimeUnit.SECONDS)}}
    }
}
