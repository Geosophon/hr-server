package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.interviewer.InterviewerTasks
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.UUID
import kotlin.test.*

/** All business records live in the existing disposable-schema fixture. No notification worker runs. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class EvaluationDraftDatabaseTest {
    @Test fun `saving incomplete evaluations preserves all workflow states until validated submission`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38132","--dubbo.protocol.port=22332","--solon.env=test","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.mail-capture.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.livekit.enabled=false","--hr.rtcTranscription.enabled=false","--hr.wechat.message.enabled=false"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        var fixture:IsolatedRecruitmentFixture?=null
        try {
            fixture=IsolatedRecruitmentFixture()
            val staff=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root' and status=1").single()
            val actor=RecruitmentDb.Actor(JobRules.positiveId(staff["id"]),staff["name"].toString(),"employee")
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val service=Solon.context().getBean(RecruitmentService::class.java)
            val job=jobs.save(mapOf("jobCode" to "DRAFT_IT_${UUID.randomUUID().toString().take(8)}","title" to "评价草稿合成岗位","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成验证","requirements" to "仅使用合成资料"),JobAccess.Actor(actor.id,actor.name))
            val jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(actor.id,actor.name))
            val version=JobRules.positiveId(jobs.detail(jobId)["publishedVersionId"])
            val ids=RecruitmentDb.tx{db->
                val candidate=RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to "19900000132","name" to "草稿合成候选人","status" to "active","revision" to 1,"profile" to "{}"),actor)
                val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate,"kind" to "resume","fileName" to "synthetic.txt","storageKey" to UUID.randomUUID().toString(),"mimeType" to "text/plain","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),actor)
                val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidate,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成简历","confirmed" to true),actor)
                val app=RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidate,"jobId" to jobId,"jobVersionId" to version,"resumeVersionId" to resume,"state" to "interview_scheduled","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to "{}"),actor)
                val interview=RecruitmentDb.insert(db,"hr_interview",mapOf("applicationRecordId" to app,"candidateId" to candidate,"mode" to "human","roundNo" to 1,"state" to "ready","questions" to "[]"),actor)
                val appointment=RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to app,"candidateId" to candidate,"roundNo" to 1,"mode" to "human","interviewId" to interview,"state" to "confirmed","revision" to 1,"startAt" to RecruitmentDb.now().minusHours(2),"endAt" to RecruitmentDb.now().minusHours(1),"expiresAt" to RecruitmentDb.now().plusHours(1)),actor)
                RecruitmentDb.insert(db,"hr_appointment_participant",mapOf("appointmentId" to appointment,"kind" to "employee","participantId" to actor.id,"confirmed" to true),actor)
                RecruitmentDb.update(db,"hr_application",app,mapOf("currentAppointmentId" to appointment),actor)
                listOf(app,appointment,interview)
            }
            val db=RecruitmentDb.db();val (app,appointment,interview)=ids
            fun state(table:String,id:Long)=RecruitmentDb.row(db,table,id,"id,state,revision")
            fun count(table:String)=RecruitmentDb.query("select count(*) as n from $table").single()["n"].toString().toInt()
            fun unchanged(){
                assertEquals("confirmed",state("hr_appointment",appointment)["state"]);assertEquals("1",state("hr_appointment",appointment)["revision"].toString())
                assertEquals("interview_scheduled",state("hr_application",app)["state"]);assertEquals("1",state("hr_application",app)["revision"].toString())
                assertEquals("ready",state("hr_interview",interview)["state"])
                assertEquals(0,count("hr_interview_result"));assertEquals(0,count("hr_notification_task"));assertEquals(0,count("hr_application_event"))
            }
            val base=mapOf<String,Any?>("appointmentId" to appointment,"expectedAppointmentRevision" to 1)
            val reminderInput = mapOf("kind" to "appointment", "id" to appointment)
            assertEquals("待面试官提交评价", AppointmentReminder.preview(reminderInput, actor)["stage"])
            val incomplete=base+mapOf("score" to 0,"evaluationDetails" to mapOf("version" to 1,"communication" to "先记下观察","suggestedSalaryAmount" to 12000),"ccEmployeeIds" to listOf(actor.id.toString()))
            assertFailsWith<ZZException>{service.saveEvaluation(incomplete,actor.copy(id=actor.id+999))}
            assertEquals(0,count("hr_evaluation"))
            val saved=service.saveEvaluation(incomplete,actor) as Map<*,*>
            val eid=JobRules.positiveId(saved["id"]);val existing=base+mapOf("id" to eid,"expectedRevision" to saved["revision"])
            unchanged()
            var row=RecruitmentDb.row(db,"hr_evaluation",eid,"id,state,score,recommendation,submitted_at,evaluation_details::text as evaluation_details")
            assertEquals("draft",row["state"]);assertEquals(0.0,row["score"].toString().toDouble());assertEquals("",row["recommendation"]);assertNull(row["submittedAt"])
            assertEquals(listOf(actor.id.toString()),RecruitmentDb.jsonMap(row["evaluationDetails"])["ccEmployeeIds"])
            assertEquals(409,assertFailsWith<ZZException>{service.saveEvaluation(incomplete,actor)}.code)
            assertEquals(409,assertFailsWith<ZZException>{service.saveEvaluation(existing+("expectedRevision" to 1),actor)}.code)
            assertEquals(400,assertFailsWith<ZZException>{service.completeEvaluation(existing+mapOf("score" to 0,"recommendation" to "hire","content" to "合成评语","evaluationDetails" to emptyMap<String,Any?>()),actor)}.code)
            unchanged()
            val second=service.saveEvaluation(existing+mapOf("content" to "尚未完成的评语","evaluationDetails" to mapOf("communication" to "草稿修改")),actor) as Map<*,*>
            unchanged()
            assertNull(RecruitmentDb.row(db,"hr_evaluation",eid,"id,score")["score"])
            val params=existing+("expectedRevision" to second["revision"])
            val full=EvaluationTemplate.factors.keys.associateWith{"合成面试依据"}+("jobResponsibilities" to "合成入职职责")
            val completeForm=mapOf("recommendation" to "next_round","content" to "合成正式评语","evaluationDetails" to full)
            val directSubmission=mapOf("id" to eid,"expectedRevision" to second["revision"])+completeForm
            val directError=assertFailsWith<ZZException>{service.evaluate(directSubmission,actor,true)}
            assertEquals(400,directError.code);assertEquals("请填写评分",directError.message)
            val taskError=assertFailsWith<ZZException>{service.completeEvaluation(params+completeForm+("score" to " "),actor)}
            assertEquals(400,taskError.code);assertEquals("请填写评分",taskError.message)
            unchanged()
            assertEquals(second["revision"].toString(),state("hr_evaluation",eid)["revision"].toString())
            service.evaluate(directSubmission+("score" to 0),actor,true)
            assertEquals("completed",state("hr_appointment",appointment)["state"]);assertEquals("waiting_interview",state("hr_application",app)["state"])
            assertEquals("finished",state("hr_interview",interview)["state"])
            row=RecruitmentDb.row(db,"hr_evaluation",eid,"id,state,revision,submitted_at")
            assertEquals("submitted",row["state"]);assertNotNull(row["submittedAt"])
            assertEquals(0.0,RecruitmentDb.query("select score from hr_interview_result where appointment_id=?",listOf(appointment)).single()["score"].toString().toDouble())
            val task=RecruitmentDb.query("select * from (${InterviewerTasks.source(actor.id)}) task where id=?",listOf(RecruitmentDb.now())+RecruitmentDb.scope+listOf(actor.id,actor.id,appointment)).single()
            assertEquals(0.0,task["score"].toString().toDouble());assertEquals("evaluated",task["phase"])
            assertEquals(409, assertFailsWith<ZZException> { AppointmentReminder.preview(reminderInput, actor) }.code)
            assertFailsWith<ZZException>{service.saveEvaluation(params+mapOf("expectedAppointmentRevision" to 2,"expectedRevision" to row["revision"],"evaluationDetails" to full),actor)}
        } finally {fixture?.close();redis?.shutdown();Solon.stop()}
    }
}
