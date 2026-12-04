package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.interviewer.*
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
class InterviewParticipantDatabaseTest {
    @Test fun `confirmed personnel changes and independent evaluations preserve task notification and result boundaries`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38143","--dubbo.protocol.port=22343","--solon.env=test","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.mail-capture.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.livekit.enabled=false","--hr.rtcTranscription.enabled=false","--hr.wechat.message.enabled=false","--hr.interviewer.allow-root-fixture=true"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        var fixture:IsolatedRecruitmentFixture?=null
        try {
            fixture=IsolatedRecruitmentFixture()
            val user=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root' and status=1").single()
            val hr=RecruitmentDb.Actor(JobRules.positiveId(user["id"]),user["name"].toString(),"employee")
            // Synthetic employees are used only in the disposable business schema. No platform users or grants are written.
            val original=RecruitmentDb.Actor(hr.id+810000,"合成原面试官","employee")
            val other=RecruitmentDb.Actor(hr.id+810001,"合成共同面试官","employee")
            val profiles=Solon.context().getBean(InterviewerService::class.java)
            val people=Solon.context().getBean(InterviewParticipantService::class.java)
            val tasks=Solon.context().getBean(ProposalService::class.java)
            val applications=Solon.context().getBean(ApplicationService::class.java)
            val evaluations=Solon.context().getBean(RecruitmentService::class.java)
            val schedules=Solon.context().getBean(SchedulingService::class.java)
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val category=RecruitmentDb.query("select c.id,c.parent_id from hr_job_category c join hr_job_category p on p.id=c.parent_id where c.tenant_id=? and c.application_id=? and c.status='enabled' and p.status='enabled' order by c.id limit 1",RecruitmentDb.scope).single()
            var profile=profiles.save(mapOf("employeeId" to hr.id,"enabled" to true,"weeklyLimit" to 30,"jobIds" to emptyList<Any>(),"windows" to (1..7).map{mapOf("weekday" to it,"start" to "00:00","end" to "24:00")},"exceptions" to emptyList<Any>()),hr)
            RecruitmentDb.tx{db->for(person in listOf(original,other))RecruitmentDb.insert(db,"hr_interviewer",mapOf("employeeId" to person.id,"employeeName" to person.name,"enabled" to true,"weeklyLimit" to 30),hr)}
            val job=jobs.save(mapOf("jobCode" to "TEAM_IT_${UUID.randomUUID().toString().take(8)}","title" to "多人面试合成岗位","departmentId" to jobs.departments().first()["id"],"categoryId" to category["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成岗位职责","requirements" to "仅使用合成数据"),JobAccess.Actor(hr.id,hr.name))
            val jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(hr.id,hr.name));val version=JobRules.positiveId(jobs.detail(jobId)["publishedVersionId"])
            profile=JobTestFixtures.assign(profile,JobRules.positiveId(job["id"]))
            var sequence=0L
            fun create(members:List<RecruitmentDb.Actor>,past:Boolean=false):Pair<Long,Long> =RecruitmentDb.tx{db->
                val candidate=RecruitmentDb.id();RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to "19"+candidate.toString().takeLast(9),"name" to "合成团队候选人","status" to "active","profile" to "{}"),hr,candidate)
                val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate,"kind" to "resume","fileName" to "team-synthetic.txt","storageKey" to UUID.randomUUID().toString(),"mimeType" to "text/plain","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),hr)
                val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidate,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成简历","confirmed" to true),hr)
                val app=RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidate,"jobId" to jobId,"jobVersionId" to version,"resumeVersionId" to resume,"state" to "interview_scheduled","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("job" to mapOf("title" to "合成岗位","categoryId" to category["id"]),"profile" to mapOf("name" to "合成候选人"),"assetId" to asset.toString(),"resumeText" to "合成简历"))),hr)
                val interview=RecruitmentDb.insert(db,"hr_interview",mapOf("applicationRecordId" to app,"candidateId" to candidate,"mode" to "human","roundNo" to 1,"state" to "ready","questions" to "[]"),hr)
                val start=if(past)RecruitmentDb.now().minusDays(++sequence)else RecruitmentDb.now().plusDays(++sequence)
                val aid=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to app,"candidateId" to candidate,"roundNo" to 1,"mode" to "human","interviewId" to interview,"organizerEmployeeId" to hr.id,"startAt" to start,"endAt" to start.plusHours(1),"expiresAt" to start,"state" to "confirmed","revision" to 1,"meetingMode" to "offline","meetingAddress" to "合成地址","meetingState" to "manual_ready"),hr)
                for(person in members)RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to aid,"kind" to "employee","participantId" to person.id,"confirmed" to true),hr)
                RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to aid,"kind" to "candidate","participantId" to candidate,"confirmed" to true),hr)
                RecruitmentDb.update(db,"hr_application",app,mapOf("currentAppointmentId" to aid),hr)
                app to aid
            }
            fun count(event:String)=RecruitmentDb.query("select count(*) as n from hr_notification_task where event_type=?",listOf(event)).single()["n"].toString().toInt()
            fun invite(aid:Long,transfer:Boolean,key:String=UUID.randomUUID().toString()):Map<String,Any?> {
                @Suppress("UNCHECKED_CAST")
                return people.invite(mapOf("appointmentId" to aid,"expectedParticipantRevision" to 1,"requestId" to key)+(if(transfer)mapOf("targetInterviewerId" to profile["id"])else mapOf("interviewerIds" to listOf(profile["id"]))),original,transfer) as Map<String,Any?>
            }
            fun invitation(result:Map<String,Any?>)=JobRules.positiveId((result["invitations"] as List<Map<String,Any?>>).single()["id"])
            fun respond(id:Long,response:String,person:RecruitmentDb.Actor=hr)=people.respond(mapOf("invitationId" to id,"expectedRevision" to 1,"response" to response),person)

            val (app,aid)=create(listOf(original,other));val request=UUID.randomUUID().toString();val first=invite(aid,true,request);val vid=invitation(first)
            // Notification enrichment uses this event's appointment and preserves candidate visibility.
            val notice=mapOf("applicationRecordId" to app,"appointmentId" to aid,"eventType" to "confirmed","payload" to mapOf("title" to "面试安排有更新","text" to "时间已确认。"))
            val staffNotice=NotificationContent.enrich(RecruitmentDb.db(),notice+("recipientKind" to "employee"))
            val staffText=RecruitmentDb.jsonMap(staffNotice["payload"])["text"].toString()
            assertTrue(staffText.contains("合成原面试官"));assertTrue(staffText.contains("合成共同面试官"))
            assertTrue(staffText.contains("\n时间："));assertTrue(staffText.endsWith("方式：线下\n地点：合成地址"))
            val candidateNotice=NotificationContent.enrich(RecruitmentDb.db(),notice+("recipientKind" to "candidate"))
            val candidateText=RecruitmentDb.jsonMap(candidateNotice["payload"])["text"].toString()
            assertTrue(candidateText.contains("人员：合成候选人"));assertFalse(candidateText.contains("面试官"))
            assertEquals(candidateNotice,NotificationContent.enrich(RecruitmentDb.db(),candidateNotice))
            val candidateId=JobRules.positiveId(RecruitmentDb.row(RecruitmentDb.db(),"hr_application",app,"id,candidate_id")["candidateId"])
            val inApp=notice+mapOf("appointmentRevision" to 1,"recipientKind" to "candidate","recipientId" to candidateId,"channel" to "in_app","state" to "running","attempts" to 1,"availableAt" to RecruitmentDb.now(),"dedupeKey" to "notice-layout:$aid","payload" to RecruitmentDb.encode(notice["payload"]))
            val noticeId=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_notification_task",inApp,hr)}
            Solon.context().getBean(RecruitmentWorker::class.java).notice(inApp+mapOf("id" to noticeId,"attempts" to 0))
            val savedNotice=RecruitmentDb.row(RecruitmentDb.db(),"hr_notification_task",noticeId,"id,state,payload::text as payload")
            assertEquals("succeeded",savedNotice["state"])
            assertEquals(candidateText,RecruitmentDb.jsonMap(savedNotice["payload"])["text"])
            assertEquals(first,invite(aid,true,request));assertEquals(2,count(ParticipantNotifications.PREFIX+"invited"));assertEquals(0,count(ParticipantNotifications.PREFIX+"changed"))
            val incoming=tasks.tasks(hr,mapOf("state" to "transfer_pending"))
            val incomingRow=(incoming["rows"] as List<Map<String,Any?>>).single{it["id"].toString()==vid.toString()}
            assertEquals("participant_invitation",incomingRow["recordKind"])
            assertEquals("transfer_pending",incomingRow["phase"])
            assertEquals("pending",(tasks.staffDetail(mapOf("kind" to incomingRow["recordKind"],"id" to vid),hr)["invitation"] as Map<*,*>)["state"])
            assertEquals(1,InterviewerTasks.dashboard(hr.id,RecruitmentDb.now())["personalSummary"].let{(it as Map<*,*>)["pendingConfirmation"]}.toString().toInt())
            assertEquals(false,tasks.staffDetail(mapOf("kind" to "appointment","id" to aid),original)["canChangeParticipants"])
            assertEquals(true,tasks.staffDetail(mapOf("kind" to "appointment","id" to aid),other)["canChangeParticipants"])
            for(transfer in listOf(true,false)){
                val blocked=assertFailsWith<ZZException>{invite(aid,transfer)}
                assertEquals(409,blocked.code);assertTrue(blocked.message.orEmpty().contains("转交待确认"))
            }
            assertEquals(409,assertFailsWith<ZZException>{people.options(mapOf("appointmentId" to aid),original)}.code)
            assertTrue(InterviewParticipantService.active(RecruitmentDb.db(),aid,original.id));assertFalse(InterviewParticipantService.active(RecruitmentDb.db(),aid,hr.id))
            val assets=Solon.context().getBean(AssetService::class.java)
            val pendingDetail=tasks.staffDetail(mapOf("kind" to "participant_invitation","id" to vid),hr)
            assertNotNull(pendingDetail["assetId"]);assertNotNull(pendingDetail["resumeText"])
            assertTrue(pendingDetail.containsKey("ai")&&pendingDetail.containsKey("events")&&pendingDetail.containsKey("interviewRecords"))
            assertNull(pendingDetail["meetingUrl"]);assertNull(pendingDetail["evaluationSummary"])
            assertEquals(403,assertFailsWith<ZZException>{tasks.staffDetail(mapOf("kind" to "participant_invitation","id" to vid),other)}.code)
            val invitationTicket=tasks.staffDownload(mapOf("kind" to "participant_invitation","id" to vid),hr,assets)
            assertNotNull(invitationTicket["ticket"])
            assertEquals(403,assertFailsWith<ZZException>{respond(vid,"accept",other)}.code)
            respond(vid,"accept");respond(vid,"accept")
            assertTrue(InterviewParticipantService.canReadResume(RecruitmentDb.db(),aid,original.id))
            assertNotNull(tasks.staffDownload(mapOf("kind" to "appointment","id" to aid),original,assets)["ticket"])
            assertFalse(InterviewParticipantService.active(RecruitmentDb.db(),aid,original.id));assertTrue(InterviewParticipantService.active(RecruitmentDb.db(),aid,hr.id));assertTrue(InterviewParticipantService.active(RecruitmentDb.db(),aid,other.id))
            assertEquals(2,count(ParticipantNotifications.PREFIX+"changed"))
            assertTrue(RecruitmentDb.query("select recipient_id from hr_notification_task where event_type=?",listOf(ParticipantNotifications.PREFIX+"changed")).all{it["recipientId"].toString()==hr.id.toString()})
            assertEquals("2",CalendarSync.info(RecruitmentDb.db(),aid)?.get("desiredParticipantRevision").toString())
            val receipt=tasks.staffDetail(mapOf("kind" to "appointment","id" to aid),original)
            assertEquals(true,receipt["historicalAssignment"]);assertEquals(true,receipt["readOnly"])
            assertEquals("transferred",receipt["state"]);assertEquals(false,receipt["canChangeParticipants"])
            assertNotNull(receipt["assetId"]);assertNotNull(receipt["resumeText"]);assertNotNull(receipt["job"])
            assertTrue(receipt.containsKey("interviewRecords")&&receipt.containsKey("evaluationSummary"))
            assertNull(receipt["meetingUrl"]);assertNull(receipt["interviewId"])
            for(transfer in listOf(true,false))assertEquals(403,assertFailsWith<ZZException>{invite(aid,transfer)}.code)
            assertEquals(403,assertFailsWith<ZZException>{evaluations.saveEvaluation(mapOf("appointmentId" to aid,"expectedAppointmentRevision" to 1,"content" to "不可写入的历史评价"),original)}.code)
            assertEquals(403,assertFailsWith<ZZException>{tasks.staffDetail(mapOf("kind" to "appointment","id" to aid),original.copy(id=Long.MAX_VALUE))}.code)
            assertTrue((tasks.tasks(original)["rows"] as List<*>).none{(it as Map<*,*>)["id"].toString()==aid.toString()})
            assertTrue((tasks.tasks(original,mapOf("state" to "transferred"))["rows"] as List<*>).isEmpty())
            assertTrue((tasks.tasks(original,mapOf("state" to "transferred","showAll" to 1))["rows"] as List<*>).isNotEmpty())
            val public=RecruitmentDb.encode(applications.candidateDetail(app,RecruitmentDb.Actor(JobRules.positiveId(RecruitmentDb.row(RecruitmentDb.db(),"hr_application",app,"id,candidate_id")["candidateId"]),"合成候选人","candidate")))
            assertFalse(public.contains("合成原面试官"));assertFalse(public.contains("participantInvitations"));assertFalse(public.contains("organizerEmployeeId"))
            assertEquals(0,RecruitmentDb.query("select count(*) as n from hr_notification_task where recipient_kind='candidate' and event_type like 'interview_participant_%'").single()["n"].toString().toInt())

            val (_,declined)=create(listOf(original));val declinedId=invitation(invite(declined,true))
            val declinedTicket=tasks.staffDownload(mapOf("kind" to "participant_invitation","id" to declinedId),hr,assets)["ticket"].toString()
            respond(declinedId,"decline");assertTrue(InterviewParticipantService.active(RecruitmentDb.db(),declined,original.id));assertFalse(InterviewParticipantService.active(RecruitmentDb.db(),declined,hr.id))
            assertNull(tasks.staffDetail(mapOf("kind" to "participant_invitation","id" to declinedId),hr)["assetId"])
            assertEquals(403,assertFailsWith<ZZException>{assets.content(declinedTicket)}.code)
            assertEquals(403,assertFailsWith<ZZException>{tasks.staffDownload(mapOf("kind" to "participant_invitation","id" to declinedId),hr,assets)}.code)
            assertTrue((tasks.tasks(hr,mapOf("state" to "transfer_declined"))["rows"] as List<*>).isEmpty())
            val declinedTransfer=(tasks.tasks(hr,mapOf("state" to "transfer_declined","showAll" to true))["rows"] as List<Map<String,Any?>>).single()
            assertEquals(declinedId.toString(),declinedTransfer["id"].toString());assertEquals("transfer_declined",declinedTransfer["phase"])
            assertEquals(true,tasks.staffDetail(mapOf("kind" to "appointment","id" to declined),original)["canChangeParticipants"])
            val additionId=invitation(invite(declined,false))
            val additionRow=(tasks.tasks(hr,mapOf("state" to "addition_pending"))["rows"] as List<Map<String,Any?>>).single{it["id"].toString()==additionId.toString()}
            assertEquals("participant_invitation",additionRow["recordKind"])
            val additionDetail=tasks.staffDetail(mapOf("kind" to "participant_invitation","id" to additionId),hr)
            assertNotNull(additionDetail["resumeText"]);assertNotNull(additionDetail["assetId"])
            val additionTicket=tasks.staffDownload(mapOf("kind" to "participant_invitation","id" to additionId),hr,assets)["ticket"].toString()
            respond(additionId,"decline")
            assertEquals(403,assertFailsWith<ZZException>{assets.content(additionTicket)}.code)
            assertTrue((tasks.tasks(hr)["rows"] as List<*>).none{(it as Map<*,*>)["id"].toString() in setOf(declinedId.toString(),additionId.toString())})
            assertTrue((tasks.tasks(hr,mapOf("state" to "addition_declined"))["rows"] as List<*>).isEmpty())
            val declinedAddition=(tasks.tasks(hr,mapOf("state" to "addition_declined","showAll" to 1))["rows"] as List<Map<String,Any?>>).single()
            assertEquals(additionId.toString(),declinedAddition["id"].toString());assertEquals("addition_declined",declinedAddition["phase"])
            val historyPage=tasks.tasks(hr,mapOf("showAll" to 1,"pageSize" to 1,"state" to "transfer_declined"))
            assertEquals("1",historyPage["total"].toString());assertEquals(1,(historyPage["rows"] as List<*>).size)
            assertTrue((tasks.tasks(hr,mapOf("showAll" to 0))["rows"] as List<*>).none{(it as Map<*,*>)["id"].toString() in setOf(declinedId.toString(),additionId.toString())})
            val (_,withdrawn)=create(listOf(original));val withdrawnId=invitation(invite(withdrawn,true));people.respond(mapOf("invitationId" to withdrawnId,"expectedRevision" to 1),original,true);assertFailsWith<ZZException>{respond(withdrawnId,"accept")}
            assertEquals(true,tasks.staffDetail(mapOf("kind" to "appointment","id" to withdrawn),original)["canChangeParticipants"])
            assertTrue((invite(withdrawn,true)["invitations"] as List<*>).isNotEmpty())
            val (_,stale)=create(listOf(original));val staleId=invitation(invite(stale,false));RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_appointment",stale,mapOf("state" to "cancelled"),hr)};assertFailsWith<ZZException>{respond(staleId,"accept")};people.expireDue();assertEquals("expired",RecruitmentDb.row(RecruitmentDb.db(),InterviewParticipantService.TABLE,staleId,"id,state")["state"])

            fun submit(aid:Long,person:RecruitmentDb.Actor,score:Any?,recommendation:String="hire") {
                val a=schedules.row(aid,person);val full=EvaluationTemplate.factors.keys.associateWith{"合成面试依据"}+("jobResponsibilities" to "合成岗位职责")
                val previous=RecruitmentDb.query("select id,revision from hr_evaluation where tenant_id=? and application_id=? and appointment_id=? and employee_id=?",RecruitmentDb.scope+listOf(aid,person.id)).firstOrNull()
                evaluations.completeEvaluation(mapOf("appointmentId" to aid,"expectedAppointmentRevision" to a["revision"],"score" to score,"recommendation" to recommendation,"content" to "合成综合评价","evaluationDetails" to full)+(previous?.let{mapOf("id" to it["id"],"expectedRevision" to it["revision"])}?:emptyMap()),person)
            }
            val (teamApp,team)=create(listOf(original,other),true)
            evaluations.saveEvaluation(mapOf("appointmentId" to team,"expectedAppointmentRevision" to 1,"content" to "未提交内部草稿"),other)
            assertFalse(RecruitmentDb.encode(evaluations.detail(teamApp,hr)).contains("未提交内部草稿"))
            assertFailsWith<ZZException>{submit(team,original,null)}
            submit(team,original,8.2)
            assertEquals("interview_evaluation",RecruitmentDb.row(RecruitmentDb.db(),"hr_application",teamApp,"id,state")["state"])
            assertEquals(0,RecruitmentDb.query("select count(*) as n from hr_interview_result where appointment_id=?",listOf(team)).single()["n"].toString().toInt())
            assertTrue((InterviewEvaluationSummary.detail(RecruitmentDb.db(),team,other.id)["evaluations"] as List<*>).isEmpty())
            submit(team,other,7.8)
            assertEquals(80.0,RecruitmentDb.query("select score from hr_interview_result where appointment_id=?",listOf(team)).single()["score"].toString().toDouble())
            assertEquals(2,(InterviewEvaluationSummary.detail(RecruitmentDb.db(),team,other.id)["evaluations"] as List<*>).size)
            assertEquals("interview_passed",RecruitmentDb.row(RecruitmentDb.db(),"hr_application",teamApp,"id,state")["state"])

            val (splitApp,split)=create(listOf(original,other),true);submit(split,original,8.2,"hire");submit(split,other,7.8,"next_round")
            val summary=InterviewEvaluationSummary.detail(RecruitmentDb.db(),split);assertEquals("awaiting_conclusion",summary["state"])
            assertEquals("interview_evaluation",RecruitmentDb.row(RecruitmentDb.db(),"hr_application",splitApp,"id,state")["state"])
            val config=javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.appointments.json").use{RecruitmentDb.json.readTree(it)}
            val listColumns=config["joins"]["cols"].joinToString(","){it.asText()}
            val listJoins=config["joins"]["joins"].joinToString(" "){it["type"].asText()+" join "+it["table"].asText()+" "+it["alias"].asText()+" on "+it["conditions"].asText()}
            val listed=RecruitmentDb.query("select $listColumns from hr_interview_schedule t1 $listJoins where t1.id=?",listOf(split)).single()
            assertEquals(80.0,listed["score"].toString().toDouble());assertEquals("结论待HR确认",listed["interviewResult"])
            val command=mapOf("appointmentId" to split,"summaryId" to summary["summaryId"],"expectedRevision" to summary["revision"],"conclusion" to "next_round","reason" to "HR核查合成分歧后安排下一轮")
            evaluations.confirmTeamConclusion(command,hr)
            assertFailsWith<ZZException>{evaluations.confirmTeamConclusion(command,hr)}
            assertEquals("waiting_interview",RecruitmentDb.row(RecruitmentDb.db(),"hr_application",splitApp,"id,state")["state"])
            assertEquals(1,RecruitmentDb.query("select count(*) as n from hr_interview_result where appointment_id=?",listOf(split)).single()["n"].toString().toInt())
            val (_,parallel)=create(listOf(original,other,hr),true);submit(parallel,original,8.2)
            val ready=CountDownLatch(2);val start=CountDownLatch(1);val pool=Executors.newFixedThreadPool(2)
            try {
                val results=listOf(other to 7.8,hr to 9.0).map{(person,score)->pool.submit<Boolean>{ready.countDown();check(start.await(10,TimeUnit.SECONDS));submit(parallel,person,score);true}}
                assertTrue(ready.await(10,TimeUnit.SECONDS));start.countDown();results.forEach{assertTrue(it.get(30,TimeUnit.SECONDS))}
            }finally{pool.shutdownNow()}
            val published=RecruitmentDb.query("select score from hr_interview_result where appointment_id=?",listOf(parallel))
            assertEquals(1,published.size);assertEquals(83.0,published.single()["score"].toString().toDouble())
        } finally {fixture?.close();redis?.shutdown();Solon.stop()}
    }
}
