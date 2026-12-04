package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.core.processor.ConditionProcessor
import org.anyline.data.param.ConfigBuilder
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.UUID
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class OfflineResumeMaintenanceDatabaseTest {
    @Test fun `withdrawal guards interviews and reconfirms one application while ordered documents preserve history`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38119","--dubbo.protocol.port=22319","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        try{IsolatedRecruitmentFixture().use {
            val root=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            val actor=RecruitmentDb.Actor(JobRules.positiveId(root["id"]),root["name"].toString(),"employee")
            val outsider=RecruitmentDb.Actor(RecruitmentDb.id(),"合成无授权员工","employee")
            val maintenance=Solon.context().getBean(OfflineResumeMaintenance::class.java)
            val offline=Solon.context().getBean(OfflineResumeService::class.java)
            val recruitment=Solon.context().getBean(RecruitmentService::class.java)
            val applications=Solon.context().getBean(ApplicationService::class.java)
            val assets=Solon.context().getBean(AssetService::class.java)
            val jobs=Solon.context().getBean(JobRepository::class.java)
            fun job():Pair<Long,Long>{
                val saved=jobs.save(mapOf("jobCode" to "REVIEW_${UUID.randomUUID()}","title" to "撤回排序合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成验证","requirements" to "合成验证"),JobAccess.Actor(actor.id,actor.name))
                val id=JobRules.positiveId(saved["id"]);jobs.publish(id,1,JobAccess.Actor(actor.id,actor.name))
                return id to JobRules.positiveId(jobs.detail(id)["publishedVersionId"])
            }
            val (jobId,jobVersion)=job();val (otherJob,_)=job()
            val parsed=ResumeRecord.data(mapOf("baseInfo" to mapOf("name" to "合成核对姓名","phone" to "19900000001"),"skills" to listOf("原始提取")))
            val checked=parsed+("skills" to listOf("人工核对补充"))
            var serial=0
            fun intake(submitted:Boolean=true,single:Boolean=false):Map<String,Long> = RecruitmentDb.tx{db->
                val number=++serial
                val cid=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "合成核对姓名","profile" to "{}","status" to "offline","revision" to 1,"contactPhone" to "19900000001"),actor)
                val id=RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to cid,"jobId" to jobId,"source" to "合成维护验证","importKey" to UUID.randomUUID().toString(),"fileName" to "page-$number-1.png","state" to "awaiting_review","revision" to 1),actor)
                val pages=(0 until if(single)1 else 2).map{index->RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "page-$number-${index+1}.png","storageKey" to UUID.randomUUID().toString(),"mimeType" to "image/png","byteSize" to 1,"sha256" to ResumeChecksums.sha256("synthetic-$number-$index".toByteArray()),"status" to "validated","uploadContext" to RecruitmentDb.encode(mapOf("offlineId" to id.toString(),"imageGroup" to true,"pageIndex" to index,"pageCount" to if(single)1 else 2))),actor)}
                val pid=RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to cid,"assetId" to pages.first(),"state" to "needs_review","revision" to 1,"attempts" to 1,"output" to RecruitmentDb.encode(parsed))+ResumeRecord.storage(parsed),actor)
                val version=if(submitted)RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to cid,"assetId" to pages.first(),"parseId" to pid,"versionNo" to 1,"profile" to "{}","resumeText" to "HR已核对资料","confirmed" to true,"confirmationSource" to "hr_checked_offline","contactPhone" to "19900000001")+ResumeRecord.storage(checked,true),actor)else 0L
                val app=if(submitted)RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to cid,"jobId" to jobId,"jobVersionId" to jobVersion,"resumeVersionId" to version,"state" to "waiting_interview","revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("assetId" to pages.first().toString(),"offlineResumeId" to id.toString(),"job" to mapOf("title" to "合成岗位"),"profile" to mapOf("name" to "合成核对姓名"),"resumeText" to "HR已核对资料","resumeData" to checked))),actor)else 0L
                RecruitmentDb.update(db,"hr_offline_resume",id,mapOf("assetId" to pages.first(),"parseId" to pid,"applicationRecordId" to app.takeIf{it>0},"state" to if(submitted)"ready"else"awaiting_review","claimHash" to if(submitted)UUID.randomUUID().toString()else null,"claimCode" to if(submitted)"000001"else null,"expiresAt" to RecruitmentDb.now().plusDays(1)),actor)
                mapOf("id" to id,"candidate" to cid,"app" to app,"root" to pages.first(),"second" to pages.last(),"parse" to pid,"version" to version)
            }
            fun failure(code:Int,block:()->Unit){assertEquals(code,assertFailsWith<ZZException>{block()}.code)}
            fun visible(id:Long):Boolean {
                val conditions=OfflineReviewRules.applicationVisibility().map{mapOf("var" to it.var_,"values" to it.values,"compare" to it.compare)}
                val config=ConditionProcessor(RecruitmentDb.encode(mapOf("conditions" to mapOf("items" to conditions))))
                return RecruitmentDb.db().selects("select t1.id from hr_application t1 where t1.id=$id",ConfigBuilder.build(config.encode())).isNotEmpty()
            }
            fun order(source:Map<String,Long>)=maintenance.orderPreview(mapOf("offlineId" to source.getValue("id")),actor)
            fun orderInput(preview:Map<String,Any?>)=mapOf("offlineId" to preview["offlineId"],"assetId" to preview["assetId"],"expectedRevision" to preview["expectedRevision"],"expectedApplicationRevision" to preview["expectedApplicationRevision"],"assetIds" to (preview["pages"] as List<*>).map{RecruitmentDb.jsonMap(it)["assetId"]}.reversed())
            fun withdrawal(source:Map<String,Long>):Map<String,Any?> {
                val current=offline.detail(source.getValue("id"),actor)
                return mapOf("id" to source.getValue("id"),"expectedRevision" to current["revision"],"expectedApplicationRevision" to current["applicationRevision"],"confirmed" to true)
            }
            fun appointment(source:Map<String,Long>,state:String)=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to source.getValue("app"),"candidateId" to source.getValue("candidate"),"mode" to "human","roundNo" to 1,"startAt" to RecruitmentDb.now().plusDays(1),"endAt" to RecruitmentDb.now().plusDays(1).plusMinutes(30),"expiresAt" to RecruitmentDb.now().plusHours(6),"state" to state,"revision" to 1),actor)}

            // No physical files are created: a metadata-only order change must work without local image bytes.
            val source=intake();val foreign=intake(false)
            assertNull(offline.detail(intake(single=true).getValue("id"),actor)["pageOrder"])
            val before=order(source);val input=orderInput(before)
            assertNotNull(recruitment.detail(source.getValue("app"),actor)["pageOrder"])
            failure(403){maintenance.reorder(input,outsider)}
            failure(409){maintenance.reorder(input+("assetIds" to listOf(source.getValue("root"),foreign.getValue("root"))),actor)}
            failure(409){maintenance.reorder(input+("assetIds" to listOf(source.getValue("root"))),actor)}
            failure(409){maintenance.reorder(input+("assetIds" to listOf(source.getValue("root"),source.getValue("root"))),actor)}
            failure(409){maintenance.reorder(input+("expectedRevision" to 100),actor)}
            val reordered=maintenance.reorder(input,actor)
            val newRoot=JobRules.positiveId(reordered["assetId"])
            assertNotEquals(source.getValue("root"),newRoot)
            assertEquals(listOf(source.getValue("root").toString(),source.getValue("second").toString()),assets.resumeFiles(source.getValue("root")).map{it["assetId"].toString()})
            assertEquals(listOf("page-1-2.png","page-1-1.png"),assets.resumeFiles(newRoot).map{it["fileName"]})
            val app=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",source.getValue("app"),ApplicationService.APP_COLUMNS)
            assertEquals("waiting_interview",app["state"]);assertEquals("1",app["revision"].toString())
            assertNotEquals(source.getValue("version").toString(),app["resumeVersionId"].toString())
            val priorVersion=RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_version",source.getValue("version"),"asset_id,resume_text")
            assertEquals(source.getValue("root").toString(),priorVersion["assetId"].toString());assertEquals("HR已核对资料",priorVersion["resumeText"])
            val after=offline.detail(source.getValue("id"),actor)
            assertEquals(checked,after["resumeData"])
            assertEquals(newRoot.toString(),RecruitmentDb.jsonMap(after["parse"])["assetId"].toString())
            assertEquals(true,maintenance.reorder(orderInput(order(source))+("assetIds" to assets.resumeFiles(newRoot).map{it["assetId"]}),actor)["unchanged"])
            failure(409){maintenance.reorder(input,actor)}

            // Submitted and unsubmitted detail sorting both keep their existing structured data.
            val raw=intake(false);val rawOrder=maintenance.reorder(orderInput(order(raw)),actor)
            assertNull(offline.detail(raw.getValue("id"),actor)["applicationRecordId"])
            assertEquals(2,assets.resumeFiles(JobRules.positiveId(rawOrder["assetId"])).size)
            val pending=intake(false)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",pending.getValue("parse"),mapOf("state" to "running"),actor)}
            failure(409){maintenance.reorder(orderInput(order(pending)),actor)}

            // Withdraw stops unfinished AI, invalidates codes, and reconfirmation reuses the same application.
            val pendingAi=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_ai_execution",mapOf("applicationRecordId" to source.getValue("app"),"kind" to "recommend","state" to "pending","sourceRevision" to 1,"payload" to "{}","availableAt" to RecruitmentDb.now(),"idempotencyKey" to UUID.randomUUID().toString()),actor)}
            val completedAi=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_ai_execution",mapOf("applicationRecordId" to source.getValue("app"),"kind" to "screen","state" to "succeeded","sourceRevision" to 1,"payload" to "{}","report" to "{}","availableAt" to RecruitmentDb.now(),"idempotencyKey" to UUID.randomUUID().toString()),actor)}
            assertTrue("withdraw" in (offline.detail(source.getValue("id"),actor)["actions"] as List<*>))
            val withdraw=withdrawal(source)
            failure(403){maintenance.withdraw(withdraw,outsider)}
            failure(400){maintenance.withdraw(withdraw-"confirmed",actor)}
            failure(409){maintenance.withdraw(withdraw+("expectedApplicationRevision" to 50),actor)}
            maintenance.withdraw(withdraw,actor)
            failure(409){maintenance.withdraw(withdraw,actor)}
            val withdrawn=offline.detail(source.getValue("id"),actor)
            assertEquals("awaiting_review",withdrawn["state"]);assertEquals(true,withdrawn["withdrawnForReview"])
            assertTrue("delete" in withdrawn["actions"] as List<*>)
            assertEquals(true,withdrawn["applicationArchived"])
            assertFalse(visible(source.getValue("app")))
            assertTrue(applications.candidateList(RecruitmentDb.Actor(source.getValue("candidate"),"合成候选人","candidate")).isEmpty())
            failure(404){recruitment.detail(source.getValue("app"),actor)}
            // Older withdrawals had no archive flag; the current list also hides those records.
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",source.getValue("app"),mapOf("archived" to false),actor)}
            assertFalse(visible(source.getValue("app")))
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",source.getValue("app"),mapOf("archived" to true),actor)}
            assertEquals(checked,withdrawn["resumeData"])
            assertEquals("resume_manual",RecruitmentDb.row(RecruitmentDb.db(),"hr_application",source.getValue("app"),"state")["state"])
            assertNull(RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",source.getValue("id"),"claim_hash")["claimHash"])
            assertEquals("cancelled",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",pendingAi,"state")["state"])
            assertEquals("succeeded",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",completedAi,"state")["state"])
            val count=RecruitmentDb.query("select count(*) as n from hr_application").single()["n"]
            val reconfirm=mapOf("id" to source.getValue("id"),"expectedRevision" to withdrawn["revision"],"expectedApplicationRevision" to RecruitmentDb.jsonMap(withdrawn["reviewApplication"])["revision"],"parseRevision" to RecruitmentDb.jsonMap(withdrawn["parse"])["revision"],"name" to "合成核对姓名","phone" to "19900000001","resumeData" to checked,"jobId" to otherJob,"source" to "重新核对来源","confirmed" to true)
            val saved=offline.confirm(reconfirm,actor)
            assertEquals(source.getValue("app").toString(),saved["id"])
            assertEquals(count,RecruitmentDb.query("select count(*) as n from hr_application").single()["n"])
            val confirmed=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",source.getValue("app"),ApplicationService.APP_COLUMNS)
            assertEquals("screening_pending",confirmed["state"]);assertEquals(otherJob.toString(),confirmed["jobId"].toString())
            assertEquals(false,confirmed["archived"]);assertTrue(visible(source.getValue("app")))
            assertEquals(newRoot.toString(),RecruitmentDb.jsonMap(confirmed["snapshot"])["assetId"].toString())
            assertEquals(true,offline.confirm(reconfirm,actor)["duplicate"])

            // Deletion is restricted to withdrawn records, is revision guarded, and clears exclusive content while retaining audit/history tombstones.
            val deleting=intake()
            failure(409){offline.delete(mapOf("id" to deleting.getValue("id"),"expectedRevision" to 1),actor)}
            maintenance.withdraw(withdrawal(deleting),actor)
            val toDelete=offline.detail(deleting.getValue("id"),actor)
            val deletion=mapOf("id" to deleting.getValue("id"),"expectedRevision" to toDelete["revision"],"expectedApplicationRevision" to toDelete["applicationRevision"])
            failure(403){offline.delete(deletion,outsider)}
            failure(409){offline.delete(deletion+("expectedRevision" to 99),actor)}
            failure(409){offline.delete(deletion+("expectedApplicationRevision" to 99),actor)}
            failure(400){offline.delete(deletion-"expectedApplicationRevision",actor)}
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",deleting.getValue("parse"),mapOf("state" to "running"),actor)}
            failure(409){offline.delete(deletion,actor)}
            assertEquals(false,RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",deleting.getValue("id"),"archived")["archived"])
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",deleting.getValue("parse"),mapOf("state" to "needs_review"),actor)}
            assertEquals(true,offline.delete(deletion,actor)["ok"])
            val deletedApp=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",deleting.getValue("app"),"archived,state")
            assertEquals(true,deletedApp["archived"]);assertEquals("closed",deletedApp["state"])
            assertEquals(true,RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",deleting.getValue("id"),"archived")["archived"])
            assertEquals("deleted",RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",deleting.getValue("root"),"status")["status"])
            assertEquals("",RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_version",deleting.getValue("version"),"resume_text")["resumeText"])
            assertEquals("{}",RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_parse",deleting.getValue("parse"),"output::text as output")["output"])
            assertEquals(1,RecruitmentDb.query("select count(*) as n from hr_application_event where application_record_id=? and event_type='offline_deleted'",listOf(deleting.getValue("app"))).single()["n"].toString().toInt())
            failure(404){offline.detail(deleting.getValue("id"),actor)}
            failure(404){offline.delete(deletion,actor)}
            val deleteRace=intake();maintenance.withdraw(withdrawal(deleteRace),actor)
            val raceReview=offline.detail(deleteRace.getValue("id"),actor)
            val raceInput=mapOf("id" to deleteRace.getValue("id"),"expectedRevision" to raceReview["revision"],"expectedApplicationRevision" to raceReview["applicationRevision"])
            appointment(deleteRace,"confirmed")
            failure(409){offline.delete(raceInput,actor)}
            assertFalse("delete" in offline.detail(deleteRace.getValue("id"),actor)["actions"] as List<*>)
            val noApplication=intake(false)
            assertEquals(true,offline.delete(mapOf("id" to noApplication.getValue("id"),"expectedRevision" to 1),actor)["ok"])

            val reviewSort=intake();maintenance.withdraw(withdrawal(reviewSort),actor)
            maintenance.reorder(orderInput(order(reviewSort)),actor)
            assertEquals(checked,offline.detail(reviewSort.getValue("id"),actor)["resumeData"])
            val reviewParse=JobRules.positiveId(RecruitmentDb.jsonMap(offline.detail(reviewSort.getValue("id"),actor)["parse"])["id"])
            val extracted=parsed+("skills" to listOf("重新解析的新结果"))
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",reviewParse,mapOf("revision" to 2,"output" to RecruitmentDb.encode(extracted))+ResumeRecord.storage(extracted),actor)}
            val parsedAgain=offline.detail(reviewSort.getValue("id"),actor)
            assertNull(parsedAgain["resumeData"])
            assertEquals(extracted,RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(parsedAgain["parse"])["result"])["resumeData"])

            // A concurrent newly arranged interview must defeat a previously visible withdrawal action.
            for(state in listOf("proposed","confirmed","completed")){
                val scheduled=intake();val stale=withdrawal(scheduled);appointment(scheduled,state)
                assertFalse("withdraw" in (offline.detail(scheduled.getValue("id"),actor)["actions"] as List<*>))
                failure(409){maintenance.withdraw(stale,actor)}
            }
            val proposed=intake()
            RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_schedule_proposal",mapOf("applicationRecordId" to proposed.getValue("app"),"mode" to "digital","roundNo" to 1,"sourceRevision" to 1,"interviewerRevision" to 1,"durationMinutes" to 30,"rangeStart" to RecruitmentDb.now().plusDays(1),"rangeEnd" to RecruitmentDb.now().plusDays(2),"expiresAt" to RecruitmentDb.now().plusHours(6),"state" to "awaiting_candidate","revision" to 1),actor)}
            failure(409){maintenance.withdraw(withdrawal(proposed),actor)}
            val old=intake();appointment(old,"cancelled");maintenance.withdraw(withdrawal(old),actor)
            val legacy=intake()
            RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_interview",mapOf("applicationRecordId" to legacy.getValue("app"),"candidateId" to legacy.getValue("candidate"),"roundNo" to 1,"state" to "completed","revision" to 1),actor)}
            failure(409){maintenance.withdraw(withdrawal(legacy),actor)}
            val accepted=intake()
            RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_offer",mapOf("applicationRecordId" to accepted.getValue("app"),"candidateId" to accepted.getValue("candidate"),"jobId" to jobId,"ownerId" to actor.id,"ownerName" to actor.name,"state" to "accepted","revision" to 1,"draftData" to "{}"),actor)}
            failure(409){maintenance.withdraw(withdrawal(accepted),actor)}

            // A claimed intake retains its original internal candidate key, while files belong to the claimant.
            val claimed=intake()
            val claimant=RecruitmentDb.tx{db->
                val cid=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "合成本人账号","profile" to "{}","phone" to "19900000002","status" to "active","revision" to 1),actor)
                for(table in listOf("hr_asset","hr_resume_parse","hr_resume_version"))RecruitmentDb.updateWhere(db,table,mapOf("candidateId" to cid),"candidate_id=?",listOf(claimed.getValue("candidate")),actor)
                RecruitmentDb.update(db,"hr_application",claimed.getValue("app"),mapOf("candidateId" to cid),actor)
                RecruitmentDb.update(db,"hr_offline_resume",claimed.getValue("id"),mapOf("state" to "claimed","claimedBy" to cid),actor)
                cid
            }
            assertNotNull(offline.detail(claimed.getValue("id"),actor)["pageOrder"])
            maintenance.reorder(orderInput(order(claimed)),actor)
            OfferApprovalTestStaff().use{staff->
                val recruiter=staff.employee(com.zz.platform.sd.hr.security.HrAccess.RECRUITER,job=jobId)
                val otherRecruiter=staff.employee(com.zz.platform.sd.hr.security.HrAccess.RECRUITER,job=otherJob)
                val secondPage=JobRules.positiveId(RecruitmentDb.jsonMap((order(claimed)["pages"] as List<*>).last())["assetId"])
                com.zz.platform.sd.hr.security.HrAccess.asset(recruiter,secondPage)
                failure(403){com.zz.platform.sd.hr.security.HrAccess.asset(otherRecruiter,secondPage)}
            }
            maintenance.withdraw(withdrawal(claimed),actor)
            val claimedReview=offline.detail(claimed.getValue("id"),actor)
            val claimedSave=offline.confirm(mapOf("id" to claimed.getValue("id"),"expectedRevision" to claimedReview["revision"],"expectedApplicationRevision" to RecruitmentDb.jsonMap(claimedReview["reviewApplication"])["revision"],"parseRevision" to RecruitmentDb.jsonMap(claimedReview["parse"])["revision"],"name" to "合成本人账号","phone" to "19900000001","resumeData" to checked,"confirmed" to true),actor)
            assertEquals(claimed.getValue("app").toString(),claimedSave["id"])
            assertEquals("claimed",offline.detail(claimed.getValue("id"),actor)["state"])
            assertEquals(claimant.toString(),RecruitmentDb.row(RecruitmentDb.db(),"hr_application",claimed.getValue("app"),"candidate_id")["candidateId"].toString())
            assertEquals("19900000002",RecruitmentDb.row(RecruitmentDb.db(),"hr_candidate",claimant,"phone")["phone"])
            assertEquals(claimed.getValue("candidate").toString(),RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",claimed.getValue("id"),"candidate_id")["candidateId"].toString())
            maintenance.withdraw(withdrawal(claimed),actor)
            val claimedDelete=offline.detail(claimed.getValue("id"),actor)
            offline.delete(mapOf("id" to claimed.getValue("id"),"expectedRevision" to claimedDelete["revision"],"expectedApplicationRevision" to claimedDelete["applicationRevision"]),actor)
            assertEquals("19900000002",RecruitmentDb.row(RecruitmentDb.db(),"hr_candidate",claimant,"phone")["phone"])

            // Pending merged documents may be reordered without prematurely replacing the confirmed application resume.
            val merged=intake()
            val originalApp=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",merged.getValue("app"),ApplicationService.APP_COLUMNS)
            val pendingRoot=JobRules.positiveId(maintenance.reorder(orderInput(order(merged)),actor)["assetId"])
            RecruitmentDb.tx{db->
                RecruitmentDb.update(db,"hr_application",merged.getValue("app"),mapOf("snapshot" to originalApp["snapshot"],"resumeVersionId" to merged.getValue("version")),actor)
                RecruitmentDb.update(db,"hr_offline_resume",merged.getValue("id"),mapOf("state" to "awaiting_review"),actor)
                for(page in assets.resumeFiles(pendingRoot)){
                    val id=JobRules.positiveId(page["assetId"])
                    val context=RecruitmentDb.jsonMap(RecruitmentDb.row(db,"hr_asset",id,"upload_context::text as upload_context")["uploadContext"])
                    RecruitmentDb.update(db,"hr_asset",id,mapOf("uploadContext" to RecruitmentDb.encode(context+mapOf("mergedPrimaryApplicationId" to merged.getValue("app").toString(),"mergeRequestKey" to "merge:synthetic-pending","mergedSourceIds" to listOf(merged.getValue("id").toString())))),actor)
                }
            }
            val pendingOrder=maintenance.reorder(orderInput(order(merged)),actor)
            assertEquals(merged.getValue("root").toString(),RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(),"hr_application",merged.getValue("app"),"snapshot::text as snapshot")["snapshot"])["assetId"].toString())
            val mergedReview=offline.detail(merged.getValue("id"),actor)
            offline.confirm(mapOf("id" to merged.getValue("id"),"expectedRevision" to mergedReview["revision"],"expectedApplicationRevision" to RecruitmentDb.jsonMap(mergedReview["reviewApplication"])["revision"],"parseRevision" to RecruitmentDb.jsonMap(mergedReview["parse"])["revision"],"name" to "合成核对姓名","phone" to "19900000001","resumeData" to checked,"confirmed" to true),actor)
            assertEquals(pendingOrder["assetId"].toString(),RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(),"hr_application",merged.getValue("app"),"snapshot::text as snapshot")["snapshot"])["assetId"].toString())
        }}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,java.util.concurrent.TimeUnit.SECONDS)}}
    }
}
