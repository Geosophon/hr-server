package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.interviewer.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.noear.solon.Solon
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class InterviewerResponseDatabaseTest {
    @Test fun `interviewer feedback waits in arrangements until HR handles it`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test","--hr.interviewer.allow-root-fixture=true"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        val isolated=IsolatedRecruitmentFixture()
        val user=getSysDb().selects("select id,name from zz_user where code=?",configs{params("root")}).getRow(0)
        val hr=RecruitmentDb.Actor(user.getLong("id"),user["name"].toString(),"employee")
        val people=Solon.context().getBean(InterviewerService::class.java);val jobs=Solon.context().getBean(JobRepository::class.java)
        val apps=Solon.context().getBean(ApplicationService::class.java);val plans=Solon.context().getBean(ProposalService::class.java);val schedules=Solon.context().getBean(SchedulingService::class.java)
        try {
            val category=RecruitmentDb.query("select c.id,c.parent_id from hr_job_category c join hr_job_category p on p.id=c.parent_id where c.tenant_id=? and c.application_id=? and c.status='enabled' and p.status='enabled' order by c.id limit 1",RecruitmentDb.scope).single()
            var person=people.save(mapOf("employeeId" to hr.id,"enabled" to true,"weeklyLimit" to 30,"jobIds" to emptyList<Any>(),"windows" to (1..7).map{mapOf("weekday" to it,"start" to "09:00","end" to "18:00")},"exceptions" to emptyList<Any>()),hr)
            val profileId=JobRules.positiveId(person["id"])
            val job=jobs.save(mapOf("jobCode" to "FEEDBACK_${System.currentTimeMillis()}","title" to "面试反馈合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "验证面试确认事务","requirements" to "只使用合成资料","categoryId" to category["id"],"firstInterviewMode" to "human"),JobAccess.Actor(hr.id,hr.name))
            val jid=JobRules.positiveId(job["id"]);jobs.publish(jid,1,JobAccess.Actor(hr.id,hr.name))
            person=JobTestFixtures.assign(person,JobRules.positiveId(job["id"]))
            val version=RecruitmentDb.query("select published_version_id from hr_job where id=?",listOf(jid)).single()["publishedVersionId"]
            val start=ScheduleMath.midnight(ScheduleMath.week(RecruitmentDb.now()).plusDays(21)).plusHours(10)
            var sequence=0L
            fun application():Pair<Long,RecruitmentDb.Actor> {
                val candidate=RecruitmentDb.tx{db->val cid=RecruitmentDb.id();val actor=RecruitmentDb.Actor(cid,"面试反馈合成应聘者（非真人）","candidate");RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to "19"+cid.toString().takeLast(9),"name" to actor.name,"profile" to "{}","status" to "active","revision" to 1),actor,cid);actor}
                val id=RecruitmentDb.tx{db->val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate.id,"kind" to "resume","fileName" to "interviewer-feedback-synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),candidate)
                    val profile=mapOf("name" to candidate.name,"education" to "bachelor","studentType" to "campus","major" to "计算机")
                    val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidate.id,"assetId" to asset,"versionNo" to 1,"profile" to RecruitmentDb.encode(profile),"resumeText" to "合成资料","confirmed" to true),candidate)
                    RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidate.id,"jobId" to jid,"jobVersionId" to JobRules.positiveId(version),"resumeVersionId" to resume,"state" to "waiting_interview","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("job" to jobs.publicDetail(mapOf("id" to jid)),"profile" to profile,"assetId" to asset.toString(),"resumeText" to "合成资料"))),candidate)}
                return id to candidate
            }
            fun proposal(app:Long,parent:Long?=null):Map<String,Any?> {
                val from=start.plusDays(sequence++)
                return plans.offer(mapOf("applicationId" to app,"expectedRevision" to apps.owned(RecruitmentDb.db(),app,hr)["revision"],"interviewerId" to profileId,"interviewerRevision" to person["revision"],"from" to from.toString()+"Z","to" to from.plusHours(6).toString()+"Z")+(parent?.let{mapOf("parentAppointmentId" to it)}?:emptyMap()),hr)
            }
            fun selection(p:Map<String,Any?>,offset:Long=7):Map<String,Any?> {val free=(p["options"] as List<Map<String,Any?>>).first{it["staffState"]=="offered"};return mapOf("startAt" to RecruitmentDb.instant(free["startAt"]).plusMinutes(offset).toString()+"Z","durationMinutes" to 30)}

            // Read existing eligibility only; preferences below live solely in the disposable HR schema.
            val eligibleOthers=people.eligibleEmployeeIds().filter{it!=hr.id}.take(2)
            assertTrue(eligibleOthers.isNotEmpty(),"This integration fixture needs an existing eligible interviewer; it never changes employee grants")
            val fakeEmployees=eligibleOthers+RecruitmentDb.id()
            val recommended=RecruitmentDb.tx{db->fakeEmployees.mapIndexed{index,employee->RecruitmentDb.insert(db,"hr_interviewer",mapOf("employeeId" to employee,"employeeName" to "其他部门合成面试官${index+1}","enabled" to (index<eligibleOthers.size),"weeklyLimit" to 3,"timezone" to "Asia/Shanghai","revision" to 1),hr)}}
            val validRecommended=recommended.take(eligibleOthers.size)
            val feedbackPlans=plans
            fun command(p:Map<String,Any?>,type:String="recommend",ids:List<Long> = emptyList())=mapOf("id" to p["id"],"expectedRevision" to p["revision"],"response" to type,"reason" to "内部合成反馈，仅HR处理","recommendedInterviewerIds" to ids)
            fun app(id:Long)=apps.owned(RecruitmentDb.db(),id,hr)
            fun n(table:String,id:Long)=RecruitmentDb.query("select count(*) as n from $table where tenant_id=? and application_id=? and application_record_id=?",RecruitmentDb.scope+id).single()["n"].toString().toInt()
            fun response(p:Map<String,Any?>)=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(feedbackPlans.row(JobRules.positiveId(p["id"]))["confirmationDetails"])["staffResponse"])
            fun resolve(p:Map<String,Any?>)=feedbackPlans.cancel(mapOf("id" to p["id"],"expectedRevision" to 2,"reason" to "HR核查，重新安排"),hr)
            val config=javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.appointments.json").use{RecruitmentDb.json.readTree(it)}
            val listColumns=config["joins"]["cols"].joinToString(","){it.asText()}
            val listJoins=config["joins"]["joins"].joinToString(" "){it["type"].asText()+" join "+it["table"].asText()+" "+it["alias"].asText()+" on "+it["conditions"].asText()}
            // Both decisions end only the proposal; application/event/appointment state is untouched.
            for(type in listOf("reject","recommend")){
                val (aid,candidate)=application();val p=proposal(aid);val before=app(aid);val eventCount=n("hr_application_event",aid)
                val ids=if(type=="recommend")validRecommended else emptyList()
                feedbackPlans.respond(command(p,type,ids),hr)
                assertEquals(before,app(aid));assertEquals(eventCount,n("hr_application_event",aid));assertEquals(0,n("hr_appointment",aid))
                assertEquals("declined",feedbackPlans.row(JobRules.positiveId(p["id"]))["state"])
                val listed=RecruitmentDb.query("select $listColumns from hr_interview_schedule t1 $listJoins where t1.tenant_id=? and t1.application_id=? and t1.id=?",RecruitmentDb.scope+JobRules.positiveId(p["id"])).single()
                assertEquals(type,listed["feedbackType"]);assertEquals("内部合成反馈，仅HR处理",listed["feedbackReason"])
                if(ids.isNotEmpty())assertTrue(listed["recommendedNames"].toString().contains("其他部门合成面试官"))

                assertEquals(ids.map{it.toString()},(response(p)["recommendedInterviewers"] as List<Map<String,Any?>>).map{it["id"]})
                assertTrue(RecruitmentDb.query("select id from hr_notification_task where proposal_id=? and state in ('pending','blocked','running','retry_wait')",listOf(JobRules.positiveId(p["id"]))).isEmpty())
                val notificationReceipt=RecruitmentDb.query("select id,application_record_id,event_type,recipient_kind,recipient_id,channel,payload::text as payload from hr_notification_task where application_record_id=? and event_type=?",listOf(aid,InterviewNotifications.FEEDBACK)).single()
                assertEquals(hr.id.toString(),notificationReceipt["recipientId"])
                assertNull(InterviewNotifications.validate(RecruitmentDb.db(),notificationReceipt))

                assertFalse(RecruitmentDb.encode(apps.candidateDetail(aid,candidate)).contains("内部合成反馈"))
                val receipt=feedbackPlans.staffDetail(mapOf("kind" to "proposal","id" to p["id"]),hr)
                assertEquals(type,RecruitmentDb.jsonMap(receipt["staffResponse"])["type"]);assertNull(receipt["assetId"]);assertNull(receipt["resumeText"])
                for(key in listOf("ai","events","interviewRecords","screeningScore"))assertFalse(receipt.containsKey(key),"Finished feedback receipts must not include candidate context")
                val task=(feedbackPlans.tasks(hr,mapOf("state" to "returned_$type"))["rows"] as List<Map<String,Any?>>).single{it["id"].toString()==p["id"].toString()};assertEquals("returned_$type",task["phase"])
                assertEquals(409,assertFailsWith<ZZException>{feedbackPlans.respond(command(p,type,ids),hr)}.code)
                resolve(p);assertEquals("waiting_interview",app(aid)["state"]);assertEquals(1,app(aid)["currentRoundNo"])
                assertNotNull(response(p)["resolution"]);assertEquals("cancelled",feedbackPlans.row(JobRules.positiveId(p["id"]))["state"])
                assertFailsWith<ZZException>{resolve(p)}
            }
            // No recommendation is valid; invalid/disabled/self/foreign IDs and unauthorized actors leave no feedback.
            val (a3,_)=application();val p3=proposal(a3);val before3=app(a3)
            val choices=feedbackPlans.detail(JobRules.positiveId(p3["id"]),hr,true)["recommendationOptions"] as List<Map<String,Any?>>
            assertEquals(validRecommended.map{it.toString()}.toSet(),choices.map{it["value"]}.toSet())
            for(ids in listOf(listOf(recommended.last()),listOf(profileId),listOf(RecruitmentDb.id()))){assertEquals(409,assertFailsWith<ZZException>{feedbackPlans.respond(command(p3,ids=ids),hr)}.code);assertTrue(response(p3).isEmpty());assertEquals(before3,app(a3))}
            assertEquals(403,assertFailsWith<ZZException>{feedbackPlans.respond(command(p3),RecruitmentDb.Actor(fakeEmployees[0],"其他人","employee"))}.code)
            feedbackPlans.respond(command(p3),hr);assertTrue((response(p3)["recommendedInterviewers"] as List<*>).isEmpty())
            // HR handling must never rewind an application that has since been closed.
            RecruitmentDb.tx{db->apps.event(db,app(a3),"application_closed","closed","HR关闭",hr)}
            val closed=app(a3);resolve(p3);assertEquals(closed,app(a3))
            // Expired and already confirmed tasks cannot be returned through this endpoint.
            val (a4,_)=application();val p4=proposal(a4);RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_schedule_proposal",JobRules.positiveId(p4["id"]),mapOf("expiresAt" to RecruitmentDb.now().minusMinutes(1)),hr)}
            assertEquals(409,assertFailsWith<ZZException>{feedbackPlans.respond(command(p4),hr)}.code);assertTrue(response(p4).isEmpty())
            val (a5,_)=application();val p5=proposal(a5);plans.confirmStaff(mapOf("id" to p5["id"],"expectedRevision" to 1,"selections" to listOf(selection(p5))),hr)
            assertEquals(409,assertFailsWith<ZZException>{feedbackPlans.respond(command(plans.row(JobRules.positiveId(p5["id"]))),hr)}.code)
            // Concurrent submissions retain one receipt and one feedback audit.
            val (a6,_)=application();val p6=proposal(a6);val before6=app(a6);val pool=Executors.newFixedThreadPool(2);val gate=CountDownLatch(1)
            try{val results=(1..2).map{pool.submit<Int>{gate.await();try{feedbackPlans.respond(command(p6),hr);200}catch(e:ZZException){e.code}}};gate.countDown();assertEquals(listOf(200,409),results.map{it.get(60,TimeUnit.SECONDS)}.sorted())}finally{pool.shutdownNow()}
            assertEquals(before6,app(a6));assertEquals(1,RecruitmentDb.query("select count(*) as n from hr_audit where entity_type='schedule_feedback' and entity_id=?",listOf(JobRules.positiveId(p6["id"]))).single()["n"].toString().toInt())
            // Stale feedback handling cannot overwrite another nonterminal HR transition either.
            val (a8,_)=application();val p8=proposal(a8);feedbackPlans.respond(command(p8),hr)
            RecruitmentDb.tx{db->apps.event(db,app(a8),"hr_reassigned","waiting_second","HR已调整阶段",hr)}
            val changed=app(a8);resolve(p8);assertEquals(changed,app(a8))
            // A declined reschedule keeps the original confirmed booking, including after HR handling.
            val (a7,c7)=application();val p7=proposal(a7);plans.confirmStaff(mapOf("id" to p7["id"],"expectedRevision" to 1,"selections" to listOf(selection(p7))),hr)
            val option=(plans.detail(JobRules.positiveId(p7["id"]),hr)["options"] as List<Map<String,Any?>>).single{it["staffState"]=="accepted"}
            val booked=plans.choose(mapOf("id" to p7["id"],"expectedRevision" to 2,"optionId" to option["id"]),c7);val appointment=JobRules.positiveId(booked["appointmentId"])
            val reschedule=proposal(a7,appointment);val scheduled=app(a7);feedbackPlans.respond(command(reschedule,"reject"),hr);assertEquals(scheduled,app(a7));resolve(reschedule)
            assertEquals(scheduled,app(a7));assertEquals("confirmed",schedules.row(appointment,hr)["state"])
        } finally {try{isolated.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}}
    }
}
