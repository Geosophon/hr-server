package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.hr.job.JobRepository
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.noear.solon.Solon
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.anyline.util.ConfigTable
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Callable
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class RecruitmentFlowDatabaseTest {
    @Test fun `synthetic recruitment snapshots records reservations evaluation and reminders close the internal loop`(){
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--solon.env=test"))
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        val apps=Solon.context().getBean(ApplicationService::class.java);val mgmt=Solon.context().getBean(RecruitmentService::class.java);val schedule=Solon.context().getBean(SchedulingService::class.java);val interview=Solon.context().getBean(InterviewService::class.java);val worker=Solon.context().getBean(RecruitmentWorker::class.java);val jobs=Solon.context().getBean(JobRepository::class.java)
        val user=getSysDb().selects("select id,name from zz_user where code=?",configs{params("root")}).getRow(0);val root=RecruitmentDb.Actor(user.getLong("id"),user["name"].toString(),"employee")
        val createdApps=mutableListOf<Long>();var jobId:Long?=null
        try {
            val department=jobs.departments().first();val code="HR_PHASE_IT_"+System.currentTimeMillis()
            val job=jobs.save(mapOf("jobCode" to code,"title" to "一期流程合成测试（非真实招聘）","departmentId" to department["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "非真实测试地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "仅验证内部流程，不是真实招聘","requirements" to "不接受真实资料","sortOrder" to 999),JobAccess.Actor(root.id,root.name));jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(root.id,root.name))
            fun candidate(label:String):RecruitmentDb.Actor=RecruitmentDb.tx{db->val id=RecruitmentDb.id();val actor=RecruitmentDb.Actor(id,label,"candidate");RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to ("19"+id.toString().takeLast(9)),"name" to label,"profile" to "{}","revision" to 1,"status" to "active"),actor,id);actor}
            val privacy=Solon.context().getBean(PrivacyService::class.java)
            val people=listOf(candidate("一期合成A（非真人）"),candidate("一期合成B（非真人）"))
            people.forEach{person->RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_consent",mapOf("candidateId" to person.id,"policyId" to JobRules.positiveId(privacy.current("privacy")?.get("id")),"purpose" to "recruitment","accepted" to true),person)}}
            val request=privacy.request(mapOf("requestType" to "data_access","reason" to "合成资料查阅测试"),people[0]) as Map<*,*>
            assertEquals(request["id"],(privacy.request(mapOf("requestType" to "data_access","reason" to "重复合成请求"),people[0]) as Map<*,*>)["id"])
            assertFalse(RecruitmentDb.encode(privacy.candidateHistory(people[1])).contains(request["id"].toString()))
            privacy.respond(mapOf("id" to request["id"],"expectedRevision" to 1,"state" to "responded","response" to "合成请求已答复，未删除任何文件"),root)
            assertFails{privacy.respond(mapOf("id" to request["id"],"expectedRevision" to 2,"state" to "responded","response" to "不应覆盖"),root)}
            val appIds=people.mapIndexed{index,person->
                apps.saveProfile(mapOf("profile" to mapOf("name" to person.name,"education" to "bachelor","major" to "软件工程","studentType" to "campus","graduationYear" to 2026,"summary" to "所有内容均为合成测试"),"expectedRevision" to 1),person)
                val asset=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to person.id,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 12L,"sha256" to "0".repeat(64),"status" to "validated"),person)}
                val resume=apps.saveResume(mapOf("assetId" to asset.toString(),"resumeText" to "虚构简历：验证版本和招聘流程","confirmed" to true),person)
                if(index==0)assertFails{apps.saveResume(mapOf("assetId" to asset.toString(),"confirmed" to true),people[1])}
                val input=mapOf("jobId" to jobId.toString(),"resumeVersionId" to resume["id"],"idempotencyKey" to UUID.randomUUID().toString(),"confirmed" to true)
                val result=apps.apply(input,person);assertEquals(true,apps.apply(input,person)["duplicate"])
                assertFails{apps.apply(input+("idempotencyKey" to UUID.randomUUID().toString()),person)}
                val id=JobRules.positiveId(result["id"]);createdApps.add(id);mgmt.screen(mapOf("id" to id.toString(),"expectedRevision" to 1,"decision" to "pass","reason" to "合成流程测试，不作真实人员判断"),root);id
            }
            assertFails{apps.candidateDetail(appIds[0],people[1])}
            val now=RecruitmentDb.now();val slot=schedule.availability(mapOf("jobId" to jobId.toString(),"purpose" to "first","startAt" to now.plusMinutes(3).toString()+"Z","endAt" to now.plusMinutes(23).toString()+"Z"),root) as Map<*,*>
            schedule.pick(mapOf("applicationId" to appIds[0].toString(),"availabilityId" to slot["id"],"expectedRevision" to 2),people[0])
            val firstBooking=interview.current(appIds[0],people[0]);val firstAppt=RecruitmentDb.query("select id,revision from hr_appointment where interview_id=? and state='confirmed'",listOf(JobRules.positiveId(firstBooking["id"]))).first()
            assertFails{schedule.noShow(mapOf("id" to firstAppt["id"],"expectedRevision" to firstAppt["revision"],"reason" to "合成未来时段不应标为未参加","verified" to true),root)}
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_appointment",JobRules.positiveId(firstAppt["id"]),mapOf("startAt" to RecruitmentDb.now().minusMinutes(40),"endAt" to RecruitmentDb.now().minusMinutes(20)),RecruitmentDb.system)}
            schedule.noShow(mapOf("id" to firstAppt["id"],"expectedRevision" to firstAppt["revision"],"reason" to "合成时间边界核查，非真实未参加记录","verified" to true),root)
            assertEquals("no_show",schedule.row(JobRules.positiveId(firstAppt["id"]),root)["state"])
            assertEquals("cancelled",interview.row(JobRules.positiveId(firstBooking["id"]),root)["state"])
            val waiting=apps.owned(RecruitmentDb.db(),appIds[0],root)
            schedule.pick(mapOf("applicationId" to appIds[0].toString(),"availabilityId" to slot["id"],"expectedRevision" to waiting["revision"]),people[0])
            assertFails{schedule.pick(mapOf("applicationId" to appIds[1].toString(),"availabilityId" to slot["id"],"expectedRevision" to 2),people[1])}
            fun finishFirst(index:Int){
                if(index==1)schedule.pick(mapOf("applicationId" to appIds[index].toString(),"availabilityId" to slot["id"],"expectedRevision" to 2),people[index])
                var record=interview.current(appIds[index],people[index]);val iid=JobRules.positiveId(record["id"])
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_interview",iid,mapOf("testOnly" to true),RecruitmentDb.system)}
                mgmt.prepareQuestions(mapOf("id" to iid.toString(),"expectedRevision" to 1,"questionsText" to "请说明测试项目职责","reason" to "人工准备合成题目，仅用于协议测试"),root)
                record=interview.current(appIds[index],people[index]);val started=interview.begin(record,mapOf("expectedRevision" to 2,"accepted" to true,"captureVersion" to privacy.current("capture")?.get("id"),"deviceId" to "synthetic-device-$index"),people[index])
                assertFails{interview.transcript(mapOf("id" to iid.toString(),"lease" to started["lease"],"events" to listOf(mapOf("speaker" to "digital"))),people[index])}
                val events=listOf(mapOf("eventId" to "q1","sequence" to 1,"revision" to 1,"speaker" to "digital","text" to "这是合成问题","startMs" to 0,"endMs" to 100,"final" to true),mapOf("eventId" to "a1","sequence" to 2,"revision" to 1,"speaker" to "candidate","text" to "这是合成回答","startMs" to 100,"endMs" to 200,"final" to true))
                val finish=mapOf("interviewId" to iid.toString(),"sourceRevision" to 3,"events" to events,"ended" to true,"expectedSeq" to 2)
                val callbackSecret=UUID.randomUUID().toString()+UUID.randomUUID().toString()
                Solon.cfg().put("hr.media.callback-key",callbackSecret)
                try {
                    val body=RecruitmentDb.encode(mapOf("interviewProvider.events" to finish));val timestamp=java.time.Instant.now().epochSecond;val client=java.net.http.HttpClient.newHttpClient()
                    fun callback(signature:String,time:Long=timestamp):java.net.http.HttpResponse<String>{val request=java.net.http.HttpRequest.newBuilder(java.net.URI("http://127.0.0.1:38084/hr/hr-server-test/hr/service/interviewProvider/events")).header("Content-Type","application/json").header("X-HR-Timestamp",time.toString()).header("X-HR-Signature",signature).POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build();return client.send(request,java.net.http.HttpResponse.BodyHandlers.ofString())}
                    assertEquals(401,callback("invalid-test-signature").statusCode())
                    val old=timestamp-600;assertEquals(401,callback(com.zz.platform.sd.hr.security.ProviderEventsAuth.sign(callbackSecret,old,body),old).statusCode())
                    val signature=com.zz.platform.sd.hr.security.ProviderEventsAuth.sign(callbackSecret,timestamp,body)
                    val accepted=callback(signature);assertEquals(200,accepted.statusCode());assertEquals("200",RecruitmentDb.jsonMap(accepted.body())["code"].toString())
                    assertTrue(callback(signature).body().contains("duplicate"))
                } finally {Solon.cfg().put("hr.media.callback-key","")}

                assertEquals(2,(interview.detail(iid,root)["transcript"] as List<*>).size)
                mgmt.review(mapOf("id" to iid.toString(),"expectedRevision" to 3,"decision" to "pass","reason" to "合成测试记录人工复核，不代表真实面试或能力判断"),root)
            }
            finishFirst(0);finishFirst(1)
            val start=now.plusMinutes(45);val end=start.plusMinutes(45)
            val pool=Executors.newFixedThreadPool(2)
            val results=try{pool.invokeAll(appIds.map{id->Callable{runCatching{schedule.propose(mapOf("applicationId" to id.toString(),"employeeId" to root.id.toString(),"startAt" to start.toString()+"Z","endAt" to end.toString()+"Z","note" to "非真实会议测试"),root)}}}).map{it.get()}}finally{pool.shutdownNow()}
            assertEquals(1,results.count{it.isSuccess});assertEquals(1,results.count{it.isFailure})
            val index=results.indexOfFirst{it.isSuccess};val appt=results[index].getOrThrow() as Map<*,*>;var appointmentId=JobRules.positiveId(appt["id"])
            schedule.confirm(mapOf("id" to appointmentId.toString(),"expectedRevision" to 1),root)
            schedule.confirm(mapOf("id" to appointmentId.toString(),"expectedRevision" to 2),people[index])
            assertEquals("confirmed",schedule.row(appointmentId,root)["state"])
            val originalAppointment=appointmentId
            val changedStart=now.plusMinutes(110)
            val proposed=schedule.reschedule(mapOf("id" to originalAppointment.toString(),"expectedRevision" to 3,"startAt" to changedStart.toString()+"Z","endAt" to changedStart.plusMinutes(45).toString()+"Z","note" to "合成改期测试"),root) as Map<*,*>
            assertEquals("confirmed",schedule.row(originalAppointment,root)["state"])
            assertFails{schedule.reschedule(mapOf("id" to originalAppointment.toString(),"expectedRevision" to 3,"startAt" to changedStart.plusHours(3).toString()+"Z","endAt" to changedStart.plusHours(3).plusMinutes(45).toString()+"Z"),root)}
            schedule.cancel(mapOf("id" to proposed["id"],"expectedRevision" to 1,"reason" to "合成候选人拒绝新时段，旧安排保留"),people[index])
            assertEquals("confirmed",schedule.row(originalAppointment,root)["state"])
            val replacement=schedule.reschedule(mapOf("id" to originalAppointment.toString(),"expectedRevision" to 3,"startAt" to changedStart.toString()+"Z","endAt" to changedStart.plusMinutes(45).toString()+"Z","note" to "合成双方确认改期"),root) as Map<*,*>
            appointmentId=JobRules.positiveId(replacement["id"])
            schedule.confirm(mapOf("id" to appointmentId.toString(),"expectedRevision" to 1),root)
            schedule.confirm(mapOf("id" to appointmentId.toString(),"expectedRevision" to 2),people[index])
            assertEquals("replaced",schedule.row(originalAppointment,root)["state"])
            assertTrue(RecruitmentDb.query("select state from hr_notification_task where appointment_id=?",listOf(originalAppointment)).all{it["state"]=="cancelled"})
            schedule.meeting(mapOf("id" to appointmentId.toString(),"expectedRevision" to 3,"meetingUrl" to "https://meeting.tencent.com/dm/SYNTHETIC_NO_REAL_MEETING","verified" to true),root)
            val oldTasks=RecruitmentDb.query("select state from hr_notification_task where appointment_id=? and appointment_revision=3",listOf(appointmentId));assertTrue(oldTasks.all{it["state"]=="cancelled"})
            assertFails{schedule.complete(mapOf("id" to appointmentId.toString(),"expectedRevision" to 4),root)}
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_appointment",appointmentId,mapOf("startAt" to RecruitmentDb.now().minusMinutes(50),"endAt" to RecruitmentDb.now().minusMinutes(5)),RecruitmentDb.system)}
            schedule.complete(mapOf("id" to appointmentId.toString(),"expectedRevision" to 4),root)
            val evaluation=RecruitmentDb.query("select id,revision from hr_evaluation where appointment_id=?",listOf(appointmentId)).first()
            val eid=JobRules.positiveId(evaluation["id"]);mgmt.evaluate(mapOf("id" to eid.toString(),"expectedRevision" to 1,"score" to 80,"recommendation" to "hire","content" to "合成人工评价，仅验证提交锁定"),root,false)
            mgmt.evaluate(mapOf("id" to eid.toString(),"expectedRevision" to 2,"score" to 80,"recommendation" to "hire","content" to "合成人工评价，仅验证提交锁定"),root,true)
            assertFails{mgmt.evaluate(mapOf("id" to eid.toString(),"expectedRevision" to 3,"score" to 90,"recommendation" to "hire","content" to "不应覆盖"),root,false)}
            val app=apps.owned(RecruitmentDb.db(),appIds[index],root);assertFails{mgmt.decide(mapOf("id" to appIds[index].toString(),"expectedRevision" to app["revision"],"decision" to "hold","reason" to "合成待议不应锁定为最终结果","published" to true),root)};mgmt.decide(mapOf("id" to appIds[index].toString(),"expectedRevision" to app["revision"],"decision" to "hire","reason" to "非真实录用，仅为状态与通知测试","published" to true),root)
            val expiredSend=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_notification_task",mapOf("applicationRecordId" to appIds[index],"eventType" to "test_expired_lease","recipientKind" to "candidate","recipientId" to people[index].id,"channel" to "sms","state" to "running","leaseUntil" to RecruitmentDb.now().minusSeconds(1),"availableAt" to RecruitmentDb.now().minusSeconds(2),"dedupeKey" to "synthetic-expired-send:"+UUID.randomUUID(),"payload" to "{}"),RecruitmentDb.system)}
            repeat(10){if(RecruitmentDb.row(RecruitmentDb.db(),"hr_notification_task",expiredSend,"state")["state"]=="running")worker.runOnce()}
            assertEquals("unknown",RecruitmentDb.row(RecruitmentDb.db(),"hr_notification_task",expiredSend,"state")["state"])
            assertFails{mgmt.taskRetry(mapOf("id" to expiredSend.toString()),root)}
            mgmt.reconcileTask(mapOf("id" to expiredSend.toString(),"outcome" to "not_accepted","reason" to "仅验证合成任务对账，此任务没有实际外发，非真实渠道核查。"),root)
            assertEquals("failed",RecruitmentDb.row(RecruitmentDb.db(),"hr_notification_task",expiredSend,"state")["state"])
            mgmt.taskRetry(mapOf("id" to expiredSend.toString()),root)
            assertEquals("pending",RecruitmentDb.row(RecruitmentDb.db(),"hr_notification_task",expiredSend,"state")["state"])
            assertEquals("offer_pending",apps.candidateDetail(appIds[index],people[index])["state"])
            assertTrue(RecruitmentDb.query("select id from hr_application_event where application_record_id=? and to_state='hired'",listOf(appIds[index])).isEmpty(),"Internal approval must not imply candidate acceptance")
            val ai=RecruitmentDb.query("select state from hr_ai_execution where application_record_id=?",listOf(appIds[index]));assertFalse(ai.any{it["state"]=="succeeded"})
            assertTrue(RecruitmentDb.query("select state from hr_notification_task where channel in ('sms','wecom') and application_record_id=?",listOf(appIds[index])).none{it["state"] in setOf("succeeded","accepted")})
            val dashboard=mgmt.dashboard(root) as Map<*,*>;val funnel=dashboard["funnel"] as List<Map<String,Any?>>
            val submitted=funnel.first()["count"].toString().toLong();assertTrue(submitted>=2);assertTrue(funnel.first{it["key"]=="firstPassed"}["count"].toString().toLong()>=2);assertTrue(funnel.all{it["count"].toString().toLong()<=submitted})
            Solon.cfg().put("hr.recruitment.enabled","false")
            try{val client=java.net.http.HttpClient.newHttpClient();val request=java.net.http.HttpRequest.newBuilder(java.net.URI("http://127.0.0.1:38084/hr/hr-server-test/hr/h5/candidateAuth/wechatUrl")).header("Content-Type","application/json").POST(java.net.http.HttpRequest.BodyPublishers.ofString("{}" )).build();val maintenance=client.send(request,java.net.http.HttpResponse.BodyHandlers.ofString());assertEquals(503,maintenance.statusCode());assertTrue(maintenance.body().contains("维护"))}finally{Solon.cfg().put("hr.recruitment.enabled","true")}
        }finally{
            for(id in createdApps){val row=apps.owned(RecruitmentDb.db(),id,root);if(row["state"] !in RecruitmentRules.terminal)mgmt.close(mapOf("id" to id.toString(),"expectedRevision" to row["revision"],"reason" to "合成测试结束清理"),root)}
            jobId?.let{val row=jobs.detail(it);if(row["status"]=="published")jobs.close(it,row["revision"].toString().toInt(),JobAccess.Actor(root.id,root.name))}
            Solon.stopBlock()
        }
    }
}
