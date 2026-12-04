package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.offer.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.noear.solon.Solon
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Callable
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class OfferDatabaseTest {
    @Test fun `offers preserve issued terms restrict identity and transition atomically across reissue expiry and cancellation`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--hr.wechat.message.enabled=false","--solon.env=test","--hr.offer.documents.soffice="+(System.getProperty("hr.document.soffice")?:"soffice")))
        val rootRow=getSysDb().selects("select id,name from zz_user where code=?",configs{params("root")}).getRow(0)
        val root=RecruitmentDb.Actor(rootRow.getLong("id"),rootRow["name"].toString(),"employee")
        val jobs=Solon.context().getBean(JobRepository::class.java);val apps=Solon.context().getBean(ApplicationService::class.java);val offers=Solon.context().getBean(OfferService::class.java);val management=Solon.context().getBean(RecruitmentService::class.java)
        val isolated=IsolatedRecruitmentFixture();val staff=OfferApprovalTestStaff()
        val created=mutableListOf<Long>();val candidates=mutableListOf<Long>();var jid:Long?=null;var templateId:Long?=null
        try {
            val recruiter=staff.employee(com.zz.platform.sd.hr.security.HrAccess.RECRUITER,com.zz.platform.sd.hr.security.HrAccess.HR_MANAGER)
            val general=staff.employee(com.zz.platform.sd.hr.security.HrAccess.GENERAL_MANAGER)
            val j=jobs.save(mapOf("jobCode" to "OFFER_${System.currentTimeMillis()}","title" to "Offer合成验证岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "仅合成验证","requirements" to "不发送真实Offer","categoryId" to JobTestFixtures.categoryId(),"interviewDurationMinutes" to 30,"firstInterviewMode" to "human"),JobAccess.Actor(root.id,root.name));jid=JobRules.positiveId(j["id"]);jobs.publish(jid,1,JobAccess.Actor(root.id,root.name))
            val jobVersion=RecruitmentDb.query("select published_version_id from hr_job where id=?",listOf(jid)).single()["publishedVersionId"]
            fun fixture():Pair<Long,RecruitmentDb.Actor> = RecruitmentDb.tx { db->
                val cid=RecruitmentDb.id();val candidate=RecruitmentDb.Actor(cid,"Offer合成候选人（非真人）","candidate");candidates+=cid
                RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to "19"+cid.toString().takeLast(9),"name" to candidate.name,"profile" to "{}","status" to "active","revision" to 1),candidate,cid)
                val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),candidate)
                val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to cid,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成简历","confirmed" to true),candidate)
                val aid=RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to cid,"jobId" to jid,"jobVersionId" to JobRules.positiveId(jobVersion),"resumeVersionId" to resume,"state" to "interview_passed","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("profile" to mapOf("name" to candidate.name),"job" to mapOf("title" to j["title"])))),candidate);created+=aid
                val appt=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to aid,"candidateId" to cid,"roundNo" to 1,"mode" to "human","state" to "completed","revision" to 1,"startAt" to RecruitmentDb.now().minusHours(2),"endAt" to RecruitmentDb.now().minusHours(1),"expiresAt" to RecruitmentDb.now().minusHours(3),"bufferMinutes" to 10,"meetingState" to "unprepared"),root)
                val result=RecruitmentDb.insert(db,"hr_interview_result",mapOf("applicationRecordId" to aid,"appointmentId" to appt,"roundNo" to 1,"mode" to "human","sourceType" to "evaluation","sourceId" to appt,"content" to "合成正式通过结果","score" to 88.toBigDecimal(),"conclusion" to "pass","submittedAt" to RecruitmentDb.now()),root)
                RecruitmentDb.update(db,"hr_application",aid,mapOf("latestInterviewResultId" to result),root);aid to candidate
            }
            fun current(id:Long)=offers.detail(mapOf("id" to id),root)
            fun input(id:Long):Map<String,Any?> {val d=current(id);return mapOf("id" to id,"expectedRevision" to d["revision"],"expectedApplicationRevision" to d["applicationRevision"])}
            fun approveAll(id:Long){offers.submitApproval(input(id),recruiter);offers.approve(input(id),general)}
            val terms=mapOf<String,Any?>("company" to "合成公司（测试）","department" to "测试部门","position" to "测试岗位","location" to "测试地点","salary" to "15000.00","currency" to "CNY","salaryPeriod" to "monthly","startDate" to RecruitmentDb.now().plusDays(20).toLocalDate().toString(),"expiresAt" to RecruitmentDb.now().plusDays(3).toString()+"Z","contactName" to "合成HR","contactPhone" to "19900000001","body" to "{{candidateName}}，欢迎加入{{company}}。薪资{{salary}}。")
            templateId=JobRules.positiveId(offers.saveTemplate(mapOf("name" to "合成Offer模板（测试后清理）","content" to terms["body"]),root)["id"])
            val template=offers.templateDetail(mapOf("id" to templateId),root);val tv=RecruitmentDb.jsonMap((template["versions"] as List<*>).first())["id"]
            val (aid,candidate)=fixture();val oid=JobRules.positiveId(offers.save(mapOf("applicationRecordId" to aid,"expectedApplicationRevision" to 1,"data" to (terms+("templateVersionId" to tv)),"internalNote" to "内部标记不能泄漏"),root)["id"])
            assertEquals(409,assertFailsWith<ZZException>{offers.save(mapOf("applicationRecordId" to aid,"expectedApplicationRevision" to 1,"data" to terms),root)}.code)
            assertEquals(409,assertFailsWith<ZZException>{offers.send(input(oid),root)}.code)
            approveAll(oid)
            offers.save(input(oid)+("data" to (terms+("salary" to "16000"))),root)
            assertEquals(409,assertFailsWith<ZZException>{offers.send(input(oid),root)}.code)
            approveAll(oid);val sent=offers.send(input(oid),root);val vid=sent["versionId"]
            assertEquals("offer_sent",apps.owned(RecruitmentDb.db(),aid,root)["state"])
            offers.saveTemplate(mapOf("id" to templateId,"expectedRevision" to template["revision"],"name" to "合成Offer模板（测试后清理）","content" to "后续修改不改变历史"),root)
            assertTrue(RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(current(oid)["version"])["snapshot"])["body"].toString().contains("16000"))
            val pub=offers.detail(mapOf("id" to oid),candidate,true);assertFalse(pub.containsKey("internalNote"));assertFalse(pub.containsKey("approvalReason"));assertFalse(RecruitmentDb.encode(pub).contains("内部标记"))
            assertEquals(403,assertFailsWith<ZZException>{offers.detail(mapOf("id" to oid),RecruitmentDb.Actor(candidate.id+1,"其他人","candidate"),true)}.code)
            assertEquals(403,assertFailsWith<ZZException>{offers.detail(mapOf("id" to oid),RecruitmentDb.Actor(candidate.id,"无职责员工","employee"))}.code)
            val reply=input(oid)+mapOf("versionId" to vid,"decision" to "accepted")
            offers.respond(reply,candidate);assertEquals(true,offers.respond(reply,candidate)["duplicate"])
            assertEquals("offer_accepted",apps.candidateDetail(aid,candidate)["state"])
            assertFailsWith<ZZException>{apps.withdraw(mapOf("id" to aid,"expectedRevision" to apps.owned(RecruitmentDb.db(),aid,candidate)["revision"]),candidate)}
            assertFailsWith<ZZException>{offers.respond(input(oid)+mapOf("versionId" to vid,"decision" to "declined"),candidate)}
            offers.change(input(oid)+mapOf("reason" to "候选人合成取消","party" to "candidate"),root,"cancelAcceptance")
            assertEquals("accepted",RecruitmentDb.jsonMap(current(oid)["version"])["response"])
            offers.change(input(oid)+("reason" to "重发合成验证"),root,"reopen")
            approveAll(oid);val second=offers.send(input(oid),root)
            assertEquals(409,assertFailsWith<ZZException>{offers.respond(input(oid)+mapOf("versionId" to vid,"decision" to "accepted"),candidate)}.code)
            offers.respond(input(oid)+mapOf("versionId" to second["versionId"],"decision" to "declined","respondedAt" to RecruitmentDb.now().toString()+"Z","method" to "phone","reason" to "合成线下拒绝"),root,true)
            assertEquals("hr",RecruitmentDb.jsonMap(current(oid)["version"])["responseSource"])
            offers.change(input(oid)+("reason" to "再次合成重发"),root,"reopen");approveAll(oid);val third=offers.send(input(oid),root)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_offer_version",JobRules.positiveId(third["versionId"]),mapOf("sentAt" to RecruitmentDb.now().minusMinutes(20),"expiresAt" to RecruitmentDb.now().minusMinutes(1)),RecruitmentDb.system)}
            assertEquals(409,assertFailsWith<ZZException>{offers.respond(input(oid)+mapOf("versionId" to third["versionId"],"decision" to "accepted"),candidate)}.code)
            offers.expireDue();assertEquals("offer_expired",apps.owned(RecruitmentDb.db(),aid,root)["state"]);offers.expireDue()
            assertEquals(1,RecruitmentDb.query("select count(*) as n from hr_audit where entity_type='offer' and entity_id=? and operation='expire'",listOf(oid)).single()["n"].toString().toInt())
            offers.change(input(oid)+("reason" to "合成退出"),root,"exitToInterview");assertEquals("interview_passed",apps.owned(RecruitmentDb.db(),aid,root)["state"])
            offers.change(input(oid)+("reason" to "未轮询到期验证"),root,"reopen");approveAll(oid);val fourth=offers.send(input(oid),root)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_offer_version",JobRules.positiveId(fourth["versionId"]),mapOf("sentAt" to RecruitmentDb.now().minusMinutes(20),"expiresAt" to RecruitmentDb.now().minusMinutes(1)),RecruitmentDb.system)}
            offers.change(input(oid)+("reason" to "worker停用时到期重发"),root,"reopen");assertEquals("draft",current(oid)["state"])
            // Candidate generic asset downloads must never expose HR proof files or unsent documents.
            RecruitmentDb.tx{db->for(kind in listOf("offer_document","offer_proof")){val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate.id,"kind" to kind,"fileName" to "synthetic-offer.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated","uploadContext" to RecruitmentDb.encode(mapOf("offerId" to oid.toString()))),root);val row=RecruitmentDb.row(db,"hr_asset",asset,"id,candidate_id,kind,upload_context::text as upload_context");assertEquals(403,assertFailsWith<ZZException>{OfferAssetAccess.check(candidate,row)}.code)}}

            // Closing a new pending offer must revoke its version without changing the closing state.
            val (aid2,c2)=fixture();val oid2=JobRules.positiveId(offers.save(mapOf("applicationRecordId" to aid2,"expectedApplicationRevision" to 1,"data" to terms),root)["id"]);approveAll(oid2);offers.send(input(oid2),root)
            val bad=input(oid2);assertFailsWith<ZZException>{RecruitmentDb.tx{db->OfferLifecycle.cancel(db,aid2,"回滚验证",root);JobRules.fail("合成失败",409)}};assertEquals("sent",current(oid2)["state"])
            val pool=Executors.newFixedThreadPool(2)
            try{val race=input(oid2);val version=current(oid2)["currentVersionId"];val outcomes=pool.invokeAll(listOf(Callable{runCatching{offers.respond(race+mapOf("versionId" to version,"decision" to "accepted"),c2)}.isSuccess},Callable{runCatching{offers.change(race+("reason" to "合成并发撤销"),root,"revoke")}.isSuccess})).map{it.get()};assertEquals(1,outcomes.count{it});val d=current(oid2);assertEquals(if(d["state"]=="accepted")"offer_accepted"else"offer_revoked",apps.owned(RecruitmentDb.db(),aid2,root)["state"])
                if(d["state"]=="accepted")offers.change(input(oid2)+mapOf("reason" to "合成结束","party" to "company"),root,"cancelAcceptance")
            }finally{pool.shutdownNow()}
            val app2=apps.owned(RecruitmentDb.db(),aid2,root);management.close(mapOf("id" to aid2,"expectedRevision" to app2["revision"],"reason" to "合成投递关闭"),root);assertEquals("closed",apps.owned(RecruitmentDb.db(),aid2,root)["state"])
            val (aid3,c3)=fixture();val oid3=JobRules.positiveId(offers.save(mapOf("applicationRecordId" to aid3,"expectedApplicationRevision" to 1,"data" to terms),root)["id"]);approveAll(oid3);offers.send(input(oid3),root);apps.withdraw(mapOf("id" to aid3,"expectedRevision" to apps.owned(RecruitmentDb.db(),aid3,c3)["revision"]),c3);assertEquals("revoked",current(oid3)["state"]);assertEquals("withdrawn",apps.owned(RecruitmentDb.db(),aid3,root)["state"])

            // Rich documents require generated files for the exact approved revision; all fixtures are synthetic.
            val documents=Solon.context().getBean(OfferDocumentJobs::class.java)
            val rich=OfferDocument.read(mapOf("type" to "doc","content" to listOf(mapOf("type" to "heading","attrs" to mapOf("level" to 1),"content" to listOf(mapOf("type" to "text","text" to "合成录用通知书"))),mapOf("type" to "paragraph","content" to listOf(mapOf("type" to "text","text" to "{{candidateName}}，欢迎加入{{company}}。月薪{{salary}}。"))))))
            val oldTemplate=offers.templateDetail(mapOf("id" to templateId),root)
            offers.saveTemplate(mapOf("id" to templateId,"expectedRevision" to oldTemplate["revision"],"name" to "合成富文本模板（清理）","documentJson" to rich),root)
            val richTemplate=offers.templateDetail(mapOf("id" to templateId),root)
            assertNotNull(RecruitmentDb.jsonMap((richTemplate["versions"] as List<*>).first())["documentJson"])
            val (richAid,richCandidate)=fixture()
            val richId=JobRules.positiveId(offers.save(mapOf("applicationRecordId" to richAid,"expectedApplicationRevision" to 1,"data" to (terms+("documentJson" to rich)),"internalNote" to "文书内严禁出现的内部备注"),root)["id"])
            approveAll(richId)
            assertEquals(409,assertFailsWith<ZZException>{offers.send(input(richId),root)}.code)
            assertEquals(409,assertFailsWith<ZZException>{documents.create(mapOf("scope" to "draft","id" to richId,"expectedRevision" to 0),root)}.code)
            val prepared=documents.create(mapOf("scope" to "draft","id" to richId,"expectedRevision" to current(richId)["revision"]),root)
            val taskId=JobRules.positiveId(prepared["taskId"])
            assertFalse(prepared["draft"] as Boolean)
            assertEquals(403,assertFailsWith<ZZException>{documents.status(mapOf("taskId" to taskId),richCandidate)}.code)
            var ready=documents.status(mapOf("taskId" to taskId),root)
            repeat(180){if(ready["state"] !in setOf("succeeded","failed")){Thread.sleep(500);ready=documents.status(mapOf("taskId" to taskId),root)}}
            assertEquals("succeeded",ready["state"],ready["errorMessage"].toString())
            val payload=RecruitmentDb.row(RecruitmentDb.db(),"hr_offer_document_task",taskId,"payload::text as payload")["payload"].toString()
            assertFalse(payload.contains("文书内严禁出现的内部备注"));assertFalse(payload.contains("{{candidateName}}"))
            val richSent=offers.send(input(richId),root)
            val frozen=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(current(richId)["version"])["snapshot"])
            assertEquals(taskId.toString(),frozen["documentExportId"].toString());assertNotNull(frozen["documentHtml"])
            assertEquals("succeeded",documents.status(mapOf("taskId" to taskId),richCandidate)["state"])
            assertEquals(403,assertFailsWith<ZZException>{documents.status(mapOf("taskId" to taskId),RecruitmentDb.Actor(richCandidate.id+1,"其他人","candidate"))}.code)
            assertEquals(403,assertFailsWith<ZZException>{documents.create(mapOf("scope" to "template","content" to "无权内容"),richCandidate,true)}.code)
            assertEquals(taskId.toString(),documents.create(mapOf("scope" to "version","id" to richId,"versionId" to richSent["versionId"]),richCandidate,true)["taskId"].toString())
            val permit=documents.status(mapOf("taskId" to taskId,"format" to "docx"),root)
            assertNotNull(documents.content(permit["ticket"].toString()))
            assertEquals(401,assertFailsWith<ZZException>{documents.content(permit["ticket"].toString())}.code)
        } finally {
            RecruitmentDb.tx { db->
                for(aid in created){val ids=RecruitmentDb.query(db,"select id from hr_offer where application_record_id=?",listOf(aid)).map{JobRules.positiveId(it["id"])}
                    RecruitmentDb.execute(db,"delete from hr_notification_task where application_record_id=?",listOf(aid));RecruitmentDb.execute(db,"update hr_application set current_offer_id=null,latest_interview_result_id=null where id=?",listOf(aid))
                    for(oid in ids){
                        val files=RecruitmentDb.query(db,"select id,storage_key from hr_offer_document_task where source_scope='draft' and source_id=?",listOf(oid))
                        for(file in files){RecruitmentDb.execute(db,"delete from hr_offer_document_ticket where task_id=?",listOf(JobRules.positiveId(file["id"])));RecruitmentDb.execute(db,"delete from hr_offer_document_task where id=?",listOf(JobRules.positiveId(file["id"])));val key=file["storageKey"]?.toString();if(key!=null&&Regex("[a-f0-9-]{36}").matches(key)){val dir=java.nio.file.Path.of(".local/private-offer-documents",key);if(java.nio.file.Files.isDirectory(dir))java.nio.file.Files.walk(dir).use{paths->paths.sorted(Comparator.reverseOrder()).forEach{java.nio.file.Files.deleteIfExists(it)}}}}
                        RecruitmentDb.execute(db,"update hr_offer set approval_round_id=null where id=?",listOf(oid));RecruitmentDb.execute(db,"delete from hr_offer_approval_round where offer_id=?",listOf(oid));RecruitmentDb.execute(db,"delete from hr_audit where entity_type in ('offer','offer_approval') and entity_id=?",listOf(oid));RecruitmentDb.execute(db,"delete from hr_offer_version where offer_id=?",listOf(oid));RecruitmentDb.execute(db,"delete from hr_offer where id=?",listOf(oid))}
                    for(table in listOf("hr_hiring_decision","hr_application_event","hr_interview_result","hr_appointment"))RecruitmentDb.execute(db,"delete from $table where application_record_id=?",listOf(aid))
                    RecruitmentDb.execute(db,"delete from hr_application where id=?",listOf(aid))}
                for(cid in candidates){RecruitmentDb.execute(db,"delete from hr_resume_version where candidate_id=?",listOf(cid));RecruitmentDb.execute(db,"delete from hr_asset where candidate_id=?",listOf(cid));RecruitmentDb.execute(db,"delete from hr_candidate where id=?",listOf(cid))}
                templateId?.let{RecruitmentDb.execute(db,"delete from hr_offer_template_version where template_id=?",listOf(it));RecruitmentDb.execute(db,"delete from hr_offer_template where id=?",listOf(it))}
            }
            jid?.let{val row=jobs.detail(it);if(row["status"]=="published")jobs.close(it,row["revision"].toString().toInt(),JobAccess.Actor(root.id,root.name))}
            try{staff.close()}finally{try{isolated.close()}finally{Solon.context().getBean(org.redisson.api.RedissonClient::class.java)?.shutdown();Solon.stop()}}
        }
    }
}
