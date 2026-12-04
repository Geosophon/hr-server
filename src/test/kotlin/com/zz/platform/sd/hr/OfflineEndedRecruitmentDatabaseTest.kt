package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.UUID
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class OfflineEndedRecruitmentDatabaseTest {
    @Test fun `ended recruitment hides withdrawal and rejects writes without changing history or binding codes`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38129","--dubbo.protocol.port=22329","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.mail-capture.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        try{IsolatedRecruitmentFixture().use {
            val root=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            val actor=RecruitmentDb.Actor(JobRules.positiveId(root["id"]),root["name"].toString(),"employee")
            val offline=Solon.context().getBean(OfflineResumeService::class.java)
            val maintenance=Solon.context().getBean(OfflineResumeMaintenance::class.java)
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val job=jobs.save(mapOf("jobCode" to "ENDED_${UUID.randomUUID()}","title" to "结束收录合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成验证","requirements" to "合成验证"),JobAccess.Actor(actor.id,actor.name))
            val jobId=JobRules.positiveId(job["id"])
            jobs.publish(jobId,1,JobAccess.Actor(actor.id,actor.name))
            val versionId=JobRules.positiveId(jobs.detail(jobId)["publishedVersionId"])
            fun intake(state:String="screening_manual"):Pair<Long,Long> = RecruitmentDb.tx{db->
                val candidate=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "合成候选人（非真人）","profile" to "{}","status" to "offline","revision" to 1),actor)
                val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate,"kind" to "resume","fileName" to "synthetic.docx","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated","uploadContext" to "{}"),actor)
                val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidate,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成资料","confirmed" to true),actor)
                val app=RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidate,"jobId" to jobId,"jobVersionId" to versionId,"resumeVersionId" to resume,"state" to state,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("assetId" to asset.toString()))),actor)
                val id=RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to candidate,"jobId" to jobId,"assetId" to asset,"applicationRecordId" to app,"source" to "合成结束收录验证","importKey" to UUID.randomUUID().toString(),"fileName" to "synthetic.docx","state" to "ready","revision" to 1,"claimHash" to UUID.randomUUID().toString(),"claimCode" to "000001","expiresAt" to RecruitmentDb.now().plusDays(1)),actor)
                id to app
            }
            fun withdrawal(id:Long):Map<String,Any?> {
                val detail=offline.detail(id,actor)
                return mapOf("id" to id,"expectedRevision" to detail["revision"],"expectedApplicationRevision" to detail["applicationRevision"],"confirmed" to true)
            }
            val (active,_)=intake()
            assertTrue("withdraw" in offline.detail(active,actor)["actions"] as List<*>)
            maintenance.withdraw(withdrawal(active),actor)
            assertEquals("awaiting_review",offline.detail(active,actor)["state"])
            for(state in RecruitmentRules.terminal) {
                val (id,app)=intake(state)
                val beforeApp=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",app,ApplicationService.APP_COLUMNS)
                val beforeIntake=RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",id,"state,revision,claim_hash,claim_code,expires_at")
                val detail=offline.detail(id,actor)
                assertEquals("招聘已结束",detail["processingLabel"])
                assertEquals(listOf("detail"),detail["actions"])
                val listed=offline.list(mapOf("ids" to listOf(id)),actor)["data"] as List<*>
                assertEquals(listOf("detail"),(listed.single() as Map<*,*>)["actions"])
                assertEquals(409,assertFailsWith<ZZException>{maintenance.withdraw(withdrawal(id),actor)}.code)
                assertEquals(beforeApp,RecruitmentDb.row(RecruitmentDb.db(),"hr_application",app,ApplicationService.APP_COLUMNS))
                assertEquals(beforeIntake,RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",id,"state,revision,claim_hash,claim_code,expires_at"))
                assertTrue(RecruitmentDb.query("select id from hr_application_event where application_record_id=? and event_type='offline_withdrawn'",listOf(app)).isEmpty())
            }
        }}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,java.util.concurrent.TimeUnit.SECONDS)}}
    }
}
