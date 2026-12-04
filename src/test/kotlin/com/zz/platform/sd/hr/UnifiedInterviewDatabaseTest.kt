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
class UnifiedInterviewDatabaseTest {
    @Test fun `three rounds share conclusions and publish only formal results to the owning candidate`() {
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
        val templateApplications=mutableListOf<Long>()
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
            assertEquals(403,assertFailsWith<ZZException>{apps.candidateDetail(aid,RecruitmentDb.Actor(candidate.id+1,"其他人","candidate"))}.code)
            val selection=management.selectApplications(mapOf("keyword" to candidate.name,"state" to "waiting_interview","roundNo" to 1,"page" to 1,"pageSize" to 1),root)
            assertEquals(1,selection["total"].toString().toInt())
            assertEquals(aid.toString(),((selection["rows"] as List<Map<String,Any?>>).single()["id"]).toString())
            val completed=mutableListOf<Long>()
            repeat(2){index->
                val app=apps.owned(RecruitmentDb.db(),aid,root)
                val from=begin.plusDays(index.toLong());val plan=plans.offer(mapOf("applicationId" to aid,"expectedRevision" to app["revision"],"interviewerId" to personId,"interviewerRevision" to profile["revision"],"from" to from.toString()+"Z","to" to from.plusDays(1).toString()+"Z"),root)
                assertTrue(plans.candidateOptions(aid,candidate).isEmpty())
                fun taskPhase(phase:String,kind:String){val list=plans.tasks(root,mapOf("keyword" to candidate.name,"state" to phase,"roundNo" to index+1,"page" to 1,"pageSize" to 1));assertEquals(1,list["total"].toString().toInt());val record=(list["rows"] as List<Map<String,Any?>>).single();assertEquals(kind,record["recordKind"]);assertEquals(phase,record["phase"])}
                taskPhase("awaiting_interviewer","proposal")
                val free=(plan["options"] as List<Map<String,Any?>>).first{java.time.Duration.between(RecruitmentDb.instant(it["startAt"]),RecruitmentDb.instant(it["endAt"])).toMinutes()>=37}
                plans.confirmStaff(mapOf("id" to plan["id"],"expectedRevision" to 1,"selections" to listOf(mapOf("startAt" to RecruitmentDb.instant(free["startAt"]).plusMinutes(7).toString()+"Z","durationMinutes" to 30))),root)
                taskPhase("awaiting_candidate","proposal")
                val option=(plans.candidateOptions(aid,candidate).single()["options"] as List<Map<String,Any?>>).single()
                val booked=plans.choose(mapOf("id" to plan["id"],"expectedRevision" to 2,"optionId" to option["id"]),candidate)
                val appointmentId=JobRules.positiveId(booked["appointmentId"]);completed+=appointmentId
                taskPhase("confirmed","appointment")
                assertEquals(index+1,schedules.row(appointmentId,root)["roundNo"].toString().toInt())
                assertEquals(true,plans.choose(mapOf("id" to plan["id"],"expectedRevision" to 2,"optionId" to option["id"]),candidate)["duplicate"])
                val meeting=meetings.request(mapOf("id" to appointmentId,"expectedRevision" to 1),root);assertEquals("blocked",meeting["state"])
                val meetingLink=if(index==0)"https://wemeet.qq.com/w/SYNTHETIC_NO_REAL_MEETING" else "https://work.weixin.qq.com/webapp/tm/SYNTHETIC_NO_REAL_MEETING"
                val invitation="合成测试邀请（非真实会议）\n会议主题：面试\n点击链接入会：$meetingLink\n会议号：000-000-000"
                schedules.meeting(mapOf("id" to appointmentId,"expectedRevision" to 1,"meetingUrl" to invitation,"verified" to true),root)
                assertEquals(meetingLink,schedules.row(appointmentId,root)["meetingUrl"])
                assertEquals(invitation,schedules.row(appointmentId,root)["meetingInvitation"])
                var appointmentRevision=2
                if(index==1){
                    RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_appointment",appointmentId,mapOf("meetingInvitation" to null),RecruitmentDb.system)}
                    val notices=RecruitmentDb.query("select count(*) as n from hr_notification_task where appointment_id=?",listOf(appointmentId)).single()["n"]
                    val restored=schedules.meeting(mapOf("id" to appointmentId,"expectedRevision" to 2,"meetingUrl" to invitation,"verified" to true),root) as Map<*,*>
                    appointmentRevision=restored["revision"].toString().toInt();assertEquals(3,appointmentRevision)
                    assertEquals(invitation,schedules.row(appointmentId,root)["meetingInvitation"])
                    assertEquals(notices,RecruitmentDb.query("select count(*) as n from hr_notification_task where appointment_id=?",listOf(appointmentId)).single()["n"])
                    assertTrue(RecruitmentDb.query("select appointment_revision from hr_notification_task where appointment_id=? and state in ('pending','blocked','retry_wait','failed','unknown','running')",listOf(appointmentId)).all{it["appointmentRevision"].toString()=="3"})
                    assertEquals(3,(schedules.meeting(mapOf("id" to appointmentId,"expectedRevision" to 3,"meetingUrl" to invitation,"verified" to true),root) as Map<*,*>)["revision"])
                }
                val combined=mapOf<String,Any?>("appointmentId" to appointmentId,"expectedAppointmentRevision" to appointmentRevision,"score" to 8.1,"recommendation" to "next_round","content" to "只验证统一面试结果、轮次和公开状态；不是实际能力评价。")
                if(index==1){
                    assertEquals(409,assertFailsWith<ZZException>{management.completeEvaluation(combined,root)}.code)
                    assertEquals("confirmed",schedules.row(appointmentId,root)["state"])
                }
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_appointment",appointmentId,mapOf("startAt" to RecruitmentDb.now().minusMinutes(40),"endAt" to RecruitmentDb.now().minusMinutes(5)),RecruitmentDb.system)}
                if(index==0){
                    schedules.complete(mapOf("id" to appointmentId,"expectedRevision" to appointmentRevision),root)
                    taskPhase("awaiting_evaluation","appointment")
                    val evaluation=RecruitmentDb.query("select id,revision from hr_evaluation where appointment_id=?",listOf(appointmentId)).single()
                    val input=mapOf("id" to evaluation["id"],"expectedRevision" to 1,"score" to 8.1,"recommendation" to "next_round","content" to "只验证统一面试结果、轮次和公开状态；不是实际能力评价。")
                    management.evaluate(input,root,false)
                    assertEquals("interview_evaluation",apps.owned(RecruitmentDb.db(),aid,root)["state"])
                    management.evaluate(input+("expectedRevision" to 2),root,true)
                    assertFailsWith<ZZException>{management.evaluate(input+("expectedRevision" to 3),root,true)}
                }else{
                    val revision=apps.owned(RecruitmentDb.db(),aid,root)["revision"]
                    assertFailsWith<ZZException>{management.completeEvaluation(combined,RecruitmentDb.Actor(root.id+1,"非分配面试官","employee"))}
                    assertEquals(409,assertFailsWith<ZZException>{management.completeEvaluation(combined+("expectedAppointmentRevision" to appointmentRevision+1),root)}.code)
                    assertEquals(400,assertFailsWith<ZZException>{management.completeEvaluation(combined+("score" to 10.1),root)}.code)
                    assertEquals(400,assertFailsWith<ZZException>{management.completeEvaluation(combined+("score" to 8.12),root)}.code)
                    assertEquals("confirmed",schedules.row(appointmentId,root)["state"])
                    assertEquals(revision,apps.owned(RecruitmentDb.db(),aid,root)["revision"])
                    assertTrue(RecruitmentDb.query("select id from hr_evaluation where appointment_id=?",listOf(appointmentId)).isEmpty())
                    val template=EvaluationTemplate.factors.keys.associateWith{"合成能力依据，仅用于验证"}+mapOf("jobResponsibilities" to "合成入职工作内容","candidateName" to candidate.name,"suggestedLevel" to "T3","suggestedSalaryAmount" to 12000,"suggestedSalaryPeriod" to "monthly","evaluatorName" to "不能信任的客户端姓名")
                    assertFailsWith<ZZException>{management.completeEvaluation(combined+("evaluationDetails" to (template+("jobMatch" to ""))),root)}
                    assertEquals("confirmed",schedules.row(appointmentId,root)["state"])
                    assertTrue(RecruitmentDb.query("select id from hr_evaluation where appointment_id=?",listOf(appointmentId)).isEmpty())
                    management.completeEvaluation(combined+("evaluationDetails" to template),root)
                    val saved=RecruitmentDb.query("select evaluation_details::text as evaluation_details from hr_evaluation where appointment_id=?",listOf(appointmentId)).single()
                    val fields=RecruitmentDb.jsonMap(saved["evaluationDetails"])
                    assertEquals(root.name,fields["evaluatorName"])
                    assertEquals("12000元/月",fields["suggestedSalary"])
                    assertEquals(12000.0,(fields["suggestedSalaryAmount"] as Number).toDouble())
                    assertEquals("monthly",fields["suggestedSalaryPeriod"])
                    assertEquals("T3",fields["suggestedLevel"])
                    val staff=plans.staffDetail(mapOf("kind" to "appointment","id" to appointmentId),root)
                    assertEquals(fields,RecruitmentDb.jsonMap((staff["evaluation"] as Map<*,*>)["evaluationDetails"]))
                    assertEquals("completed",schedules.row(appointmentId,root)["state"])
                    val evaluation=RecruitmentDb.query("select id,state,revision,score from hr_evaluation where appointment_id=?",listOf(appointmentId)).single()
                    assertEquals("submitted",evaluation["state"])
                    assertEquals(81.0,evaluation["score"].toString().toDouble())
                    assertFailsWith<ZZException>{management.completeEvaluation(combined+mapOf("expectedAppointmentRevision" to appointmentRevision+1,"id" to evaluation["id"],"expectedRevision" to evaluation["revision"]),root)}
                }
                taskPhase("evaluated","appointment")
                val evaluationNotice=RecruitmentDb.query("select id,application_record_id,event_type,recipient_kind,recipient_id,channel,payload::text as payload from hr_notification_task where application_record_id=? and event_type=? and recipient_id=? and channel='wecom' order by found_time desc",listOf(aid,InterviewNotifications.EVALUATED,root.id))
                assertEquals(index+1,evaluationNotice.size,"Drafts, rejected requests and duplicate submissions do not add HR notifications")
                assertEquals(root.id.toString(),evaluationNotice.first()["recipientId"])
                assertNull(InterviewNotifications.validate(RecruitmentDb.db(),evaluationNotice.first()))

                val next=apps.candidateDetail(aid,candidate);assertEquals("待${InterviewFlow.name(index+2)}安排",next["stateLabel"])
                assertEquals(index+1,(next["interviewRecords"] as List<*>).size)
            }
            val taskPage1=plans.tasks(root,mapOf("keyword" to candidate.name,"page" to 1,"pageSize" to 1));val taskPage2=plans.tasks(root,mapOf("keyword" to candidate.name,"page" to 2,"pageSize" to 1));assertEquals(2,taskPage1["total"].toString().toInt());assertNotEquals((taskPage1["rows"] as List<Map<String,Any?>>).single()["id"],(taskPage2["rows"] as List<Map<String,Any?>>).single()["id"])
            assertEquals(0,plans.tasks(root,mapOf("keyword" to candidate.name,"state" to "awaiting_candidate"))["total"].toString().toInt())
            assertFailsWith<ZZException>{plans.tasks(root,mapOf("state" to "invented"))}
            val app=apps.owned(RecruitmentDb.db(),aid,root);val start=begin.plusDays(3).plusHours(10)
            val options=listOf(mapOf("startAt" to start.toString()+"Z","endAt" to start.plusMinutes(30).toString()+"Z"),mapOf("startAt" to start.plusHours(2).toString()+"Z","endAt" to start.plusHours(2).plusMinutes(30).toString()+"Z"))
            assertFailsWith<ZZException>{plans.digitalOffer(mapOf("applicationId" to aid,"expectedRevision" to app["revision"],"slots" to options+options),root)}
            val digital=plans.digitalOffer(mapOf("applicationId" to aid,"expectedRevision" to app["revision"],"slots" to options),root)
            assertEquals(3,digital["roundNo"].toString().toInt());assertEquals("digital",digital["mode"])
            assertEquals(2,(plans.candidateOptions(aid,candidate).single()["options"] as List<*>).size)
            val selected=(plans.candidateOptions(aid,candidate).single()["options"] as List<Map<String,Any?>>).first()
            assertEquals(403,assertFailsWith<ZZException>{plans.choose(mapOf("id" to digital["id"],"expectedRevision" to 1,"optionId" to selected["id"]),RecruitmentDb.Actor(candidate.id+1,"非本人","candidate"))}.code)
            val booking=plans.choose(mapOf("id" to digital["id"],"expectedRevision" to 1,"optionId" to selected["id"]),candidate)
            val appt=JobRules.positiveId(booking["appointmentId"])
            RecruitmentDb.tx{db->
                RecruitmentDb.update(db,"hr_appointment",appt,mapOf("state" to "completed"),RecruitmentDb.system)
                val current=apps.owned(db,aid,RecruitmentDb.system,true)
                val appointment=schedules.row(appt,RecruitmentDb.system,db,true)
                // Synthetic scorer completion exercises the same transaction publisher; no external AI/media call.
                val execution=RecruitmentDb.insert(db,"hr_ai_execution",mapOf("applicationRecordId" to aid,"interviewId" to JobRules.positiveId(appointment["interviewId"]),"kind" to "score","state" to "succeeded","sourceRevision" to current["revision"],"payload" to "{}","report" to "{}","idempotencyKey" to UUID.randomUUID().toString(),"availableAt" to RecruitmentDb.now()),RecruitmentDb.system)
                val result=InterviewFlow.publish(db,apps,current,appointment,"ai",execution,"合成数字人结果，不代表真实面试能力",60.0,"reject",RecruitmentDb.system)
                assertEquals(result,InterviewFlow.publish(db,apps,current,appointment,"ai",execution,"合成数字人结果，不代表真实面试能力",60.0,"reject",RecruitmentDb.system))
            }
            val result=apps.candidateDetail(aid,candidate);assertEquals(CandidateProgress.ENDED,result["stateLabel"])
            val records=result["interviewRecords"] as List<Map<String,Any?>>;assertEquals(3,records.size)
            assertEquals(listOf("next_round","next_round","reject"),records.map{it["conclusion"]})
            assertTrue(records.all{"score" !in it&&"content" !in it&&"employeeName" !in it&&"evaluationDetails" !in it&&"recommendation" !in it})
            assertTrue((result["events"] as List<Map<String,Any?>>).any{it["label"]==CandidateProgress.ENDED})
            assertTrue(InterviewFlow.records(RecruitmentDb.db(),aid).all{it["score"]!=null&&it["content"]!=null})
            assertFailsWith<ZZException>{plans.digitalOffer(mapOf("applicationId" to aid,"expectedRevision" to result["revision"],"slots" to options),root)}
            for(recommendation in listOf("hire","reserve","reject")){
                val source=apps.owned(RecruitmentDb.db(),aid,root)
                val templateId=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidate.id,"jobId" to jid,"jobVersionId" to JobRules.positiveId(source["jobVersionId"]),"resumeVersionId" to JobRules.positiveId(source["resumeVersionId"]),"state" to "interview_scheduled","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to source["snapshot"]),candidate)}
                templateApplications+=templateId
                val appointmentId=RecruitmentDb.tx{db->val id=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to templateId,"candidateId" to candidate.id,"roundNo" to 1,"mode" to "human","startAt" to RecruitmentDb.now().minusMinutes(40),"endAt" to RecruitmentDb.now().minusMinutes(10),"expiresAt" to RecruitmentDb.now().plusDays(1),"state" to "confirmed","revision" to 1,"interviewerId" to personId),root);RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to id,"kind" to "employee","participantId" to root.id,"confirmed" to true),root);RecruitmentDb.update(db,"hr_application",templateId,mapOf("currentAppointmentId" to id),root);id}
                val salary=if(recommendation=="reserve")144000 else 12000
                val salaryPeriod=if(recommendation=="reserve")"yearly" else "monthly"
                val fields=EvaluationTemplate.factors.keys.associateWith{"合成验证依据"}+mapOf("jobResponsibilities" to "合成入职职责","suggestedSalaryAmount" to salary,"suggestedSalaryPeriod" to salaryPeriod)
                management.completeEvaluation(mapOf("appointmentId" to appointmentId,"expectedAppointmentRevision" to 1,"recommendation" to recommendation,"content" to "合成表单验证，无真实录用决定","evaluationDetails" to fields),root)
                val current=apps.owned(RecruitmentDb.db(),templateId,root)
                assertEquals(when(recommendation){"hire"->"interview_passed";"reserve"->"decision_pending";else->"closed"},current["state"])
                assertEquals(1,current["currentRoundNo"].toString().toInt())
                val formal=InterviewFlow.records(RecruitmentDb.db(),templateId).single()
                assertNull(formal["score"]);assertEquals(EvaluationTemplate.conclusion(recommendation),formal["conclusion"])
                val notice=RecruitmentDb.query("select id,application_record_id,event_type,recipient_kind,recipient_id,channel,payload::text as payload from hr_notification_task where application_record_id=? and event_type=? and recipient_id=? and channel='wecom'",listOf(templateId,InterviewNotifications.EVALUATED,root.id)).single()
                assertEquals(root.id.toString(),notice["recipientId"])
                assertNull(InterviewNotifications.validate(RecruitmentDb.db(),notice),"HR still receives a rejection evaluation after it closes the application")
                assertEquals("blocked",InterviewNotifications.validate(RecruitmentDb.db(),notice+("recipientId" to RecruitmentDb.id()))?.state)
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",templateId,mapOf("archived" to true),RecruitmentDb.system)}
                assertEquals("cancelled",InterviewNotifications.validate(RecruitmentDb.db(),notice)?.state)
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",templateId,mapOf("archived" to false),RecruitmentDb.system)}

                val savedSalary=RecruitmentDb.jsonMap(formal["evaluationDetails"])
                assertEquals(salary.toDouble(),(savedSalary["suggestedSalaryAmount"] as Number).toDouble())
                assertEquals(salaryPeriod,savedSalary["suggestedSalaryPeriod"])
                assertEquals(if(salaryPeriod=="yearly")"144000元/年" else "12000元/月",savedSalary["suggestedSalary"])
                val public=apps.candidateDetail(templateId,candidate)
                val publicRecord=(public["interviewRecords"] as List<Map<String,Any?>>).single()
                assertFalse(publicRecord.containsKey("evaluationDetails"))
                if(recommendation=="reserve"){
                    assertFalse(current["state"] in RecruitmentRules.terminal)
                    assertEquals("面试已完成，等待后续安排",publicRecord["conclusionLabel"])
                    management.decide(mapOf("id" to templateId,"expectedRevision" to current["revision"],"decision" to "hold","reason" to "合成储备后续决定","published" to false),root)
                    assertEquals("decision_pending",apps.owned(RecruitmentDb.db(),templateId,root)["state"])
                }
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",templateId,mapOf("state" to "closed","archived" to true),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled"),"application_record_id=?",listOf(templateId),RecruitmentDb.system)}
            }
        } finally {
            try {
                for(id in templateApplications)RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",id,mapOf("state" to "closed","archived" to true),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled"),"application_record_id=?",listOf(id),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_appointment",mapOf("state" to "cancelled"),"application_record_id=? and state='confirmed'",listOf(id),RecruitmentDb.system)}
                appId?.let{id->RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",id,mapOf("state" to "closed","archived" to true),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_appointment",mapOf("state" to "cancelled"),"application_record_id=? and state in ('confirmed','proposed')",listOf(id),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_schedule_proposal",mapOf("state" to "cancelled"),"application_record_id=? and state in ('awaiting_interviewer','awaiting_candidate')",listOf(id),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled"),"application_record_id=?",listOf(id),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_ai_execution",mapOf("state" to "cancelled"),"application_record_id=?",listOf(id),RecruitmentDb.system);RecruitmentDb.updateWhere(db,"hr_calendar_sync",mapOf("state" to "cancelled"),"appointment_id in (select id from hr_appointment where application_record_id=?)",listOf(id),RecruitmentDb.system)}}
                personId?.let{id->RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_interviewer",id,mapOf("enabled" to false,"employeeName" to "统一面试合成测试（已停用）"),RecruitmentDb.system);RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "interviewer","entityId" to id,"operation" to "archive_synthetic_preferences","reason" to "合成多轮测试结束","metadata" to "{}"),RecruitmentDb.system)}}
                jobId?.let{val actor=JobAccess.Actor(root.id,root.name);val closed=jobs.close(it,jobs.detail(it)["revision"].toString().toInt(),actor);jobs.delete(it,closed["revision"].toString().toInt(),actor)}
            }finally{try{isolated.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}}
        }
    }
}
