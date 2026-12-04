package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class MeetingDispatchDatabaseTest {
    @Test fun `generated meetings wait for explicit HR approval and concurrency cannot double dispatch`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test","--hr.interviewer.allow-root-fixture=true"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        val isolated=IsolatedRecruitmentFixture()
        try {
            val user=getSysDb().selects("select id,name from zz_user where code=?",configs{params("root")}).getRow(0)
            val hr=RecruitmentDb.Actor(user.getLong("id"),user["name"].toString(),"employee")
            val interviewerId=RecruitmentDb.id()
            val jobs=Solon.context().getBean(JobRepository::class.java);val apps=Solon.context().getBean(ApplicationService::class.java)
            val schedules=Solon.context().getBean(SchedulingService::class.java);val meetings=Solon.context().getBean(TencentMeetings::class.java)
            val dispatch=Solon.context().getBean(MeetingDispatch::class.java)
            val category=RecruitmentDb.query("select id from hr_job_category where tenant_id=? and application_id=? and parent_id is not null and status='enabled' order by id limit 1",RecruitmentDb.scope).single()["id"]
            val job=jobs.save(mapOf("jobCode" to "DISPATCH_${System.currentTimeMillis()}","title" to "会议发送合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "验证会议生成与确认发送事务","requirements" to "仅合成资料","categoryId" to category,"firstInterviewMode" to "human"),JobAccess.Actor(hr.id,hr.name))
            val jid=JobRules.positiveId(job["id"]);jobs.publish(jid,1,JobAccess.Actor(hr.id,hr.name))
            val version=RecruitmentDb.query("select published_version_id from hr_job where id=?",listOf(jid)).single()["publishedVersionId"]
            val appId=RecruitmentDb.tx{db->
                val cid=RecruitmentDb.id();val candidate=RecruitmentDb.Actor(cid,"合成应聘者（非真人）","candidate")
                RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to "19"+cid.toString().takeLast(9),"name" to candidate.name,"profile" to "{}","status" to "active","revision" to 1),candidate,cid)
                val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "meeting-synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),candidate)
                val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to cid,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成资料","confirmed" to true),candidate)
                RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to cid,"jobId" to jid,"jobVersionId" to JobRules.positiveId(version),"resumeVersionId" to resume,"state" to "interview_scheduled","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("job" to mapOf("title" to "合成岗位"),"profile" to mapOf("name" to candidate.name)))),candidate)
            }
            val app=apps.managed(RecruitmentDb.db(),appId,hr)
            // Request, approve and execute after the confirmed start, but before the confirmed end.
            val start=RecruitmentDb.now().minusMinutes(5).withNano(0)
            val appointmentId=RecruitmentDb.tx{db->
                val id=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to appId,"candidateId" to JobRules.positiveId(app["candidateId"]),"roundNo" to 1,"mode" to "human","state" to "confirmed","revision" to 1,"startAt" to start,"endAt" to start.plusMinutes(30),"expiresAt" to start,"meetingState" to "unprepared"),hr)
                RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to id,"kind" to "employee","participantId" to interviewerId,"confirmed" to true),hr)
                CalendarSync.enqueue(db,id,hr);id
            }
            assertTrue(RecruitmentDb.query("select id from hr_calendar_sync where appointment_id=?",listOf(appointmentId)).isEmpty(),"Time confirmation alone cannot invite")
            val requested=meetings.request(mapOf("id" to appointmentId,"expectedRevision" to 1),hr)
            assertEquals("blocked",requested["state"])
            val taskId=JobRules.positiveId(requested["id"])
            // Synthetic create receipt + detail; exercise real result binding, without calling any provider.
            RecruitmentDb.tx{db->
                RecruitmentDb.update(db,"hr_meeting_task",taskId,mapOf("state" to "running","externalMeetingId" to "synthetic_123","providerContext" to RecruitmentDb.encode(mapOf("connectionId" to "synthetic","calendarAudience" to "organizer","organizerEmployeeId" to hr.id.toString(),"organizerUserid" to "synthetic-hr","organizerName" to hr.name,"adminEmployeeId" to interviewerId.toString(),"adminUserid" to "synthetic-interviewer"))),hr)
                val task=RecruitmentDb.row(db,"hr_meeting_task",taskId,MeetingDispatch.COLUMNS,true)
                meetings.bindWecom(db,task,mapOf("meetingid" to "synthetic_123","title" to "面试 ${task["requestMarker"]}","meeting_start" to start.toEpochSecond(java.time.ZoneOffset.UTC),"meeting_duration" to 1800,"meeting_link" to "https://work.weixin.qq.com/webapp/tm/SYNTHETIC_NO_REAL_MEETING"))
            }
            assertEquals("auto_ready",schedules.row(appointmentId,hr)["meetingState"])
            assertTrue(RecruitmentDb.query("select id from hr_notification_task where appointment_id=?",listOf(appointmentId)).isEmpty(),"Generation cannot enqueue notifications")
            assertTrue(RecruitmentDb.query("select id from hr_calendar_sync where appointment_id=?",listOf(appointmentId)).isEmpty(),"Generation cannot enqueue a calendar invitation")
            // Even an already queued reminder cannot bypass the HR gate in the real worker.
            RecruitmentDb.tx{db->schedules.notify(db,app,appointmentId,1,"reminder_60",interviewerId,"employee",start.minusHours(1),hr)}
            val reminder=RecruitmentDb.query("select id,application_record_id,appointment_id,appointment_revision,event_type,recipient_kind,recipient_id,channel,state,payload::text as payload,attempts from hr_notification_task where appointment_id=? and channel='wecom' and event_type='reminder_60'",listOf(appointmentId)).single()
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_notification_task",JobRules.positiveId(reminder["id"]),mapOf("state" to "running","attempts" to 1),hr)}
            Solon.context().getBean(RecruitmentWorker::class.java).notice(reminder)
            val held=RecruitmentDb.row(RecruitmentDb.db(),"hr_notification_task",JobRules.positiveId(reminder["id"]),"id,state,error_code")
            assertEquals("blocked",held["state"]);assertEquals("MEETING_SEND_NOT_CONFIRMED",held["errorCode"])
            assertFailsWith<ZZException>{schedules.meeting(mapOf("id" to appointmentId,"expectedRevision" to 1,"meetingUrl" to "https://wemeet.qq.com/w/SYNTHETIC_OVERRIDE","verified" to true),hr)}
            val preview=mapOf("calendarPurpose" to "hr_reminder","calendarRecipient" to mapOf("employeeId" to hr.id.toString(),"employeeName" to hr.name,"member" to "synthetic-hr"),"calendar" to CalendarSync.reminderBody(mapOf("id" to appointmentId),schedules.row(appointmentId,hr)+mapOf("snapshot" to RecruitmentDb.jsonMap(app["snapshot"])),"synthetic-hr","https://example.invalid/#/recruitment/appointments"),"jobId" to jid.toString(),"employeeId" to interviewerId.toString(),"employeeName" to "合成面试官","member" to "synthetic-member","meetingUrl" to schedules.row(appointmentId,hr)["meetingUrl"],"message" to "合成通知，不发送真实消息","connectionId" to "synthetic","appId" to "synthetic")
            RecruitmentDb.tx{db->
                RecruitmentDb.update(db,"hr_meeting_task",taskId,mapOf("previewPayload" to RecruitmentDb.encode(preview),"revision" to 2),hr)
                // Simulate a historic event created before the link existed; approval must update it at the same appointment revision.
                RecruitmentDb.insert(db,"hr_calendar_sync",mapOf("appointmentId" to appointmentId,"desiredRevision" to 1,"syncedRevision" to 1,"action" to "upsert","state" to "synced","externalId" to "synthetic-original-calendar"),hr)
            }
            fun confirm(current:Map<String,Any?> = preview,revision:Int=2,actor:RecruitmentDb.Actor=hr)=RecruitmentDb.tx{db->
                val appointment=schedules.row(appointmentId,actor,db,true)
                val task=RecruitmentDb.row(db,"hr_meeting_task",taskId,MeetingDispatch.COLUMNS,true)
                dispatch.confirmInside(db,mapOf("id" to taskId,"expectedRevision" to 1,"previewRevision" to revision),actor,appointment,task,app,current)
            }
            assertFailsWith<ZZException>{confirm(revision=1)}
            assertFailsWith<ZZException>{confirm(preview+("employeeId" to "another-recipient"))}
            assertFailsWith<ZZException>{confirm(preview+("calendarRecipient" to mapOf("employeeId" to "another-hr")))}
            // Exact button authorization belongs to the Dataset; the service rejects invalid employee identities.
            assertFailsWith<ZZException>{confirm(actor=RecruitmentDb.Actor(0,"无效员工身份","employee"))}
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_appointment",appointmentId,mapOf("endAt" to RecruitmentDb.now().minusSeconds(1)),hr)}
            assertTrue(assertFailsWith<ZZException>{confirm()}.message.orEmpty().contains("结束时间"))
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_appointment",appointmentId,mapOf("endAt" to start.plusMinutes(30)),hr)}
            assertNull(RecruitmentDb.row(RecruitmentDb.db(),"hr_meeting_task",taskId,MeetingDispatch.COLUMNS)["sendConfirmedAt"])
            val executor=Executors.newFixedThreadPool(2);val begin=CountDownLatch(1)
            try{
                val results=(1..2).map{executor.submit<Map<String,Any?>>{begin.await();confirm()}}
                begin.countDown();val sent=results.map{it.get(30,TimeUnit.SECONDS)}
                assertEquals(1,sent.count{it["duplicate"]==false});assertEquals(1,sent.count{it["duplicate"]==true})
            }finally{executor.shutdownNow()}
            val notices=RecruitmentDb.query("select id,recipient_id,channel,state,payload::text as payload from hr_notification_task where appointment_id=? and event_type='meeting_ready'",listOf(appointmentId))
            assertEquals(setOf("wecom","in_app"),notices.map{it["channel"]}.toSet());assertEquals(2,notices.size)
            assertTrue(notices.all{it["recipientId"].toString()==interviewerId.toString()},"The arranging HR receives only a calendar reminder, not interviewer notifications")
            val approved=RecruitmentDb.row(RecruitmentDb.db(),"hr_meeting_task",taskId,MeetingDispatch.COLUMNS)
            val approvedContent=RecruitmentDb.jsonMap(approved["previewPayload"])
            assertEquals(hr.id.toString(),RecruitmentDb.jsonMap(approvedContent["calendarRecipient"])["employeeId"])
            assertEquals(listOf(mapOf("userid" to "synthetic-hr")),RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(approvedContent["calendar"])["schedule"])["attendees"])
            assertTrue(notices.all{it["state"]=="pending"&&RecruitmentDb.jsonMap(it["payload"])["meetingTaskId"]==taskId.toString()})
            val calendar=RecruitmentDb.query("select state,external_id,desired_revision,desired_dispatch_id from hr_calendar_sync where appointment_id=?",listOf(appointmentId)).single()
            assertEquals("pending",calendar["state"]);assertEquals("synthetic-original-calendar",calendar["externalId"])
            assertEquals("1",calendar["desiredRevision"].toString());assertEquals(taskId.toString(),calendar["desiredDispatchId"])
            assertEquals(true,confirm()["duplicate"])
            // A successful CREATE followed by failed detail lookup retains the receipt and never repeats CREATE.
            val recoverStart=start
            val recoveryAppointment=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to appId,"candidateId" to JobRules.positiveId(app["candidateId"]),"roundNo" to 2,"mode" to "human","state" to "confirmed","revision" to 1,"startAt" to recoverStart,"endAt" to recoverStart.plusMinutes(30),"expiresAt" to recoverStart,"meetingState" to "pending","meetingProvider" to "wecom"),hr)}
            val recoveryTask=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_meeting_task",mapOf("appointmentId" to recoveryAppointment,"appointmentRevision" to 1,"operation" to "create","provider" to "wecom","state" to "pending","requestMarker" to "HR-recovery","providerContext" to "{}"),hr)}
            var creates=0;var details=0;var mismatch=false
            val stub=object:WecomMeetings(Solon.context().getBean(PlatformWecom::class.java)){
                override fun call(operation:String,task:Map<String,Any?>,appointment:Map<String,Any?>):Map<String,Any?> {
                    assertEquals(recoveryTask.toString(),task["id"].toString(),"Only the synthetic task may reach the provider stub")
                    if(operation=="create"){creates++;return mapOf("errcode" to 0,"meetingid" to "synthetic_recovery")}
                    assertEquals("get_info",operation);details++
                    if(details==1)throw java.io.IOException("synthetic detail timeout")
                    val content=MeetingContent.expected(task)
                    return mapOf("errcode" to 0,"title" to if(mismatch)"另一个会议"else content["title"],"description" to content["description"],"meeting_start" to WecomMeetingWindows.expected(appointment,task).start,"meeting_duration" to WecomMeetingWindows.expected(appointment,task).duration,"meeting_link" to "https://work.weixin.qq.com/webapp/tm/SYNTHETIC_RECOVERY")
                }
            }
            val recovery= TencentMeetings(apps,schedules,stub)
            recovery.runOnce()
            val unknown=RecruitmentDb.row(RecruitmentDb.db(),"hr_meeting_task",recoveryTask,MeetingDispatch.COLUMNS)
            assertEquals("unknown",unknown["state"]);assertEquals("synthetic_recovery",unknown["externalMeetingId"])
            assertTrue(RecruitmentDb.jsonMap(unknown["providerContext"]).containsKey("meetingWindow"),"The exact request window survives detail failure for reconciliation")
            assertFailsWith<ZZException>{recovery.request(mapOf("id" to recoveryAppointment,"expectedRevision" to 1),hr)}
            assertEquals(true,(recovery.info(recoveryAppointment)?.get("autoRecovery") as Map<*,*>)["active"])
            assertFalse(recovery.recoveryDue(recoveryTask),"Backoff prevents immediate repeated GETs")
            recovery.runOnce(recoveryTask)
            assertEquals(1,details)
            // A crashed GET releases its expired lease into the same read-only recovery path.
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_meeting_task",recoveryTask,mapOf("state" to "running","leaseUntil" to RecruitmentDb.now().minusSeconds(1)),hr)}
            recovery.runOnce(recoveryTask)
            assertEquals("unknown",RecruitmentDb.row(RecruitmentDb.db(),"hr_meeting_task",recoveryTask,"id,state")["state"])
            assertFalse(recovery.recoveryDue(recoveryTask));assertEquals(1,details)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_meeting_task",recoveryTask,mapOf("leaseUntil" to RecruitmentDb.now().minusSeconds(1)),hr)}
            val recoverers=Executors.newFixedThreadPool(2);val recoverBegin=CountDownLatch(1)
            try{
                val results=(1..2).map{recoverers.submit{recoverBegin.await();recovery.runOnce(recoveryTask)}}
                recoverBegin.countDown();results.forEach{it.get(30,TimeUnit.SECONDS)}
            }finally{recoverers.shutdownNow()}
            assertEquals(1,creates);assertEquals(2,details)
            assertEquals("auto_ready",schedules.row(recoveryAppointment,hr)["meetingState"])
            assertEquals(false,(recovery.info(recoveryAppointment)?.get("autoRecovery") as Map<*,*>)["active"])
            assertTrue(RecruitmentDb.query("select id from hr_notification_task where appointment_id=?",listOf(recoveryAppointment)).isEmpty())
            assertTrue(RecruitmentDb.query("select id from hr_calendar_sync where appointment_id=?",listOf(recoveryAppointment)).isEmpty())
            assertTrue(recovery.info(recoveryAppointment)?.get("title").toString().contains("第2轮面试"))
            // A mismatch is final for automatic GET, rather than an infinite poll/retry loop.
            mismatch=true
            RecruitmentDb.tx{db->
                RecruitmentDb.update(db,"hr_appointment",recoveryAppointment,mapOf("meetingUrl" to null,"meetingState" to "unknown"),hr)
                RecruitmentDb.update(db,"hr_meeting_task",recoveryTask,mapOf("state" to "unknown","leaseUntil" to null),hr)
            }
            recovery.runOnce(recoveryTask)
            assertEquals(false,(recovery.info(recoveryAppointment)?.get("autoRecovery") as Map<*,*>)["active"])
            recovery.runOnce(recoveryTask)
            assertEquals(1,creates);assertEquals(3,details)
            // Unknown without a receipt must never be selected for automatic re-creation.
            val missingAppointment=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to appId,"candidateId" to JobRules.positiveId(app["candidateId"]),"roundNo" to 3,"mode" to "human","state" to "confirmed","revision" to 1,"startAt" to start,"endAt" to start.plusMinutes(30),"expiresAt" to start,"meetingState" to "unknown","meetingProvider" to "wecom"),hr)}
            val missingReceipt=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_meeting_task",mapOf("appointmentId" to missingAppointment,"appointmentRevision" to 1,"operation" to "create","provider" to "wecom","state" to "unknown","requestMarker" to "HR-missing-receipt","providerContext" to "{}"),hr)}
            recovery.runOnce(missingReceipt)
            assertEquals("unknown",RecruitmentDb.row(RecruitmentDb.db(),"hr_meeting_task",missingReceipt,"id,state")["state"])
            assertEquals(1,creates);assertEquals(3,details)
            val expiredAppointment=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to appId,"candidateId" to JobRules.positiveId(app["candidateId"]),"roundNo" to 3,"mode" to "human","state" to "confirmed","revision" to 1,"startAt" to start,"endAt" to RecruitmentDb.now().minusSeconds(1),"expiresAt" to start,"meetingState" to "unprepared"),hr)}
            assertEquals("历史会议只能手动粘贴会议链接",assertFailsWith<ZZException>{meetings.request(mapOf("id" to expiredAppointment,"expectedRevision" to 1),hr)}.message)
            val expiredTask=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_meeting_task",mapOf("appointmentId" to expiredAppointment,"appointmentRevision" to 1,"operation" to "create","provider" to "wecom","state" to "pending","requestMarker" to "HR-expired","providerContext" to "{}"),hr)}
            recovery.runOnce()
            assertEquals("cancelled",RecruitmentDb.row(RecruitmentDb.db(),"hr_meeting_task",expiredTask,"id,state")["state"])
            assertEquals(1,creates,"The expired queued task must never call the provider")
            assertEquals(1,RecruitmentDb.query("select id from hr_audit where entity_type='meeting_dispatch' and entity_id=?",listOf(taskId)).size)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_appointment",appointmentId,mapOf("state" to "cancelled","revision" to 2),hr);schedules.cancelTasks(db,appointmentId,hr)}
            assertFailsWith<ZZException>{confirm()}
            val cancellation=RecruitmentDb.query("select provider,external_meeting_id,provider_context::text as provider_context from hr_meeting_task where appointment_id=? and operation='cancel'",listOf(appointmentId)).single()
            assertEquals("wecom",cancellation["provider"]);assertEquals("synthetic_123",cancellation["externalMeetingId"])
            val cancelContext=RecruitmentDb.jsonMap(cancellation["providerContext"])
            assertEquals(interviewerId.toString(),cancelContext["adminEmployeeId"])
            assertEquals(hr.id.toString(),cancelContext["organizerEmployeeId"])
            assertTrue(RecruitmentDb.query("select state from hr_notification_task where appointment_id=?",listOf(appointmentId)).all{it["state"]=="cancelled"})
            assertEquals("cancel",RecruitmentDb.query("select action from hr_calendar_sync where appointment_id=?",listOf(appointmentId)).single()["action"])
        }finally{try{isolated.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}}
    }
}
