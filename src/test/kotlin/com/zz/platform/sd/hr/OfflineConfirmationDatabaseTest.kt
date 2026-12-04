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
class OfflineConfirmationDatabaseTest {
    @Test fun `offline and online consent share transactional booking without impersonation or duplicate effects`() {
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
            // Historical ranges retain duration and can be confirmed and completed later.
            val historical=ScheduleMath.midnight(ScheduleMath.week(RecruitmentDb.now()).minusDays(14)).plusHours(10)
            val (historicalApp,_)=application(true)
            val slotService=Solon.context().getBean(AvailableSlotService::class.java)
            val pastInput=mapOf("applicationId" to historicalApp,"from" to historical.toString()+"Z","to" to historical.plusHours(2).toString()+"Z","durationMinutes" to 60)
            val pastPreview=slotService.preview(pastInput,hr,apps)
            assertEquals(60,pastPreview["durationMinutes"]);assertTrue(pastPreview["total"].toString().toInt()>0)
            assertEquals(30,slotService.preview(pastInput-"durationMinutes",hr,apps)["durationMinutes"])
            val pastPlan=plans.offer(pastInput+mapOf("expectedRevision" to 1,"interviewerId" to profileId,"interviewerRevision" to person["revision"]),hr)
            assertEquals(60,pastPlan["durationMinutes"]);assertTrue(RecruitmentDb.instant(pastPlan["expiresAt"])>RecruitmentDb.now())
            plans.registerConfirmation(command(pastPlan,"both",mapOf("selection" to mapOf("startAt" to historical.toString()+"Z","durationMinutes" to 60))),hr)
            val historicalAppointment=assertBooked(pastPlan)
            val history=schedules.row(historicalAppointment,hr)
            assertEquals(historical,RecruitmentDb.instant(history["startAt"]));assertEquals(historical.plusHours(1),RecruitmentDb.instant(history["endAt"]))
            assertEquals(0,count("hr_notification_task","appointment_id=? and event_type like 'reminder_%'",listOf(historicalAppointment)))
            schedules.complete(mapOf("id" to historicalAppointment,"expectedRevision" to history["revision"]),hr)
            assertEquals("completed",schedules.row(historicalAppointment,hr)["state"])
            // A historical range with zero matched availability can still be sent and confirmed.
            val (unmatchedApp,_)=application(true)
            val unmatchedStart=historical.plusDays(1).minusHours(3) // 07:00, outside configured windows.
            val unmatchedInput=mapOf("applicationId" to unmatchedApp,"from" to unmatchedStart.toString()+"Z","to" to unmatchedStart.plusHours(1).toString()+"Z","durationMinutes" to 30)
            val unmatchedPreview=slotService.preview(unmatchedInput,hr,apps)
            assertEquals(0,unmatchedPreview["total"]);assertNotNull(unmatchedPreview["recommendedInterviewerId"])
            val unmatchedPlan=plans.offer(unmatchedInput+mapOf("expectedRevision" to 1,"interviewerId" to profileId,"interviewerRevision" to person["revision"]),hr)
            assertEquals("awaiting_interviewer",unmatchedPlan["state"])
            assertEquals("historical",RecruitmentDb.jsonMap(unmatchedPlan["confirmationDetails"])["timeSource"])
            val unmatchedOption=(unmatchedPlan["options"] as List<Map<String,Any?>>).single()
            assertEquals(unmatchedStart,RecruitmentDb.instant(unmatchedOption["startAt"]))
            assertEquals(unmatchedStart.plusHours(1),RecruitmentDb.instant(unmatchedOption["endAt"]))
            plans.registerConfirmation(command(unmatchedPlan,"both",mapOf("selection" to mapOf("startAt" to unmatchedStart.toString()+"Z","durationMinutes" to 30))),hr)
            assertBooked(unmatchedPlan)
            // Empty future ranges still require an available range or explicit manual times.
            val (futureApp,_)=application()
            val futureStart=start.minusHours(9) // 01:00, outside configured windows.
            assertEquals(409,assertFailsWith<ZZException>{plans.offer(mapOf("applicationId" to futureApp,"expectedRevision" to 1,"interviewerId" to profileId,"interviewerRevision" to person["revision"],"from" to futureStart.toString()+"Z","to" to futureStart.plusHours(1).toString()+"Z"),hr)}.code)
            // Manual times replace automatic working windows but still enforce conflicts and quota.
            val (manualApp,manualCandidate)=application()
            val manualStart=historical.minusHours(3) // 07:00, outside 09:00–18:00 working windows.
            val manualInput=mapOf("applicationId" to manualApp,"expectedRevision" to 1,"interviewerId" to profileId,"interviewerRevision" to person["revision"],"durationMinutes" to 15,"manualSlots" to listOf(mapOf("startAt" to manualStart.toString()+"Z"),mapOf("startAt" to manualStart.plusHours(1).toString()+"Z")))
            val manualPlan=plans.offer(manualInput,hr)
            assertEquals(2,(manualPlan["options"] as List<*>).size);assertEquals("manual",RecruitmentDb.jsonMap(manualPlan["confirmationDetails"])["timeSource"])
            plans.confirmStaff(mapOf("id" to manualPlan["id"],"expectedRevision" to 1,"selections" to listOf(mapOf("startAt" to manualStart.toString()+"Z","durationMinutes" to 15))),hr)
            val pastOption=(plans.candidateOptions(manualApp,manualCandidate).single()["options"] as List<Map<String,Any?>>).single()
            plans.choose(mapOf("id" to manualPlan["id"],"expectedRevision" to 2,"optionId" to pastOption["id"]),manualCandidate)
            val manualAppointment=assertBooked(manualPlan)
            assertEquals(manualStart.plusMinutes(15),RecruitmentDb.instant(schedules.row(manualAppointment,hr)["endAt"]))
            assertEquals(0,schedules.row(manualAppointment,hr)["bufferMinutes"])
            // Adjacent human appointments can follow one another without a gap.
            val (adjacentApp,_)=application()
            val adjacentStart=manualStart.plusMinutes(15)
            val adjacentPlan=plans.offer(manualInput+mapOf("applicationId" to adjacentApp,"manualSlots" to listOf(mapOf("startAt" to adjacentStart.toString()+"Z"))),hr)
            plans.registerConfirmation(command(adjacentPlan,"both",mapOf("selection" to mapOf("startAt" to adjacentStart.toString()+"Z","durationMinutes" to 15))),hr)
            val adjacentAppointment=assertBooked(adjacentPlan)
            assertEquals(adjacentStart,RecruitmentDb.instant(schedules.row(adjacentAppointment,hr)["startAt"]))
            assertEquals(adjacentStart.plusMinutes(15),RecruitmentDb.instant(schedules.row(adjacentAppointment,hr)["endAt"]))
            val (manualConflict,_)=application()
            val manualConflictError=assertFailsWith<ZZException>{plans.offer(manualInput+mapOf("applicationId" to manualConflict),hr)}
            assertEquals(409,manualConflictError.code)
            assertContains(manualConflictError.message.orEmpty(),"面试官")
            assertContains(manualConflictError.message.orEmpty(),"时间冲突")
            assertContains(manualConflictError.message.orEmpty(),AvailabilityDiagnostics.stamp(manualStart))
            assertFalse(manualConflictError.message.orEmpty().contains("每周上限"))
            // HR first registers staff, candidate later chooses online. Both sources and real actors survive.
            val (a,c)=application();val p=proposal(a);val select=selection(p)
            val staffCommand=command(p,"staff",mapOf("selections" to listOf(select,selection(p,60))))
            assertEquals(403,assertFailsWith<ZZException>{plans.registerConfirmation(staffCommand,c)}.code)
            // Employee button grants are enforced by the framework before Dataset invocation.
            assertFalse(com.zz.platform.sd.hr.security.HrAccess.hasButton(RecruitmentDb.Actor(RecruitmentDb.id(),"无授权合成员工","employee"),"appointmentList","registerConfirmation"))
            val first=plans.registerConfirmation(staffCommand,hr);assertEquals("awaiting_candidate",first["state"])
            assertEquals(true,plans.registerConfirmation(staffCommand,hr)["duplicate"])
            assertEquals("hr_offline",side(p,"staff")["source"])
            assertEquals(0,count("hr_appointment","proposal_id=?",listOf(JobRules.positiveId(p["id"]))))
            assertEquals(2,options(p).size)
            val option=options(p).first();plans.choose(mapOf("id" to p["id"],"expectedRevision" to first["revision"],"optionId" to option["id"]),c)
            val original=assertBooked(p);assertEquals("online",side(p,"candidate")["source"])
            assertEquals("employee",RecruitmentDb.query("select actor_type from hr_audit where entity_type='schedule_confirmation' and entity_id=? and operation='hr_offline'",listOf(JobRules.positiveId(p["id"]))).single()["actorType"])
            val noticeCount=count("hr_notification_task","appointment_id=?",listOf(original));assertEquals(true,plans.registerConfirmation(staffCommand,hr)["duplicate"]);assertEquals(noticeCount,count("hr_notification_task","appointment_id=?",listOf(original)))
            // First candidate offline, staff online: no appointment until exact interval is accepted.
            val (a2,c2)=application();val p2=proposal(a2);val s2=selection(p2)
            val candidateCommand=command(p2,"candidate",mapOf("selection" to s2));val pending=plans.registerConfirmation(candidateCommand,hr)
            assertEquals("awaiting_interviewer",pending["state"]);assertEquals(0,count("hr_appointment","proposal_id=?",listOf(JobRules.positiveId(p2["id"]))))
            assertEquals(2,apps.owned(RecruitmentDb.db(),a2,c2)["revision"].toString().toInt(),"Single-party audit must not stale sourceRevision")
            val public=plans.candidateOptions(a2,c2).single();assertEquals("awaiting_interviewer",public["state"]);assertEquals(setOf("startAt","endAt"),(public["candidateSelection"] as Map<*,*>).keys);assertFalse(RecruitmentDb.encode(public).contains("内部备注"));assertFalse(public.containsKey("confirmationDetails"))
            val staffView=plans.staffDetail(mapOf("kind" to "proposal","id" to p2["id"]),hr);assertFalse(staffView.containsKey("confirmationDetails"));assertFalse(RecruitmentDb.encode(staffView).contains("内部备注"))
            assertEquals(409,assertFailsWith<ZZException>{plans.confirmStaff(mapOf("id" to p2["id"],"expectedRevision" to pending["revision"],"selections" to listOf(s2+mapOf("durationMinutes" to 45))),hr)}.code)
            assertEquals("awaiting_interviewer",plans.row(JobRules.positiveId(p2["id"]))["state"])
            plans.confirmStaff(mapOf("id" to p2["id"],"expectedRevision" to pending["revision"],"selections" to listOf(s2)),hr);assertBooked(p2)
            assertEquals("online",side(p2,"staff")["source"]);assertEquals("hr_offline",side(p2,"candidate")["source"])
            // Both at once does not enqueue a transient candidate invitation; retries are idempotent.
            val (a3,c3)=application(true);val p3=proposal(a3);val both=command(p3,"both",mapOf("selection" to selection(p3)))
            val result=plans.registerConfirmation(both,hr);assertEquals("booked",result["state"]);val booked3=assertBooked(p3)
            assertEquals(0,count("hr_notification_task","proposal_id=? and event_type='proposal_candidate'",listOf(JobRules.positiveId(p3["id"]))));assertEquals(true,plans.registerConfirmation(both,hr)["duplicate"])
            assertEquals(hr.id.toString(),RecruitmentDb.query("select founder from hr_appointment where id=?",listOf(booked3)).single()["founder"])
            assertEquals("offline",RecruitmentDb.row(RecruitmentDb.db(),"hr_candidate",c3.id,"status")["status"])
            assertEquals(0,count("hr_candidate_identity","candidate_id=?",listOf(c3.id)),"Offline booking does not require candidate login or identity binding")
            val intake=RecruitmentDb.query("select state,claim_hash,claimed_by from hr_offline_resume where candidate_id=?",listOf(c3.id)).single()
            assertEquals("ready",intake["state"]);assertNull(intake["claimHash"]);assertNull(intake["claimedBy"])
            assertEquals(409,assertFailsWith<ZZException>{plans.registerConfirmation(both+mapOf("selection" to selection(p3,40)),hr)}.code)
            // Online staff then offline candidate preserves the staff source and business confirmation time.
            val (a4,_)=application();val p4=proposal(a4);plans.confirmStaff(mapOf("id" to p4["id"],"expectedRevision" to 1,"selections" to listOf(selection(p4))),hr)
            val ready=plans.row(JobRules.positiveId(p4["id"]));val chosen=options(p4).single()
            plans.registerConfirmation(command(ready,"candidate",mapOf("optionId" to chosen["id"])),hr);val appt4=assertBooked(p4)
            assertEquals("online",side(p4,"staff")["source"]);assertEquals("hr_offline",side(p4,"candidate")["source"])
            assertEquals(side(p4,"candidate")["communicatedAt"],RecruitmentDb.query("select confirmed_at from hr_appointment_participant where appointment_id=? and kind='candidate'",listOf(appt4)).single()["confirmedAt"])
            // Explicitly changing a candidate-first selection invalidates old consent and creates only the new invitation.
            val (a5,c5)=application();val p5=proposal(a5);val s5=selection(p5)
            val pending5=plans.registerConfirmation(command(p5,"candidate",mapOf("selection" to s5)),hr)
            val replacement=command(plans.row(JobRules.positiveId(p5["id"])),"staff",mapOf("selections" to listOf(selection(p5,60)),"invalidateCandidateConfirmation" to true))
            plans.registerConfirmation(replacement,hr);assertNull(plans.row(JobRules.positiveId(p5["id"]))["candidateConfirmedAt"]);assertFalse(facts(p5).containsKey("candidate"))
            assertEquals("awaiting_candidate",plans.candidateOptions(a5,c5).single()["state"])
            assertEquals(409,assertFailsWith<ZZException>{plans.registerConfirmation(command(p5,"candidate",mapOf("selection" to s5))+mapOf("expectedRevision" to pending5["revision"]),hr)}.code)
            val option5=options(p5).single();plans.choose(mapOf("id" to p5["id"],"expectedRevision" to plans.row(JobRules.positiveId(p5["id"]))["revision"],"optionId" to option5["id"]),c5);assertBooked(p5)
            assertTrue((plans.detail(JobRules.positiveId(p5["id"]),hr)["confirmationHistory"] as List<*>).size>=3)
            // A late booking validation failure rolls back candidate facts and audit, even after writeCandidate ran.
            val (a6,_)=application();val p6=proposal(a6);plans.confirmStaff(mapOf("id" to p6["id"],"expectedRevision" to 1,"selections" to listOf(selection(p6))),hr)
            val bad=options(p6).single();RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_schedule_option",JobRules.positiveId(bad["id"]),mapOf("startAt" to RecruitmentDb.now().minusHours(1),"endAt" to RecruitmentDb.now().minusMinutes(30)),RecruitmentDb.system)}
            val before6=plans.row(JobRules.positiveId(p6["id"]));val audit6=count("hr_audit","entity_type='schedule_confirmation' and entity_id=?",listOf(JobRules.positiveId(p6["id"])))
            assertEquals(409,assertFailsWith<ZZException>{plans.registerConfirmation(command(before6,"candidate",mapOf("optionId" to bad["id"])),hr)}.code)
            assertEquals(before6,plans.row(JobRules.positiveId(p6["id"])));assertEquals(audit6,count("hr_audit","entity_type='schedule_confirmation' and entity_id=?",listOf(JobRules.positiveId(p6["id"]))))
            // Simultaneous online and offline responses create one appointment without sending a calendar invitation.
            val (a7,c7)=application();val p7=proposal(a7);plans.confirmStaff(mapOf("id" to p7["id"],"expectedRevision" to 1,"selections" to listOf(selection(p7))),hr)
            val choice7=options(p7).single();val online7=mapOf("id" to p7["id"],"expectedRevision" to 2,"optionId" to choice7["id"]);val offline7=command(plans.row(JobRules.positiveId(p7["id"])),"candidate",mapOf("optionId" to choice7["id"]))
            val executor=Executors.newFixedThreadPool(2);val gate=CountDownLatch(1)
            try{val results=listOf(executor.submit<Int>{gate.await();try{plans.choose(online7,c7);200}catch(e:ZZException){e.code}},executor.submit<Int>{gate.await();try{plans.registerConfirmation(offline7,hr);200}catch(e:ZZException){e.code}});gate.countDown();val codes=results.map{it.get(60,TimeUnit.SECONDS)};assertTrue(codes.all{it in setOf(200,409)});assertTrue(200 in codes)}finally{executor.shutdownNow()}
            assertBooked(p7)
            // Same staff/time conflict is refused without recording fictitious consent.
            val (conflictApp,_)=application();val conflict=plans.offer(mapOf("applicationId" to conflictApp,"expectedRevision" to 1,"interviewerId" to profileId,"interviewerRevision" to person["revision"],"from" to start.plusDays(10).toString()+"Z","to" to start.plusDays(10).plusHours(6).toString()+"Z"),hr)
            val conflictSlot=selection(conflict);val (blockApp,_)=application();val blocker=plans.offer(mapOf("applicationId" to blockApp,"expectedRevision" to 1,"interviewerId" to profileId,"interviewerRevision" to person["revision"],"from" to start.plusDays(10).toString()+"Z","to" to start.plusDays(10).plusHours(6).toString()+"Z"),hr)
            plans.registerConfirmation(command(blocker,"both",mapOf("selection" to conflictSlot)),hr)
            assertEquals(409,assertFailsWith<ZZException>{plans.registerConfirmation(command(conflict,"both",mapOf("selection" to conflictSlot)),hr)}.code);assertTrue(facts(conflict).isEmpty())
            // Rescheduling keeps the original booked until both sides agree; expired confirmation does not replace it.
            // CREATE succeeded but its detail query failed: only the task has the provider receipt.
            val oldMeetingTask=RecruitmentDb.tx{db->
                RecruitmentDb.update(db,"hr_appointment",original,mapOf("meetingProvider" to "wecom","meetingMode" to "auto","meetingState" to "unknown"),hr)
                RecruitmentDb.insert(db,"hr_calendar_sync",mapOf("appointmentId" to original,"desiredRevision" to 1,"syncedRevision" to 1,"action" to "upsert","state" to "synced","externalId" to "synthetic-old-calendar"),hr)
                RecruitmentDb.insert(db,"hr_meeting_task",mapOf("appointmentId" to original,"appointmentRevision" to 1,"operation" to "create","provider" to "wecom","providerContext" to RecruitmentDb.encode(mapOf("connectionId" to "synthetic-original-app")),"state" to "unknown","externalMeetingId" to "synthetic-old-meeting","requestMarker" to "synthetic-old-meeting","sendState" to "awaiting_confirmation"),hr)
            }
            val reschedule=proposal(a,original);val rs=selection(reschedule)
            plans.registerConfirmation(command(reschedule,"candidate",mapOf("selection" to rs)),hr);assertEquals("confirmed",schedules.row(original,hr)["state"])
            assertNull(RescheduleCleanup.previous(RecruitmentDb.db(),schedules.row(original,hr)+("parentAppointmentId" to original)),"An unconfirmed reschedule must not claim the old appointment is retired")
            assertEquals(0,count("hr_meeting_task","appointment_id=? and operation='cancel'",listOf(original)))
            assertEquals("upsert",CalendarSync.info(RecruitmentDb.db(),original)?.get("action"))
            val rid=JobRules.positiveId(reschedule["id"]);val revision=plans.row(rid)["revision"]
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_schedule_proposal",rid,mapOf("expiresAt" to RecruitmentDb.now().minusMinutes(1)),RecruitmentDb.system)}
            assertEquals(409,assertFailsWith<ZZException>{plans.confirmStaff(mapOf("id" to rid,"expectedRevision" to revision,"selections" to listOf(rs)),hr)}.code);assertEquals("confirmed",schedules.row(original,hr)["state"])
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_schedule_proposal",rid,mapOf("expiresAt" to RecruitmentDb.now().plusHours(1)),RecruitmentDb.system)}
            plans.registerConfirmation(command(plans.row(rid),"staff",mapOf("selections" to listOf(rs))),hr);val rescheduledAppointmentId=assertBooked(reschedule);assertEquals("replaced",schedules.row(original,hr)["state"])
            val newAppointment=schedules.row(rescheduledAppointmentId,hr)
            assertNull(RescheduleCleanup.previous(RecruitmentDb.db(),newAppointment+("applicationRecordId" to a2)),"Previous arrangement summaries cannot cross application boundaries")
            assertNull(newAppointment["meetingUrl"]);assertEquals("unprepared",newAppointment["meetingState"])
            assertEquals(0,count("hr_meeting_task","appointment_id=?",listOf(rescheduledAppointmentId)),"New meeting generation still needs the HR command")
            assertNull(CalendarSync.info(RecruitmentDb.db(),rescheduledAppointmentId),"Rescheduling cannot send the new calendar before HR approval")
            assertEquals(0,count("hr_notification_task","appointment_id=? and event_type='meeting_ready'",listOf(rescheduledAppointmentId)))
            assertEquals(0,count("hr_notification_task","appointment_id=? and state in ('pending','blocked','running','retry_wait')",listOf(original)))
            val oldCalendar=CalendarSync.info(RecruitmentDb.db(),original)!!
            assertEquals("cancel",oldCalendar["action"]);assertEquals("pending",oldCalendar["state"])
            val cancellation=RecruitmentDb.query("select id,provider,provider_context::text as provider_context,external_meeting_id from hr_meeting_task where appointment_id=? and operation='cancel'",listOf(original)).single()
            assertEquals("wecom",cancellation["provider"]);assertEquals("synthetic-old-meeting",cancellation["externalMeetingId"])
            assertEquals("synthetic-original-app",RecruitmentDb.jsonMap(cancellation["providerContext"])["connectionId"])
            assertEquals("cancelled",RecruitmentDb.row(RecruitmentDb.db(),"hr_meeting_task",oldMeetingTask,"id,send_state")["sendState"])
            assertEquals("pending",RescheduleCleanup.previous(RecruitmentDb.db(),newAppointment)?.get("meetingState"))
            RecruitmentDb.tx{db->schedules.cancelTasks(db,original,hr)}
            assertEquals(1,count("hr_meeting_task","appointment_id=? and operation='cancel'",listOf(original)),"Repeated cleanup must not duplicate external cancellation")
            val provider=object:WecomMeetings(Solon.context().getBean(PlatformWecom::class.java)){
                override fun call(operation:String,task:Map<String,Any?>,appointment:Map<String,Any?>):Map<String,Any?> {
                    assertEquals("cancel",operation);assertEquals(original.toString(),task["appointmentId"].toString())
                    assertEquals("synthetic-old-meeting",task["externalMeetingId"])
                    return mapOf("errcode" to 0)
                }
            }
            TencentMeetings(apps,schedules,provider).runOnce()
            assertEquals("cancelled",RescheduleCleanup.previous(RecruitmentDb.db(),newAppointment)?.get("meetingState"))
            assertEquals("pending",RescheduleCleanup.previous(RecruitmentDb.db(),newAppointment)?.get("calendarState"),"Meeting cancellation does not imply calendar cancellation")
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_calendar_sync",JobRules.positiveId(oldCalendar["id"]),mapOf("state" to "unknown"),hr)}
            assertEquals("unknown",RescheduleCleanup.previous(RecruitmentDb.db(),newAppointment)?.get("calendarState"))
            assertEquals(409,assertFailsWith<ZZException>{plans.choose(mapOf("id" to p["id"],"expectedRevision" to first["revision"],"optionId" to option["id"]),c)}.code,"A replay must not report a replaced appointment as active")
            assertEquals(409,assertFailsWith<ZZException>{plans.registerConfirmation(staffCommand,hr)}.code)
            // Digital confirmation has the candidate participant but the real HR audit actor; no transient invitation.
            val (digitalApp,digitalCandidate)=application();val digitalStart=start.plusDays(13)
            val digital=plans.digitalOffer(mapOf("applicationId" to digitalApp,"expectedRevision" to 1,"slots" to listOf(mapOf("startAt" to digitalStart.toString()+"Z","endAt" to digitalStart.plusMinutes(30).toString()+"Z"))),hr)
            val digitalOption=options(digital).single();val digitalInput=command(digital,"candidate",mapOf("optionId" to digitalOption["id"]))
            assertEquals(400,assertFailsWith<ZZException>{plans.registerConfirmation(command(digital,"both",mapOf("optionId" to digitalOption["id"])),hr)}.code)
            val digitalBooked=plans.registerConfirmation(digitalInput,hr);val digitalId=JobRules.positiveId(digitalBooked["appointmentId"])
            assertEquals("confirmed",schedules.row(digitalId,hr)["state"]);assertEquals(true,plans.registerConfirmation(digitalInput,hr)["duplicate"])
            val participant=RecruitmentDb.query("select participant_id,confirmed,founder,actor_type from hr_appointment_participant where appointment_id=? and kind='candidate'",listOf(digitalId)).single()
            assertEquals(digitalCandidate.id.toString(),participant["participantId"]);assertEquals(true,participant["confirmed"]);assertEquals(hr.id.toString(),participant["founder"]);assertEquals("employee",participant["actorType"])
            assertEquals(1,count("hr_ai_execution","interview_id=? and kind='questions'",listOf(JobRules.positiveId(schedules.row(digitalId,hr)["interviewId"]))))
            assertEquals(0,count("hr_notification_task","appointment_id=? and event_type='invitation'",listOf(digitalId)))
            // The shared digital reservation path also accepts an exact end/start boundary.
            val (adjacentDigitalApp,_)=application()
            val adjacentDigitalStart=digitalStart.plusMinutes(30)
            val adjacentDigital=plans.digitalOffer(mapOf("applicationId" to adjacentDigitalApp,"expectedRevision" to 1,"slots" to listOf(mapOf("startAt" to adjacentDigitalStart.toString()+"Z","endAt" to adjacentDigitalStart.plusMinutes(30).toString()+"Z"))),hr)
            val adjacentDigitalOption=options(adjacentDigital).single()
            val adjacentDigitalResult=plans.registerConfirmation(command(adjacentDigital,"candidate",mapOf("optionId" to adjacentDigitalOption["id"])),hr)
            assertEquals("booked",adjacentDigitalResult["state"])
            assertEquals(0,schedules.row(JobRules.positiveId(adjacentDigitalResult["appointmentId"]),hr)["bufferMinutes"])
            // Cancelled/expired proposals cannot be revived; new quotas do not revoke issued work.
            val (endApp,_)=application();val end=proposal(endApp);plans.cancel(mapOf("id" to end["id"],"expectedRevision" to 1,"reason" to "合成取消"),hr)
            assertEquals(409,assertFailsWith<ZZException>{plans.registerConfirmation(command(plans.row(JobRules.positiveId(end["id"])),"both",mapOf("selection" to selection(end))),hr)}.code)
            val (quotaApp,_)=application();val quota=proposal(quotaApp)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_interviewer",profileId!!,mapOf("weeklyLimit" to 1),RecruitmentDb.system)}
            // New matching is blocked by the quota, while HR can complete the issued task.
            assertTrue(slotService.calculate(RecruitmentDb.db(),apps.owned(RecruitmentDb.db(),quotaApp,hr),profileId!!,RecruitmentDb.instant(quota["rangeStart"]),RecruitmentDb.instant(quota["rangeEnd"])).isEmpty())
            plans.registerConfirmation(command(quota,"both",mapOf("selection" to selection(quota))),hr)
            assertBooked(quota)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_interviewer",profileId!!,mapOf("weeklyLimit" to 30),RecruitmentDb.system)}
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
