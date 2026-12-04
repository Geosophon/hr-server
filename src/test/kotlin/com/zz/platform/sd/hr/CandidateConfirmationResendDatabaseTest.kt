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
class CandidateConfirmationResendDatabaseTest {
    @Test fun `overdue candidate confirmations reuse staff consent and reject stale or exhausted arrangements`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.mail-capture.enabled=false","--solon.env=test","--hr.interviewer.allow-root-fixture=true"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        val isolated=IsolatedRecruitmentFixture()
        val user=getSysDb().selects("select id,name from zz_user where code=?",configs{params("root")}).getRow(0)
        val hr=RecruitmentDb.Actor(user.getLong("id"),user["name"].toString(),"employee")
        val people=Solon.context().getBean(InterviewerService::class.java);val jobs=Solon.context().getBean(JobRepository::class.java)
        val apps=Solon.context().getBean(ApplicationService::class.java);val plans=Solon.context().getBean(ProposalService::class.java);val schedules=Solon.context().getBean(SchedulingService::class.java)
        val created=mutableListOf<Long>();var jobId:Long?=null;var profileId:Long?=null
        try {
            val previous=RecruitmentDb.query("select id,enabled,revision from hr_interviewer where tenant_id=? and application_id=? and employee_id=?",RecruitmentDb.scope+hr.id).singleOrNull()
            if(previous!=null){assertEquals(false,previous["enabled"],"Never overwrite real active preferences");assertTrue(RecruitmentDb.query("select id from hr_audit where tenant_id=? and application_id=? and entity_type='interviewer' and entity_id=? and operation='archive_synthetic_preferences'",RecruitmentDb.scope+JobRules.positiveId(previous["id"])).isNotEmpty(),"Never overwrite non-synthetic preferences")}
            val category=RecruitmentDb.query("select c.id,c.parent_id from hr_job_category c join hr_job_category p on p.id=c.parent_id where c.tenant_id=? and c.application_id=? and c.status='enabled' and p.status='enabled' order by c.id limit 1",RecruitmentDb.scope).single()
            var person=people.save((previous?.let{mapOf("id" to it["id"],"expectedRevision" to it["revision"])}?:emptyMap())+mapOf("employeeId" to hr.id,"enabled" to true,"weeklyLimit" to 30,"jobIds" to emptyList<Any>(),"windows" to (1..7).map{mapOf("weekday" to it,"start" to "09:00","end" to "18:00")},"exceptions" to emptyList<Any>()),hr)
            profileId=JobRules.positiveId(person["id"])
            val job=jobs.save(mapOf("jobCode" to "OFFCONF_${System.currentTimeMillis()}","title" to "线下确认合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "验证面试确认事务","requirements" to "只使用合成资料","categoryId" to category["id"],"firstInterviewMode" to "human"),JobAccess.Actor(hr.id,hr.name))
            val jid=JobRules.positiveId(job["id"]);jobId=jid;jobs.publish(jid,1,JobAccess.Actor(hr.id,hr.name))
            person=JobTestFixtures.assign(person,JobRules.positiveId(job["id"]))
            val version=RecruitmentDb.query("select published_version_id from hr_job where id=?",listOf(jid)).single()["publishedVersionId"]
            val start=ScheduleMath.midnight(ScheduleMath.week(RecruitmentDb.now()).plusDays(21)).plusHours(10)
            var sequence=0L
            fun application(offline:Boolean=false):Pair<Long,RecruitmentDb.Actor> {
                val candidate=RecruitmentDb.tx{db->val cid=RecruitmentDb.id();val actor=RecruitmentDb.Actor(cid,"线下确认合成应聘者（非真人）","candidate");RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to if(offline)null else "19"+cid.toString().takeLast(9),"name" to actor.name,"profile" to "{}","status" to if(offline)"offline"else"active","revision" to 1),actor,cid);actor}
                val id=RecruitmentDb.tx{db->val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate.id,"kind" to "resume","fileName" to "offline-confirmation-synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),candidate)
                    val profile=mapOf("name" to candidate.name,"education" to "bachelor","studentType" to "campus","major" to "计算机")
                    val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidate.id,"assetId" to asset,"versionNo" to 1,"profile" to RecruitmentDb.encode(profile),"resumeText" to "合成资料","confirmed" to true),candidate)
                    RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidate.id,"jobId" to jid,"jobVersionId" to JobRules.positiveId(version),"resumeVersionId" to resume,"state" to "waiting_interview","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("job" to jobs.publicDetail(mapOf("id" to jid)),"profile" to profile,"assetId" to asset.toString(),"resumeText" to "合成资料"))),candidate)}
                if(offline)RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to candidate.id,"jobId" to jid,"applicationRecordId" to id,"source" to "全线下合成流程（非真人）","importKey" to UUID.randomUUID().toString(),"state" to "ready","revision" to 1),hr)}
                created+=id;return id to candidate
            }
            fun proposal(app:Long,parent:Long?=null):Map<String,Any?> {
                val from=start.plusDays(sequence++)
                return plans.offer(mapOf("applicationId" to app,"expectedRevision" to apps.owned(RecruitmentDb.db(),app,hr)["revision"],"interviewerId" to profileId,"interviewerRevision" to person["revision"],"from" to from.toString()+"Z","to" to from.plusHours(6).toString()+"Z")+(parent?.let{mapOf("parentAppointmentId" to it)}?:emptyMap()),hr)
            }
            fun selection(p:Map<String,Any?>,offset:Long=7):Map<String,Any?> {val free=(p["options"] as List<Map<String,Any?>>).first{it["staffState"]=="offered"};return mapOf("startAt" to RecruitmentDb.instant(free["startAt"]).plusMinutes(offset).toString()+"Z","durationMinutes" to 30)}
            fun command(p:Map<String,Any?>,target:String,time:Map<String,Any?>):Map<String,Any?> {
                val communication=mapOf("channel" to "phone","communicatedAt" to RecruitmentDb.now().minusMinutes(1).toString()+"Z","note" to "合成内部备注，不向应聘者公开")
                return mapOf("id" to p["id"],"expectedRevision" to p["revision"],"target" to target,"verified" to true,"communications" to (if(target=="both")listOf("staff","candidate")else listOf(target)).associateWith{communication})+time
            }
            fun options(p:Map<String,Any?>)=(plans.detail(JobRules.positiveId(p["id"]),hr)["options"] as List<Map<String,Any?>>).filter{it["staffState"]=="accepted"}
            fun facts(p:Map<String,Any?>)=RecruitmentDb.jsonMap(plans.row(JobRules.positiveId(p["id"]))["confirmationDetails"])
            fun side(p:Map<String,Any?>,name:String)=RecruitmentDb.jsonMap(facts(p)[name])
            fun count(table:String,where:String,values:List<Any?>)=RecruitmentDb.query("select count(*) as n from $table where tenant_id=? and application_id=? and $where",RecruitmentDb.scope+values).single()["n"].toString().toInt()
            fun assertBooked(p:Map<String,Any?>):Long {
                val row=plans.row(JobRules.positiveId(p["id"]));assertEquals("booked",row["state"])
                val appointment=JobRules.positiveId(row["finalAppointmentId"]);assertEquals("confirmed",schedules.row(appointment,hr)["state"])
                assertEquals(1,count("hr_appointment","proposal_id=?",listOf(JobRules.positiveId(p["id"]))))
                assertEquals(0,count("hr_calendar_sync","appointment_id=?",listOf(appointment)),"Time confirmation must not create a calendar invitation")
                assertEquals(0,count("hr_notification_task","proposal_id=? and state='pending'",listOf(JobRules.positiveId(p["id"]))))
                assertTrue(RecruitmentDb.query("select payload::text as payload from hr_notification_task where appointment_id=? and event_type='confirmed'",listOf(appointment)).all{RecruitmentDb.jsonMap(it["payload"])["text"].toString().contains("无需重复确认")})
                return appointment
            }
            // An overdue candidate invitation can reuse the proposal and staff consent, including persisted expiry.
            val appointmentConfig=RecruitmentDb.jsonMap(requireNotNull(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.appointments.json")).bufferedReader().use{it.readText()})
            val resendColumn=(RecruitmentDb.jsonMap(appointmentConfig["joins"])["cols"] as List<*>).map{it.toString()}.single{it.endsWith(" as can_resend_candidate_confirmation")}
            fun listResendFlag(pid:Long)=RecruitmentDb.query("select $resendColumn from hr_interview_schedule t1 join hr_application a on a.id=t1.application_record_id left join hr_schedule_proposal sp on t1.record_kind='proposal' and sp.id=t1.id where t1.record_kind='proposal' and t1.id=?",listOf(pid)).single()["canResendCandidateConfirmation"]
            for((index,state) in listOf("awaiting_candidate","expired").withIndex()){
                val (resendApp,resendCandidate)=application()
                val resendStart=start.plusDays(50L+index)
                val plan=plans.offer(mapOf("applicationId" to resendApp,"expectedRevision" to 1,"interviewerId" to profileId,"interviewerRevision" to person["revision"],"from" to (resendStart.toString()+"Z"),"to" to (resendStart.plusHours(3).toString()+"Z")),hr)
                val pid=JobRules.positiveId(plan["id"])
                plans.confirmStaff(mapOf("id" to pid,"expectedRevision" to 1,"selections" to listOf(selection(plan),selection(plan,60))),hr)
                val accepted=options(plan)
                val pastOption=RecruitmentDb.tx{db->
                    RecruitmentDb.update(db,"hr_schedule_proposal",pid,mapOf("state" to state,"expiresAt" to RecruitmentDb.now().minusSeconds(1)),RecruitmentDb.system)
                    RecruitmentDb.insert(db,"hr_schedule_option",mapOf("proposalId" to pid,"startAt" to RecruitmentDb.now().minusHours(2),"endAt" to RecruitmentDb.now().minusHours(1),"staffState" to "accepted"),RecruitmentDb.system)
                }
                val before=plans.row(pid);val appBefore=apps.owned(RecruitmentDb.db(),resendApp,hr)
                val resend=mapOf("id" to pid,"expectedRevision" to before["revision"],"action" to "resend")
                assertTrue(plans.candidateOptions(resendApp,resendCandidate).isEmpty())
                assertEquals(true,plans.detail(pid,hr)["canResendCandidateConfirmation"])
                assertEquals(true,listResendFlag(pid))
                assertEquals(403,assertFailsWith<ZZException>{plans.registerConfirmation(resend,resendCandidate)}.code)
                val result=plans.registerConfirmation(resend,hr);val after=plans.row(pid)
                assertEquals("awaiting_candidate",result["state"])
                assertEquals(false,listResendFlag(pid))
                assertEquals(before["staffConfirmedAt"],after["staffConfirmedAt"])
                assertEquals(RecruitmentDb.jsonMap(before["confirmationDetails"])["staff"],facts(plan)["staff"])
                assertEquals(appBefore,apps.owned(RecruitmentDb.db(),resendApp,hr))
                assertEquals(accepted,options(plan).filter{it["id"].toString()!=pastOption.toString()})
                assertTrue(RecruitmentDb.instant(after["expiresAt"])>RecruitmentDb.now())
                assertEquals(0,count("hr_appointment","proposal_id=?",listOf(pid)))
                assertEquals(2,count("hr_notification_task","proposal_id=? and event_type='proposal_candidate' and state='pending' and proposal_revision=?",listOf(pid,after["revision"].toString().toInt())))
                assertEquals(0,count("hr_notification_task","proposal_id=? and state in ('pending','blocked','running','retry_wait') and proposal_revision<>?",listOf(pid,after["revision"].toString().toInt())))
                assertEquals(1,count("hr_audit","entity_type='schedule_confirmation' and entity_id=? and operation='resend_candidate'",listOf(pid)))
                assertEquals(409,assertFailsWith<ZZException>{plans.registerConfirmation(resend,hr)}.code)
                assertEquals(409,assertFailsWith<ZZException>{plans.registerConfirmation(resend+("expectedRevision" to after["revision"]),hr)}.code)
                val visible=plans.candidateOptions(resendApp,resendCandidate).single()["options"] as List<Map<String,Any?>>
                assertEquals(accepted,visible)
                assertEquals(409,assertFailsWith<ZZException>{plans.choose(mapOf("id" to pid,"expectedRevision" to after["revision"],"optionId" to pastOption),resendCandidate)}.code)
                plans.choose(mapOf("id" to pid,"expectedRevision" to after["revision"],"optionId" to accepted.last()["id"]),resendCandidate)
                assertBooked(plan)
            }
            // All accepted options have ended: no resend or new notification is allowed.
            val (endedApp,_)=application();val ended=proposal(endedApp);val endedId=JobRules.positiveId(ended["id"])
            plans.confirmStaff(mapOf("id" to endedId,"expectedRevision" to 1,"selections" to listOf(selection(ended))),hr)
            RecruitmentDb.tx{db->
                RecruitmentDb.update(db,"hr_schedule_proposal",endedId,mapOf("expiresAt" to RecruitmentDb.now().minusSeconds(1)),RecruitmentDb.system)
                RecruitmentDb.updateWhere(db,"hr_schedule_option",mapOf("startAt" to RecruitmentDb.now().minusHours(1),"endAt" to RecruitmentDb.now().minusMinutes(30)),"proposal_id=? and staff_state='accepted'",listOf(endedId),RecruitmentDb.system)
            }
            assertEquals(false,plans.detail(endedId,hr)["canResendCandidateConfirmation"])
            assertEquals(false,listResendFlag(endedId))
            val endedBefore=plans.row(endedId)
            assertEquals(409,assertFailsWith<ZZException>{plans.registerConfirmation(mapOf("id" to endedId,"expectedRevision" to endedBefore["revision"],"action" to "resend"),hr)}.code)
            assertEquals(endedBefore,plans.row(endedId))
            // Cancelling or changing the application invalidates any old invitation.
            val (cancelApp,_)=application();val cancelled=proposal(cancelApp);val cancelledId=JobRules.positiveId(cancelled["id"])
            plans.cancel(mapOf("id" to cancelledId,"expectedRevision" to 1,"reason" to "合成取消"),hr)
            assertEquals(409,assertFailsWith<ZZException>{plans.registerConfirmation(mapOf("id" to cancelledId,"expectedRevision" to plans.row(cancelledId)["revision"],"action" to "resend"),hr)}.code)
            val (staleApp,_)=application();val stale=proposal(staleApp);val staleId=JobRules.positiveId(stale["id"])
            plans.confirmStaff(mapOf("id" to staleId,"expectedRevision" to 1,"selections" to listOf(selection(stale))),hr)
            RecruitmentDb.tx{db->
                RecruitmentDb.update(db,"hr_schedule_proposal",staleId,mapOf("expiresAt" to RecruitmentDb.now().minusSeconds(1)),RecruitmentDb.system)
                RecruitmentDb.update(db,"hr_application",staleApp,mapOf("revision" to apps.owned(db,staleApp,hr)["revision"].toString().toInt()+1),RecruitmentDb.system)
            }
            assertEquals(false,listResendFlag(staleId))
            assertEquals(false,plans.detail(staleId,hr)["canResendCandidateConfirmation"])
            assertEquals(409,assertFailsWith<ZZException>{plans.registerConfirmation(mapOf("id" to staleId,"expectedRevision" to plans.row(staleId)["revision"],"action" to "resend"),hr)}.code)
        } finally {
            try{
                created.forEach{id->RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",id,mapOf("state" to "closed","archived" to true),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_appointment",mapOf("state" to "cancelled"),"application_record_id=? and state in ('confirmed','proposed')",listOf(id),RecruitmentDb.system);CalendarSync.applicationChanged(db,id,RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_schedule_proposal",mapOf("state" to "cancelled"),"application_record_id=? and state in ('awaiting_interviewer','awaiting_candidate')",listOf(id),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled"),"application_record_id=?",listOf(id),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_ai_execution",mapOf("state" to "cancelled"),"application_record_id=?",listOf(id),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_calendar_sync",mapOf("state" to "cancelled"),"appointment_id in (select id from hr_appointment where application_record_id=?)",listOf(id),RecruitmentDb.system)}}
                profileId?.let{id->RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_interviewer",id,mapOf("enabled" to false,"employeeName" to "线下确认合成测试（已停用）"),RecruitmentDb.system);RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "interviewer","entityId" to id,"operation" to "archive_synthetic_preferences","reason" to "线下确认合成测试结束","metadata" to "{}"),RecruitmentDb.system)}}
                jobId?.let{val actor=JobAccess.Actor(hr.id,hr.name);val closed=jobs.close(it,jobs.detail(it)["revision"].toString().toInt(),actor);jobs.delete(it,closed["revision"].toString().toInt(),actor)}
                assertTrue(created.all{countPending(it)==0},"Synthetic tasks must be inactive after cleanup")
            }finally{try{isolated.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}}
        }
    }
    private fun countPending(id:Long)=RecruitmentDb.query("select count(*) as n from hr_notification_task where application_record_id=? and state in ('pending','running','blocked','retry_wait')",listOf(id)).single()["n"].toString().toInt()
}
