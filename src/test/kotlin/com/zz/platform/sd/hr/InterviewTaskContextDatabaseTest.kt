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
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class InterviewTaskContextDatabaseTest {
    @Test fun `assigned tasks include saved screening recommendation and interview context`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test","--hr.interviewer.allow-root-fixture=true"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        val isolated=IsolatedRecruitmentFixture()
        val staff=getSysDb().selects("select id,name from zz_user where code=?",configs{params("root")}).getRow(0)
        val root=RecruitmentDb.Actor(staff.getLong("id"),staff["name"].toString(),"employee")
        val people=Solon.context().getBean(InterviewerService::class.java);val jobs=Solon.context().getBean(JobRepository::class.java)
        val apps=Solon.context().getBean(ApplicationService::class.java);val plans=Solon.context().getBean(ProposalService::class.java)
        val schedules=Solon.context().getBean(SchedulingService::class.java);val management=Solon.context().getBean(RecruitmentService::class.java);val meetings=Solon.context().getBean(TencentMeetings::class.java)
        var appId:Long?=null;var jobId:Long?=null;var personId:Long?=null
        try {
            val previous=RecruitmentDb.query("select id,enabled,revision from hr_interviewer where tenant_id=? and application_id=? and employee_id=?",RecruitmentDb.scope+root.id).singleOrNull()
            if(previous!=null){assertEquals(false,previous["enabled"],"Do not replace real active preferences");assertTrue(RecruitmentDb.query("select id from hr_audit where tenant_id=? and application_id=? and entity_type='interviewer' and entity_id=? and operation='archive_synthetic_preferences'",RecruitmentDb.scope+JobRules.positiveId(previous["id"])).isNotEmpty())}
            val category=RecruitmentDb.query("select c.id,c.parent_id from hr_job_category c join hr_job_category p on p.id=c.parent_id where c.tenant_id=? and c.application_id=? and c.status='enabled' and p.status='enabled' order by c.id limit 1",RecruitmentDb.scope).single()
            var profile=people.save((previous?.let{mapOf("id" to it["id"],"expectedRevision" to it["revision"])}?:emptyMap())+mapOf("employeeId" to root.id,"enabled" to true,"weeklyLimit" to 30,"jobIds" to emptyList<Any>(),"windows" to (1..7).map{mapOf("weekday" to it,"start" to "09:00","end" to "18:00")},"exceptions" to emptyList<Any>()),root);personId=JobRules.positiveId(profile["id"])
            val job=jobs.save(mapOf("jobCode" to "ROUND_${System.currentTimeMillis()}","title" to "统一三轮合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "验证多轮状态与记录","requirements" to "只使用合成资料","categoryId" to category["id"],"interviewDurationMinutes" to 30,"firstInterviewMode" to "human"),JobAccess.Actor(root.id,root.name));jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(root.id,root.name))
            profile=JobTestFixtures.assign(profile,JobRules.positiveId(job["id"]))
            val jid=jobId;val version=RecruitmentDb.query("select published_version_id from hr_job where id=?",listOf(jid)).single()["publishedVersionId"]
            val candidate=RecruitmentDb.tx{db->val cid=RecruitmentDb.id();val actor=RecruitmentDb.Actor(cid,"多轮合成应聘者（非真人）","candidate");RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to "19"+cid.toString().takeLast(9),"name" to actor.name,"profile" to "{}","status" to "active","revision" to 1),actor,cid);actor}
            appId=RecruitmentDb.tx{db->val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate.id,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),candidate)
                val p=mapOf("name" to candidate.name,"education" to "bachelor","studentType" to "campus","major" to "计算机","graduationYear" to 2026)
                val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidate.id,"assetId" to asset,"versionNo" to 1,"profile" to RecruitmentDb.encode(p),"resumeText" to "合成资料","confirmed" to true),candidate)
                RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidate.id,"jobId" to jid,"jobVersionId" to JobRules.positiveId(version),"resumeVersionId" to resume,"state" to "waiting_interview","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("job" to jobs.publicDetail(mapOf("id" to jid)),"profile" to p,"assetId" to asset.toString(),"resumeText" to "合成资料"))),candidate)}
            val aid=appId;val begin=ScheduleMath.midnight(ScheduleMath.week(RecruitmentDb.now()).plusDays(28))
            RecruitmentDb.tx { db ->
                for (kind in listOf("screen", "recommend")) RecruitmentDb.insert(db,"hr_ai_execution",mapOf("applicationRecordId" to aid,"kind" to kind,"state" to "succeeded","sourceRevision" to 1,"idempotencyKey" to "task-context-$aid-$kind","availableAt" to RecruitmentDb.now(),"payload" to "{}","report" to RecruitmentDb.encode(if(kind=="screen")mapOf("summary" to "合成初筛结论","score" to 86,"recommendation" to "recommend_pass")else mapOf("rankings" to listOf(mapOf("jobId" to jid.toString(),"jobTitle" to "合成推荐岗位","score" to 90,"summary" to "合成推荐依据"))))),root)
                RecruitmentDb.insert(db,"hr_application_event",mapOf("applicationRecordId" to aid,"eventType" to "human_screen","fromState" to "screening_manual","toState" to "waiting_interview","reason" to "合成人工初筛复核","payload" to RecruitmentDb.encode(mapOf("decision" to "pass"))),root)
                val asset=RecruitmentDb.jsonMap(apps.owned(db,aid,root)["snapshot"])["assetId"]
                val parse=RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to candidate.id,"assetId" to JobRules.positiveId(asset),"state" to "needs_review","output" to RecruitmentDb.encode(mapOf("jobRecommendation" to mapOf("state" to "succeeded","rankings" to listOf(mapOf("jobId" to jid.toString(),"jobTitle" to "合成收录推荐岗位","score" to 89)))))),root)
                RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to candidate.id,"jobId" to jid,"applicationRecordId" to aid,"assetId" to JobRules.positiveId(asset),"parseId" to parse,"source" to "合成收录","importKey" to "task-context-$aid","state" to "ready"),root)
            }
            val app=apps.owned(RecruitmentDb.db(),aid,root)
            val deadline=RecruitmentDb.now().plusHours(72).withNano(0)
            val plan=plans.offer(mapOf("expiresAt" to deadline.toString()+"Z","applicationId" to aid,"expectedRevision" to app["revision"],"interviewerId" to personId,"interviewerRevision" to profile["revision"],"from" to begin.toString()+"Z","to" to begin.plusDays(1).toString()+"Z"),root)
            fun context()=plans.staffDetail(mapOf("kind" to "proposal","id" to plan["id"]),root)
            assertEquals(deadline,RecruitmentDb.instant(plan["expiresAt"]))
            plans.confirmStaff(mapOf("id" to plan["id"],"expectedRevision" to 1,"selections" to listOf(mapOf("startAt" to begin.plusHours(10).toString()+"Z","durationMinutes" to 30))),root)
            assertEquals(deadline,RecruitmentDb.instant(context()["expiresAt"]),"Confirming staff must preserve the HR-selected deadline")
            val empty=context()
            assertTrue((empty["interviewRecords"] as List<*>).isEmpty())
            val appointment=RecruitmentDb.tx { db ->
                val appointment=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to aid,"candidateId" to candidate.id,"roundNo" to 1,"mode" to "human","startAt" to RecruitmentDb.now().minusDays(2),"endAt" to RecruitmentDb.now().minusDays(2).plusMinutes(30),"expiresAt" to RecruitmentDb.now().minusDays(1),"state" to "completed","revision" to 1,"interviewerId" to personId),root)
                RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to appointment,"kind" to "employee","participantId" to root.id,"confirmed" to true),root)
                val evaluation=RecruitmentDb.insert(db,"hr_evaluation",mapOf("appointmentId" to appointment,"applicationRecordId" to aid,"employeeId" to root.id,"state" to "submitted","score" to 85,"recommendation" to "next_round","content" to "合成正式评价","evaluationDetails" to RecruitmentDb.encode(mapOf("communication" to "合成沟通评价")),"submittedAt" to RecruitmentDb.now()),root)
                RecruitmentDb.insert(db,"hr_interview_result",mapOf("applicationRecordId" to aid,"appointmentId" to appointment,"roundNo" to 1,"mode" to "human","sourceType" to "evaluation","sourceId" to evaluation,"content" to "合成正式评价","score" to 85,"conclusion" to "next_round","submittedAt" to RecruitmentDb.now()),root)
                appointment
            }
            val loadedContext=context()
            val executions=loadedContext["ai"] as List<Map<String,Any?>>
            assertEquals(3,executions.size)
            assertEquals(setOf("screen","recommend"),executions.map{it["kind"]}.toSet())
            val intakeRankings=RecruitmentDb.jsonMap(executions.single{it["origin"]=="offline"}["report"])["rankings"] as List<Map<String,Any?>>
            assertEquals("合成收录推荐岗位",intakeRankings.single()["jobTitle"])
            assertEquals(86.0,RecruitmentDb.jsonMap(loadedContext["screeningScore"])["finalScore"].toString().toDouble())
            assertEquals("合成人工初筛复核",(loadedContext["events"] as List<Map<String,Any?>>).first{it["eventType"]=="human_screen"}["reason"])
            val prior=(loadedContext["interviewRecords"] as List<Map<String,Any?>>).single()
            assertEquals("下一轮面试",prior["conclusionLabel"])
            assertEquals("合成正式评价",prior["content"])
            assertEquals("合成沟通评价",RecruitmentDb.jsonMap(prior["evaluationDetails"])["communication"])
            assertFalse(prior.containsKey("meetingUrl"));assertFalse(prior.containsKey("interviewId"))
            val staff=plans.staffDetail(mapOf("kind" to "appointment","id" to appointment),root)
            assertEquals(1,(staff["interviewRecords"] as List<*>).size)
            assertEquals(3,(staff["ai"] as List<*>).size)
            assertEquals(403,assertFailsWith<ZZException>{plans.staffDetail(mapOf("kind" to "proposal","id" to plan["id"]),RecruitmentDb.Actor(root.id+1,"非分配面试官","employee"))}.code)
            RecruitmentDb.tx { db -> RecruitmentDb.insert(db,"hr_ai_execution",mapOf("applicationRecordId" to aid,"kind" to "screen","state" to "failed","sourceRevision" to 2,"idempotencyKey" to "task-context-$aid-new-screen","payload" to "{}","availableAt" to RecruitmentDb.now()),root) }
            val refreshed=context()
            assertNull(RecruitmentDb.jsonMap(refreshed["screeningScore"])["finalScore"])
            assertEquals("failed",(refreshed["ai"] as List<Map<String,Any?>>).first{it["kind"]=="screen"}["state"])
            // Dataset calls have already passed platform button authorization. A custom-role
            // employee must not be checked again against hard-coded roles or an expiry window.
            val assigned=RecruitmentDb.Actor(RecruitmentDb.id(),"已授权自定义角色面试官","employee")
            RecruitmentDb.tx { db -> RecruitmentDb.update(db,"hr_interviewer",requireNotNull(personId),mapOf("employeeId" to assigned.id),root) }
            fun assignedContext()=plans.staffDetail(mapOf("kind" to "proposal","id" to plan["id"]),assigned)
            assertEquals("合成资料",assignedContext()["resumeText"])
            RecruitmentDb.tx { db -> RecruitmentDb.update(db,"hr_schedule_proposal",JobRules.positiveId(plan["id"]),mapOf("expiresAt" to RecruitmentDb.now().minusMinutes(1),"state" to "awaiting_candidate"),root) }
            val overdue=assignedContext()
            assertEquals("awaiting_candidate",overdue["state"])
            assertEquals("candidate_confirmation_timeout",overdue["phase"])
            val timedOut=plans.tasks(assigned,mapOf("state" to "candidate_confirmation_timeout"))["rows"] as List<Map<String,Any?>>
            assertTrue(timedOut.any{it["id"].toString()==plan["id"].toString()})
            assertEquals("合成资料",overdue["resumeText"])
            assertEquals(4,(overdue["ai"] as List<*>).size)
            val asset=JobRules.positiveId(overdue["assetId"])
            com.zz.platform.sd.hr.security.HrAccess.asset(assigned,asset)
            assertEquals(409,assertFailsWith<ZZException>{plans.confirmStaff(mapOf("id" to plan["id"],"expectedRevision" to overdue["revision"],"selections" to listOf(mapOf("startAt" to begin.plusHours(10).toString()+"Z","durationMinutes" to 30))),assigned)}.code)
            for(state in listOf("expired","cancelled")) {
                RecruitmentDb.tx { db -> RecruitmentDb.update(db,"hr_schedule_proposal",JobRules.positiveId(plan["id"]),mapOf("state" to state),root) }
                assertEquals(state,assignedContext()["state"])
                assertEquals("合成资料",assignedContext()["resumeText"])
            }
            assertEquals(403,assertFailsWith<ZZException>{context()}.code)
            assertEquals(403,assertFailsWith<ZZException>{apps.owned(RecruitmentDb.db(),aid,RecruitmentDb.Actor(candidate.id+1,"其他应聘者","candidate"))}.code)
            RecruitmentDb.tx { db -> RecruitmentDb.update(db,"hr_application",aid,mapOf("archived" to true),root) }
            assertEquals(404,assertFailsWith<ZZException>{assignedContext()}.code)
        } finally {
            try{isolated.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
        }
    }
}
