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
class ProposalDatabaseTest {
    @Test fun `continuous ranges custom duration and issued candidate confirmations are transactional`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--solon.env=test","--hr.interviewer.allow-root-fixture=true"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        val isolated=IsolatedRecruitmentFixture()
        val people=Solon.context().getBean(InterviewerService::class.java);val proposals=Solon.context().getBean(ProposalService::class.java);val jobs=Solon.context().getBean(JobRepository::class.java)
        val apps=Solon.context().getBean(ApplicationService::class.java);val schedules=Solon.context().getBean(SchedulingService::class.java);val management=Solon.context().getBean(RecruitmentService::class.java);val interviews=Solon.context().getBean(InterviewService::class.java)
        val user=getSysDb().selects("select id,name from zz_user where code=?",configs{params("root")}).getRow(0);val root=RecruitmentDb.Actor(user.getLong("id"),user["name"].toString(),"employee")
        val created=mutableListOf<Long>();var jobId:Long?=null;var profileId:Long?=null
        val staff=root
        try {
            // Existing test-only root mechanism; no platform account, role or membership changes.
            // Reuse only a disabled profile with explicit synthetic audit proof, or create when absent.
            val rootProfiles=RecruitmentDb.query("select id,enabled,revision from hr_interviewer where tenant_id=? and application_id=? and employee_id=?",RecruitmentDb.scope+root.id)
            val old=rootProfiles.singleOrNull()?.also{row->
                assertEquals(false,row["enabled"],"Never replace active preferences")
                assertTrue(RecruitmentDb.query("select id from hr_audit where tenant_id=? and application_id=? and entity_type='interviewer' and entity_id=? and operation='archive_synthetic_preferences'",RecruitmentDb.scope+JobRules.positiveId(row["id"])).isNotEmpty(),"Never replace non-synthetic preferences")
            }
            val category=RecruitmentDb.query("select c.id,c.parent_id from hr_job_category c join hr_job_category p on p.id=c.parent_id where c.tenant_id=? and c.application_id=? and c.status='enabled' and p.status='enabled' order by p.sort_order,c.sort_order limit 1",RecruitmentDb.scope).single()
            val windows=(1..7).map{mapOf("weekday" to it,"start" to "09:00","end" to "18:00")}
            var profile=people.save((old?.let{mapOf("id" to it["id"],"expectedRevision" to it["revision"])}?:emptyMap())+mapOf("employeeId" to staff.id,"enabled" to true,"weeklyLimit" to 1,"jobIds" to emptyList<Any>(),"windows" to windows,"exceptions" to emptyList<Any>()),root);profileId=JobRules.positiveId(profile["id"])
            val department=jobs.departments().first();val stamp=System.currentTimeMillis()
            val job=jobs.save(mapOf("jobCode" to "PROP_$stamp","title" to "多时段合成岗位（非真实招聘）","departmentId" to department["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "只验证排期，不招真实人员","requirements" to "只使用合成资料","categoryId" to category["id"],"interviewDurationMinutes" to 30,"firstInterviewMode" to "human"),JobAccess.Actor(root.id,root.name));val jid=JobRules.positiveId(job["id"]);jobId=jid;jobs.publish(jid,1,JobAccess.Actor(root.id,root.name))
            profile=JobTestFixtures.assign(profile,JobRules.positiveId(job["id"]))
            val version=RecruitmentDb.query("select published_version_id from hr_job where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+jid).single()["publishedVersionId"]
            val start=ScheduleMath.midnight(ScheduleMath.week(RecruitmentDb.now()).plusDays(21));val until=start.plusDays(1)
            val actors=mutableListOf<RecruitmentDb.Actor>();val planIds=mutableListOf<Long>();val optionIds=mutableListOf<Long>()
            repeat(2){index->
                val actor=RecruitmentDb.tx{db->val cid=RecruitmentDb.id();val actor=RecruitmentDb.Actor(cid,"排期合成$index（非真人）","candidate");RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to "19"+cid.toString().takeLast(9),"name" to actor.name,"profile" to "{}","status" to "active","revision" to 1),actor,cid);actor};actors+=actor
                val appId=RecruitmentDb.tx{db->val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to actor.id,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),actor)
                    val profileData=mapOf("name" to actor.name,"education" to "bachelor","studentType" to "campus","major" to "计算机","graduationYear" to 2026)
                    val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to actor.id,"assetId" to asset,"versionNo" to 1,"profile" to RecruitmentDb.encode(profileData),"resumeText" to "合成简历，不含真实人员","confirmed" to true),actor)
                    RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to actor.id,"jobId" to jid,"jobVersionId" to JobRules.positiveId(version),"resumeVersionId" to resume,"state" to "waiting_second","revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("job" to jobs.publicDetail(mapOf("id" to jid)),"profile" to profileData,"assetId" to asset.toString(),"resumeText" to "合成简历"))),actor)}
                created+=appId
                val revision=apps.owned(RecruitmentDb.db(),appId,actor)["revision"]
                val plan=proposals.offer(mapOf("applicationId" to appId,"expectedRevision" to revision,"interviewerId" to profileId,"interviewerRevision" to profile["revision"],"from" to start.toString()+"Z","to" to until.toString()+"Z","reason" to "合成排期测试，不是真实邀约"),root);val pid=JobRules.positiveId(plan["id"]);planIds+=pid
                val invitation=RecruitmentDb.query("select recipient_id,state from hr_notification_task where application_record_id=? and event_type='proposal_staff' and channel='wecom'",listOf(appId)).single()
                assertEquals(staff.id.toString(),invitation["recipientId"])
                assertEquals("pending",invitation["state"])
                assertTrue(proposals.candidateOptions(appId,actor).isEmpty(),"Candidate cannot choose before staff confirms")
                val reminderInput = mapOf("id" to pid, "kind" to "proposal")
                val staffReminder = if (index == 0) {
                    val preview = AppointmentReminder.preview(reminderInput, root)
                    assertEquals("待面试官确认时间", preview["stage"])
                    assertTrue(preview["text"].toString().contains("请确认本次面试可用时间"))
                    val send = reminderInput + mapOf("token" to preview["token"], "requestKey" to UUID.randomUUID().toString(), "text" to "请在今天回复合成排期。")
                    assertEquals(1, AppointmentReminder.send(send, root)["recipientCount"])
                    assertEquals(1, AppointmentReminder.send(send, root)["recipientCount"])
                    assertEquals(409, assertFailsWith<ZZException> { AppointmentReminder.send(send + ("text" to "不同内容"), root) }.code)
                    val notices = RecruitmentDb.query("select id,application_record_id,proposal_id,proposal_revision,event_type,recipient_kind,recipient_id,channel,payload::text as payload from hr_notification_task where proposal_id=? and event_type=?", listOf(pid, AppointmentReminder.EVENT))
                    assertEquals(setOf("in_app", "wecom"), notices.map { it["channel"] }.toSet())
                    assertEquals(2, notices.size)
                    assertTrue(notices.all { it["recipientId"] == staff.id.toString() && it["recipientKind"] == "employee" })
                    assertTrue(notices.all { AppointmentReminder.validate(RecruitmentDb.db(), it) == null })
                    assertEquals("请在今天回复合成排期。", RecruitmentDb.jsonMap(notices.first()["payload"])["text"])
                    send to notices.first()
                } else null
                val offered=plan["options"] as List<Map<String,Any?>>
                assertEquals(1,offered.size,"A whole free day is one range, not dozens of overlapping appointments")
                assertEquals(start.plusHours(9),RecruitmentDb.instant(offered.single()["startAt"]))
                assertEquals(start.plusHours(18),RecruitmentDb.instant(offered.single()["endAt"]))
                if(index==0) {
                    // Previously generated pending plans are merged without changing confirmed choices.
                    RecruitmentDb.tx{db->
                        RecruitmentDb.execute(db,"delete from hr_schedule_option where tenant_id=? and application_id=? and proposal_id=?",RecruitmentDb.scope+pid)
                        repeat(35){n->val begin=start.plusHours(9).plusMinutes(n*15L);RecruitmentDb.insert(db,"hr_schedule_option",mapOf("proposalId" to pid,"startAt" to begin,"endAt" to begin.plusMinutes(30),"staffState" to "offered"),root)}
                    }
                    assertEquals(1,(proposals.detail(pid,staff,true)["availableRanges"] as List<*>).size)
                }
                val proposedStart=start.plusHours(9L+index).plusMinutes(7)
                val duration=if(index==0)35 else 60
                val addedStart=start.plusDays(2).plusHours(20L+index)
                val selections=listOf(mapOf("startAt" to proposedStart.toString()+"Z","durationMinutes" to duration),mapOf("startAt" to start.plusHours(16).toString()+"Z","durationMinutes" to 30),mapOf("startAt" to addedStart.toString()+"Z","durationMinutes" to duration))
                assertEquals(409,assertFailsWith<ZZException>{proposals.choose(mapOf("id" to pid,"expectedRevision" to 1,"optionId" to offered.single()["id"]),actor)}.code)
                if(index==0)assertEquals(403,assertFailsWith<ZZException>{proposals.confirmStaff(mapOf("id" to pid,"expectedRevision" to 1,"selections" to selections),RecruitmentDb.Actor(staff.id+1,"未分配身份","employee"))}.code)
                if(index==0)assertEquals(400,assertFailsWith<ZZException>{proposals.confirmStaff(mapOf("id" to pid,"expectedRevision" to 1,"selections" to listOf(mapOf("startAt" to proposedStart.toString()+"Z","durationMinutes" to 0))),staff)}.code)
                if(index==0)assertEquals(400,assertFailsWith<ZZException>{proposals.confirmStaff(mapOf("id" to pid,"expectedRevision" to 1,"selections" to listOf(selections[0],mapOf("startAt" to proposedStart.plusMinutes(1).toString()+"Z","durationMinutes" to 30))),staff)}.code)
                if(index==0)assertEquals(400,assertFailsWith<ZZException>{proposals.confirmStaff(mapOf("id" to pid,"expectedRevision" to 1,"selections" to selections+selections),staff)}.code)
                proposals.confirmStaff(mapOf("id" to pid,"expectedRevision" to 1,"selections" to selections),staff)
                if (staffReminder != null) {
                    assertEquals("cancelled", AppointmentReminder.validate(RecruitmentDb.db(), staffReminder.second)?.state)
                    assertEquals(409, assertFailsWith<ZZException> {
                        AppointmentReminder.send(staffReminder.first + ("requestKey" to UUID.randomUUID().toString()), root)
                    }.code)
                    assertEquals(409, assertFailsWith<ZZException> { AppointmentReminder.preview(reminderInput, root) }.code)
                    assertTrue(RecruitmentDb.query("select id from hr_notification_task where proposal_id=? and event_type=? and recipient_kind='candidate'", listOf(pid, AppointmentReminder.EVENT)).isEmpty())
                }
                val receipt=RecruitmentDb.query("select recipient_id,payload::text as payload from hr_notification_task where application_record_id=? and event_type=?",listOf(appId,InterviewNotifications.STAFF_CONFIRMED)).single()
                assertEquals(root.id.toString(),receipt["recipientId"],"The original organizer receives the staff confirmation")
                assertEquals(pid.toString(),RecruitmentDb.jsonMap(receipt["payload"])["sourceId"])

                val accepted=proposals.candidateOptions(appId,actor).single()["options"] as List<Map<String,Any?>>
                assertEquals(3,accepted.size)
                assertEquals(listOf(mapOf("startAt" to addedStart.toString()+"Z","endAt" to addedStart.plusMinutes(duration.toLong()).toString()+"Z")),RecruitmentDb.jsonMap(proposals.row(pid)["confirmationDetails"])["staffAddedSlots"])
                val regular=accepted.single{RecruitmentDb.instant(it["startAt"])==proposedStart}
                assertEquals(proposedStart.plusMinutes(duration.toLong()),RecruitmentDb.instant(regular["endAt"]))
                val chosen=accepted.single{RecruitmentDb.instant(it["startAt"])==addedStart}
                assertEquals(addedStart.plusMinutes(duration.toLong()),RecruitmentDb.instant(chosen["endAt"]))
                optionIds+=JobRules.positiveId(chosen["id"])

            }
            val booked=proposals.choose(mapOf("id" to planIds[0],"expectedRevision" to 2,"optionId" to optionIds[0]),actors[0])
            assertEquals("confirmed",booked["state"])
            val appointment=schedules.row(JobRules.positiveId(booked["appointmentId"]),root)
            assertEquals(start.plusDays(2).plusHours(20),RecruitmentDb.instant(appointment["startAt"]))
            assertEquals(35,java.time.Duration.between(RecruitmentDb.instant(appointment["startAt"]),RecruitmentDb.instant(appointment["endAt"])).toMinutes().toInt())
            assertEquals(true,proposals.choose(mapOf("id" to planIds[0],"expectedRevision" to 2,"optionId" to optionIds[0]),actors[0])["duplicate"])
            assertEquals("confirmed",proposals.choose(mapOf("id" to planIds[1],"expectedRevision" to 2,"optionId" to optionIds[1]),actors[1])["state"],"Already issued non-conflicting tasks are not revoked by the matching quota")
            val receipts=RecruitmentDb.query("select id,application_record_id,event_type,recipient_kind,recipient_id,channel,payload::text as payload from hr_notification_task where application_record_id=? and event_type in (?,?)",listOf(created[0],InterviewNotifications.STAFF_CONFIRMED,InterviewNotifications.BOOKED))
            assertEquals(2,receipts.size,"Booking and repeated candidate selection do not duplicate or cancel the organizer receipts")
            receipts.forEach{task->assertEquals(root.id.toString(),task["recipientId"]);assertNull(InterviewNotifications.validate(RecruitmentDb.db(),task))}


        }finally{
            try{created.forEach{id->RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",id,mapOf("state" to "closed","archived" to true),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_appointment",mapOf("state" to "cancelled"),"application_record_id=? and state in ('confirmed','proposed')",listOf(id),RecruitmentDb.system);CalendarSync.applicationChanged(db,id,RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_calendar_sync",mapOf("state" to "cancelled"),"appointment_id in (select id from hr_appointment where tenant_id=? and application_id=? and application_record_id=?)",RecruitmentDb.scope+id,RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_schedule_proposal",mapOf("state" to "cancelled"),"application_record_id=? and state in ('awaiting_interviewer','awaiting_candidate')",listOf(id),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled"),"application_record_id=? and state in ('pending','running','blocked')",listOf(id),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_ai_execution",mapOf("state" to "cancelled"),"application_record_id=? and state in ('pending','running','blocked')",listOf(id),RecruitmentDb.system)}}
                profileId?.let{id->RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_interviewer",id,mapOf("enabled" to false,"employeeName" to "连续空闲测试（已停用）"),RecruitmentDb.system);RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "interviewer","entityId" to id,"operation" to "archive_synthetic_preferences","reason" to "排期合成测试结束后停用","metadata" to "{}"),RecruitmentDb.system)}}
                jobId?.let{val actor=JobAccess.Actor(root.id,root.name);val closed=jobs.close(it,JobRules.positiveId(jobs.detail(it)["revision"]).toInt(),actor);jobs.delete(it,closed["revision"].toString().toInt(),actor)}
            }finally{try{isolated.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}}
        }
    }
}
