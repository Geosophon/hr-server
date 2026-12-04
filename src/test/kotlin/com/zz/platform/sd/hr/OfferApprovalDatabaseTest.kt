package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.offer.*
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.UUID
import java.util.concurrent.*
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class OfferApprovalDatabaseTest {
    @Test fun `role workflow enforces shortened chains returns rejections concurrent handling frozen content and history`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38110","--dubbo.protocol.port=22310","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.wechat.message.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val fixture=IsolatedRecruitmentFixture();val staff=OfferApprovalTestStaff()
        try {
            val rootRow=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            val root=RecruitmentDb.Actor(JobRules.positiveId(rootRow["id"]),rootRow["name"].toString(),"employee")
            val offers=Solon.context().getBean(OfferService::class.java);val apps=Solon.context().getBean(ApplicationService::class.java)
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val j=jobs.save(mapOf("jobCode" to "OFFER_APPROVAL_IT","title" to "Offer审批合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成验证","requirements" to "不涉及真实员工或候选人"),JobAccess.Actor(root.id,root.name))
            val jid=JobRules.positiveId(j["id"]);jobs.publish(jid,1,JobAccess.Actor(root.id,root.name))
            val jvid=JobRules.positiveId(jobs.detail(jid)["publishedVersionId"])
            val recruiter=staff.employee(HrAccess.RECRUITER)
            val approver=staff.employee(HrAccess.RECRUITER,HrAccess.APPROVER)
            val otherApprover=staff.employee(HrAccess.APPROVER)
            val manager=staff.employee(HrAccess.RECRUITER,HrAccess.APPROVER,HrAccess.HR_MANAGER)
            val otherManager=staff.employee(HrAccess.HR_MANAGER)
            val general=staff.employee(HrAccess.GENERAL_MANAGER)
            val stranger=staff.employee()
            val inactive=staff.employee(HrAccess.APPROVER)
            RecruitmentDb.execute(getSysDb(),"update zz_user set status=0 where id=?",listOf(inactive.id))
            RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_employee_scope",mapOf("employeeId" to approver.id,"roleId" to HrAccess.APPROVER,"jobId" to jid,"enabled" to true,"revision" to 1),root)}
            // Historical job scopes, including revocation, no longer limit data access.
            RecruitmentDb.execute("update hr_employee_scope set enabled=false where employee_id=?",listOf(recruiter.id))
            assertNull(HrAccess.jobIds(recruiter,setOf(HrAccess.RECRUITER)))
            HrAccess.requireEmployee(recruiter)
            assertTrue(HrAccess.members(RecruitmentDb.db(),987654321L,HrAccess.RECRUITER).any{it["id"].toString()==recruiter.id.toString()})
            fun notices(id:Long)=RecruitmentDb.query("select id,offer_id,application_record_id,event_type,recipient_kind,recipient_id,channel,state,dedupe_key,payload::text as payload from hr_notification_task where offer_id=? and channel='wecom' order by found_time,id",listOf(id))
            fun pending(id:Long)=notices(id).filter{it["state"]=="pending"}
            fun assertNotice(id:Long,event:String,vararg people:RecruitmentDb.Actor):List<Map<String,Any?>> {
                val tasks=pending(id).filter{staff.owns(it["recipientId"])}
                assertEquals(people.map{it.id.toString()}.toSet(),tasks.map{it["recipientId"].toString()}.toSet())
                assertEquals(people.size,tasks.size,"Each employee receives a flow event once")
                assertTrue(tasks.all{it["eventType"]==event&&it["recipientKind"]=="employee"})
                tasks.forEach{assertNull(OfferApprovalNotifications.validate(RecruitmentDb.db(),it))}
                return tasks
            }
            fun current(id:Long,actor:RecruitmentDb.Actor=root)=offers.detail(mapOf("id" to id),actor)
            fun input(id:Long):Map<String,Any?> {val d=current(id);return mapOf("id" to id,"expectedRevision" to d["revision"],"expectedApplicationRevision" to d["applicationRevision"])}
            fun approval(id:Long)=RecruitmentDb.jsonMap(current(id)["approval"])
            fun listApproval(id:Long,actor:RecruitmentDb.Actor):Boolean {
                val row=OfferApproval.listRows(listOf(mapOf("id" to id.toString(),"candidateName" to "合成候选人")),actor).single()
                assertEquals("合成候选人",row["candidateName"],"The list enrichment preserves existing columns")
                return row["canApprove"]==true
            }
            fun failure(code:Int,block:()->Unit){assertEquals(code,assertFailsWith<ZZException>{block()}.code)}
            val terms=mapOf<String,Any?>("company" to "合成公司","department" to "合成部门","position" to "合成岗位","location" to "合成地点","salary" to "12000","currency" to "CNY","salaryPeriod" to "monthly","startDate" to RecruitmentDb.now().plusDays(20).toLocalDate().toString(),"expiresAt" to RecruitmentDb.now().plusDays(3).toString()+"Z","contactName" to "合成HR","contactPhone" to "19900000001","body" to "{{candidateName}}，欢迎加入{{company}}，薪资{{salary}}。")
            fun create():Pair<Long,RecruitmentDb.Actor> {
                val (aid,candidate)=RecruitmentDb.tx {db->
                    val cid=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "Offer审批合成候选人","profile" to "{}","status" to "offline","revision" to 1),root)
                    val person=RecruitmentDb.Actor(cid,"Offer审批合成候选人","candidate")
                    val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),root)
                    val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to cid,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成简历","confirmed" to true),root)
                    val app=RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to cid,"jobId" to jid,"jobVersionId" to jvid,"resumeVersionId" to resume,"state" to "interview_passed","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("profile" to mapOf("name" to person.name),"job" to mapOf("title" to j["title"])))),root)
                    val appt=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to app,"candidateId" to cid,"roundNo" to 1,"mode" to "human","state" to "completed","revision" to 1,"startAt" to RecruitmentDb.now().minusHours(2),"endAt" to RecruitmentDb.now().minusHours(1),"expiresAt" to RecruitmentDb.now().minusHours(3),"bufferMinutes" to 10,"meetingState" to "unprepared"),root)
                    val result=RecruitmentDb.insert(db,"hr_interview_result",mapOf("applicationRecordId" to app,"appointmentId" to appt,"roundNo" to 1,"mode" to "human","sourceType" to "evaluation","sourceId" to appt,"content" to "合成正式通过结果","conclusion" to "pass","submittedAt" to RecruitmentDb.now()),root)
                    RecruitmentDb.update(db,"hr_application",app,mapOf("latestInterviewResultId" to result),root)
                    app to person
                }
                return JobRules.positiveId(offers.save(mapOf("applicationRecordId" to aid,"expectedApplicationRevision" to 1,"data" to terms),recruiter)["id"]) to candidate
            }
            val (id,candidate)=create()
            // Offer-only approvers can inspect this application's evidence, without a general recruitment grant.
            val assets=Solon.context().getBean(AssetService::class.java)
            val review=RecruitmentDb.jsonMap(current(id,general)["reviewContext"])
            val snapshot=RecruitmentDb.jsonMap(review["snapshot"])
            val originalAsset=JobRules.positiveId(snapshot["assetId"])
            val records=review["records"] as List<*>
            val record=records.single() as Map<*,*>
            val appointmentId=JobRules.positiveId(record["id"])
            assertEquals("synthetic.pdf",snapshot["fileName"])
            assertEquals("合成正式通过结果",record["content"])
            for(reader in listOf(recruiter,approver,manager,general)){
                val evidence=offers.interviewRecord(mapOf("id" to id,"appointmentId" to appointmentId),reader)
                assertEquals(1,(evidence["records"] as List<*>).size)
                assertNotNull(offers.resumeDownload(mapOf("id" to id,"assetId" to originalAsset),reader)["ticket"])
            }
            assertFalse(HrAccess.hasButton(stranger,"offerList","detail"),"The framework rejects an ungranted detail button before invoking its Datasets")
            failure(403){offers.interviewRecord(mapOf("id" to id,"appointmentId" to appointmentId),candidate)}
            assertFalse(HrAccess.hasButton(stranger,"offerList","download"))
            failure(403){offers.resumeDownload(mapOf("id" to id,"assetId" to originalAsset),candidate)}
            assertFalse(HrAccess.hasButton(general,"applicationList","download"))
            val (otherOffer,_)=create()
            val otherReview=RecruitmentDb.jsonMap(current(otherOffer)["reviewContext"])
            val otherRecord=(otherReview["records"] as List<*>).single() as Map<*,*>
            failure(403){offers.interviewRecord(mapOf("id" to id,"appointmentId" to otherRecord["id"]),general)}
            failure(403){offers.resumeDownload(mapOf("id" to id,"assetId" to RecruitmentDb.jsonMap(otherReview["snapshot"])["assetId"]),general)}
            val resumePermit=offers.resumeDownload(mapOf("id" to id,"assetId" to originalAsset),general)
            RecruitmentDb.execute(getSysDb(),"update zz_user_role set role_id='revoked_hr_general_manager' where user_id=? and role_id='hr_general_manager'",listOf(general.id))
            assertFalse(HrAccess.hasButton(general,"offerList","download"))
            com.zz.platform.sd.hr.offer.OfferReview.requireAsset(id,originalAsset,general,assets)
            RecruitmentDb.execute(getSysDb(),"update zz_user_role set role_id='hr_general_manager' where user_id=? and role_id='revoked_hr_general_manager'",listOf(general.id))
            failure(409){offers.approve(input(id),approver)}
            // A legacy approval marker alone must not enable sending or formal export.
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_offer",id,mapOf("approvedRevision" to current(id)["revision"].toString().toInt()),root)}
            failure(409){offers.send(input(id),recruiter)}
            failure(403){offers.submitApproval(input(id),root)}
            failure(403){offers.submitApproval(input(id),general)}
            offers.submitApproval(input(id),recruiter)
            assertEquals(OfferApprovalRules.roles,approval(id)["roleChain"])
            assertTrue(listApproval(id,approver));assertTrue(listApproval(id,otherApprover))
            for(reader in listOf(recruiter,otherManager,general,stranger))assertFalse(listApproval(id,reader))
            assertTrue(listApproval(id,root),"Root can inspect every pending approval without an explicit business grant")
            assertFalse((current(id,root)["allowedActions"] as List<*>).contains("approve"),"Visibility does not bypass processing authorization")
            val firstNotices=assertNotice(id,OfferApprovalNotificationRules.PENDING,approver,otherApprover,manager)
            val noticeCount=notices(id).size
            failure(409){offers.submitApproval(input(id),recruiter)}
            failure(409){offers.save(input(id)+("data" to terms),recruiter)}
            failure(409){offers.prepareAttachment(mapOf("id" to id,"fileName" to "late.pdf","size" to 1),recruiter)}
            failure(403){offers.approve(input(id),otherManager)}
            failure(403){offers.approve(input(id),root)}
            assertFalse(HrAccess.hasButton(stranger,"offerList","detail"))
            assertFalse(HrAccess.hasButton(general,"applicationList","detail"))
            for(action in listOf("returnApproval","rejectApproval"))failure(400){offers.approvalAction(input(id)+("reason" to " \n "),approver,action)}
            assertEquals(noticeCount,notices(id).size,"Rejected and invalid operations cannot enqueue")
            assertEquals(0,approval(id)["currentNode"])
            offers.approvalAction(input(id)+("reason" to "首节点退回"),approver,"returnApproval")
            assertEquals("returned",approval(id)["status"])
            assertNotice(id,OfferApprovalNotificationRules.RETURNED,recruiter)
            firstNotices.forEach{assertEquals("cancelled",OfferApprovalNotifications.validate(RecruitmentDb.db(),it)?.state)}
            assertEquals(recruiter.id.toString(),RecruitmentDb.jsonMap(approval(id)["assignedEmployee"])["id"])
            failure(403){offers.save(input(id)+("data" to terms),manager)}
            failure(403){offers.submitApproval(input(id),approver)}
            assertFalse((current(id,approver)["allowedActions"] as List<*>).contains("submitApproval"))
            offers.save(input(id)+("data" to (terms+("salary" to "12500"))),recruiter)
            assertTrue(pending(id).isEmpty(),"Editing invalidates the return notice")
            offers.submitApproval(input(id),recruiter)
            assertNotice(id,OfferApprovalNotificationRules.PENDING,approver,otherApprover,manager)
            val race=input(id);val pool=Executors.newFixedThreadPool(2)
            val winner:RecruitmentDb.Actor
            try {
                val futures=listOf(approver,otherApprover).map{actor->pool.submit(Callable{try{offers.approve(race,actor);true}catch(e:ZZException){assertEquals(409,e.code);false}})}
                val results=futures.map{it.get(30,TimeUnit.SECONDS)};assertEquals(1,results.count{it})
                winner=listOf(approver,otherApprover)[results.indexOf(true)]
            }finally{pool.shutdownNow()}
            assertEquals(HrAccess.HR_MANAGER,approval(id)["currentRole"])
            assertNotice(id,OfferApprovalNotificationRules.PENDING,manager,otherManager)
            failure(403){offers.approve(input(id),approver)}
            offers.approvalAction(input(id)+("reason" to "中间节点退回"),manager,"returnApproval")
            assertEquals(HrAccess.APPROVER,approval(id)["currentRole"])
            assertEquals(winner.id.toString(),RecruitmentDb.jsonMap(approval(id)["assignedEmployee"])["id"])
            val returnedNotices=assertNotice(id,OfferApprovalNotificationRules.RETURNED,winner)
            val returned=(current(id)["approvalEvents"] as List<*>).last() as Map<*,*>
            assertEquals(winner.id.toString(),RecruitmentDb.jsonMap(returned["metadata"])["targetEmployeeId"])
            // Compatibility: already-existing return audit entries did not record a target employee.
            RecruitmentDb.execute("update hr_audit set metadata=metadata-'targetEmployeeId'-'targetEmployeeName' where id=?",listOf(JobRules.positiveId(returned["id"])))
            assertEquals(winner.id.toString(),RecruitmentDb.jsonMap(approval(id)["assignedEmployee"])["id"])
            val notWinner=if(winner.id==approver.id)otherApprover else approver
            assertTrue(listApproval(id,winner))
            assertTrue(listApproval(id,root),"Root retains visibility when a node is returned to its original handler")
            assertFalse(listApproval(id,notWinner));assertFalse(listApproval(id,manager))
            for(other in listOf(notWinner,manager)){
                assertFalse((current(id,other)["allowedActions"] as List<*>).contains("approve"))
                for(action in listOf("approve","returnApproval","rejectApproval"))failure(403){offers.approvalAction(input(id)+("reason" to "不可代办原处理人"),other,action)}
            }
            RecruitmentDb.execute(getSysDb(),"update zz_user_role set role_id='revoked_hr_approver' where user_id=? and role_id=?",listOf(winner.id,HrAccess.APPROVER))
            assertEquals(true,approval(id)["missingMembers"])
            assertFalse(listApproval(id,winner),"Revoking the approval role hides the list approval action")
            assertEquals("APPROVAL_RECIPIENT_UNAUTHORIZED",OfferApprovalNotifications.validate(RecruitmentDb.db(),returnedNotices.single())?.code)
            failure(403){offers.approve(input(id),winner)}
            failure(403){offers.approve(input(id),manager)}
            RecruitmentDb.execute(getSysDb(),"update zz_user_role set role_id=? where user_id=? and role_id='revoked_hr_approver'",listOf(HrAccess.APPROVER,winner.id))
            assertTrue((current(id,winner)["allowedActions"] as List<*>).contains("approve"))
            assertEquals(listOf(winner.id.toString()),(approval(id)["members"] as List<*>).map{(it as Map<*,*>)["id"]})
            offers.approve(input(id),winner)
            assertEquals(false,approval(id)["personalAssignment"])
            val secondManagerNotices=assertNotice(id,OfferApprovalNotificationRules.PENDING,manager,otherManager)
            assertTrue(secondManagerNotices.all{next->firstNotices.none{it["dedupeKey"]==next["dedupeKey"]}})
            returnedNotices.forEach{assertEquals("cancelled",OfferApprovalNotifications.validate(RecruitmentDb.db(),it)?.state)}
            offers.approve(input(id),manager)
            assertEquals(HrAccess.GENERAL_MANAGER,approval(id)["currentRole"])
            assertTrue((current(id,general)["allowedActions"] as List<*>).contains("approve"))
            RecruitmentDb.execute(getSysDb(),"update zz_user_role set role_id='revoked_hr_general_manager' where user_id=? and role_id='hr_general_manager'",listOf(general.id))
            assertTrue((approval(id)["members"] as List<*>).none{(it as Map<*,*>)["id"].toString()==general.id.toString()})
            failure(403){offers.approve(input(id),general)}
            RecruitmentDb.execute(getSysDb(),"update zz_user_role set role_id='hr_general_manager' where user_id=? and role_id='revoked_hr_general_manager'",listOf(general.id))
            offers.approvalAction(input(id)+("reason" to "末节点退回负责人"),general,"returnApproval")
            assertEquals(HrAccess.HR_MANAGER,approval(id)["currentRole"])
            assertEquals(manager.id.toString(),RecruitmentDb.jsonMap(approval(id)["assignedEmployee"])["id"])
            failure(403){offers.approve(input(id),otherManager)}
            offers.approvalAction(input(id)+("reason" to "连续原路退回录用审批人"),manager,"returnApproval")
            assertEquals(winner.id.toString(),RecruitmentDb.jsonMap(approval(id)["assignedEmployee"])["id"])
            failure(403){offers.approve(input(id),notWinner)}
            offers.approve(input(id),winner)
            offers.approve(input(id),manager)
            offers.approvalAction(input(id)+("reason" to "末节点驳回发起人"),general,"rejectApproval")
            assertEquals("rejected",approval(id)["status"])
            assertNotice(id,OfferApprovalNotificationRules.REJECTED,recruiter)
            assertEquals(recruiter.id.toString(),RecruitmentDb.jsonMap(approval(id)["assignedEmployee"])["id"])
            failure(403){offers.save(input(id)+("data" to terms),approver)}
            failure(403){offers.submitApproval(input(id),manager)}
            offers.submitApproval(input(id),recruiter)
            assertEquals(0,approval(id)["currentNode"])
            offers.approve(input(id),approver);offers.approve(input(id),manager);offers.approve(input(id),general)
            assertEquals("approved",approval(id)["status"])
            assertFalse(listApproval(id,general));assertFalse(listApproval(id,recruiter));assertFalse(listApproval(id,root))
            assertNotice(id,OfferApprovalNotificationRules.APPROVED,recruiter)
            assertEquals(current(id)["revision"].toString(),current(id)["approvedRevision"].toString())
            // Changing an approved salary requires an entirely new approval round.
            offers.save(input(id)+("data" to terms),recruiter)
            assertEquals("invalidated",approval(id)["status"])
            failure(409){offers.send(input(id),recruiter)}
            offers.submitApproval(input(id),approver)
            assertEquals(OfferApprovalRules.roles.drop(1),approval(id)["roleChain"])
            offers.approvalAction(input(id)+("reason" to "两节点首节点退回"),manager,"returnApproval")
            assertEquals(approver.id.toString(),approval(id)["initiatorId"].toString())
            offers.submitApproval(input(id),approver)
            offers.approvalAction(input(id)+("reason" to "首节点驳回"),manager,"rejectApproval")
            offers.submitApproval(input(id),approver)
            offers.approve(input(id),manager);offers.approve(input(id),general)
            assertNotice(id,OfferApprovalNotificationRules.APPROVED,approver)
            offers.send(input(id),recruiter)
            assertTrue(pending(id).isEmpty(),"Sending invalidates approval notifications")
            val publicDetail=offers.detail(mapOf("id" to id),candidate,true)
            assertFalse(publicDetail.containsKey("approval"));assertFalse(publicDetail.containsKey("approvalEvents"));assertFalse(publicDetail.containsKey("reviewContext"))
            offers.respond(input(id)+mapOf("versionId" to current(id)["currentVersionId"],"decision" to "declined"),candidate)
            offers.change(input(id)+("reason" to "重发验证"),recruiter,"reopen")
            assertEquals("unsubmitted",approval(id)["status"])
            failure(409){offers.send(input(id),recruiter)}
            offers.submitApproval(input(id),manager)
            assertEquals(OfferApprovalRules.roles.drop(2),approval(id)["roleChain"])
            offers.approvalAction(input(id)+("reason" to "单节点退回"),general,"returnApproval")
            failure(403){offers.submitApproval(input(id),recruiter)}
            offers.submitApproval(input(id),manager)
            val beforeRollback=notices(id)
            // Whole transaction must roll back a cancellation and its audit when caller fails.
            failure(409){RecruitmentDb.tx{db->OfferLifecycle.cancel(db,JobRules.positiveId(current(id)["applicationRecordId"]),"合成回滚",root);JobRules.fail("合成失败",409)}}
            assertEquals("pending",approval(id)["status"])
            assertEquals(beforeRollback,notices(id),"Notification cancellations must roll back with approval")
            offers.change(input(id)+("reason" to "撤销审批"),recruiter,"revoke")
            assertEquals("cancelled",approval(id)["status"])
            offers.change(input(id)+("reason" to "验证投递撤回联动"),recruiter,"reopen")
            offers.submitApproval(input(id),manager)
            assertEquals("pending",approval(id)["status"])
            val applicationId=JobRules.positiveId(current(id)["applicationRecordId"])
            apps.withdraw(mapOf("id" to applicationId,"expectedRevision" to current(id)["applicationRevision"]),candidate)
            assertEquals("revoked",current(id)["state"])
            assertEquals("cancelled",approval(id)["status"],"Withdrawing the application must terminate the pending role round as well")
            assertTrue(pending(id).isEmpty())
            assertEquals(notices(id).size,notices(id).map{it["dedupeKey"]}.toSet().size)
            assertTrue(notices(id).all{it["state"]=="cancelled"})
            assertTrue((current(id)["approvalRounds"] as List<*>).size>=8)
            assertTrue((current(id)["approvalEvents"] as List<*>).size>20)
            assertTrue(RecruitmentDb.query("select id from hr_notification_task where state='accepted'").isEmpty())
        }finally {
            try{staff.close()}finally{try{fixture.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}}
        }
    }
}
