package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration", matches="true")
class ApplicationReferralDatabaseTest {
    @Test fun `HR can add and edit referral without changing recruitment state`() {
        ConfigTable.IS_LOG_SQL_PARAM=false; ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38124","--dubbo.protocol.port=22324","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.mail-capture.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        try {
            var fixtureSchema: Any? = null
            IsolatedRecruitmentFixture().use {
                fixtureSchema=RecruitmentDb.query("select current_schema() as schema").single()["schema"]
                val user=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
                val actor=RecruitmentDb.Actor(JobRules.positiveId(user["id"]),user["name"].toString(),"employee")
                val jobs=Solon.context().getBean(JobRepository::class.java)
                val apps=Solon.context().getBean(ApplicationService::class.java)
                val service=Solon.context().getBean(ApplicationReferralService::class.java)
                val job=jobs.save(mapOf("jobCode" to "SCORE_FIXTURE","title" to "人工改分合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成岗位核对","requirements" to "合成项目经验"),JobAccess.Actor(actor.id,actor.name))
                val jid=JobRules.positiveId(job["id"]);jobs.publish(jid,1,JobAccess.Actor(actor.id,actor.name))
                var candidateId=0L
                val id=RecruitmentDb.tx { db ->
                    candidateId=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "人工改分合成候选人（非真人）","profile" to "{}","status" to "active","revision" to 1),actor)
                    val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidateId,"kind" to "resume","fileName" to "synthetic-score.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),actor)
                    val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidateId,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成项目经历","confirmed" to true),actor)
                    RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidateId,"jobId" to jid,"jobVersionId" to JobRules.positiveId(jobs.detail(jid)["publishedVersionId"]),"resumeVersionId" to resume,"state" to "screening_manual","revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("job" to mapOf("title" to "合成岗位")))),actor)
                }
                fun row()=apps.owned(RecruitmentDb.db(),id,actor)
                fun snapshot()=RecruitmentDb.jsonMap(row()["snapshot"])
                fun save(enabled:Boolean,name:String="",revision:Any?=row()["revision"],who:RecruitmentDb.Actor=actor)=service.save(mapOf("id" to id,"expectedRevision" to revision,"isReferral" to enabled,"referrerName" to name),who)
                assertEquals(400,assertFailsWith<ZZException>{save(true,"  ")}.code)
                assertEquals(403,assertFailsWith<ZZException>{save(true,"合成推荐人",who=RecruitmentDb.Actor(candidateId,"合成候选人","candidate"))}.code)
                save(true," 合成推荐人 ")
                assertEquals(true,snapshot()["isReferral"]);assertEquals("合成推荐人",snapshot()["referrerName"])
                assertEquals("screening_manual",row()["state"]);assertEquals(2,row()["revision"])
                assertEquals("合成岗位",(snapshot()["job"] as Map<*,*>)["title"])
                assertEquals(409,assertFailsWith<ZZException>{save(true,"过期修改",revision=1)}.code)
                save(true,"另一合成推荐人")
                save(false,"残留姓名")
                assertEquals(false,snapshot()["isReferral"]);assertEquals("",snapshot()["referrerName"])
                val revision=row()["revision"];save(false);assertEquals(revision,row()["revision"],"Unchanged saves do not create events")
                val events=RecruitmentDb.query("select payload::text as payload,founder_name from hr_application_event where application_record_id=? and event_type='referral_updated' order by found_time,id",listOf(id))
                assertEquals(3,events.size)
                val last=RecruitmentDb.jsonMap(events.last()["payload"])
                assertEquals("另一合成推荐人",(last["previous"] as Map<*,*>)["referrerName"])
                assertEquals(false,(last["current"] as Map<*,*>)["isReferral"]);assertEquals(actor.name,events.last()["founderName"])
                assertEquals(3,RecruitmentDb.query("select id from hr_audit where entity_id=? and operation='update_referral'",listOf(id)).size)
                val public=apps.candidateDetail(id,RecruitmentDb.Actor(candidateId,"合成候选人","candidate"))
                assertFalse(RecruitmentDb.encode(public).contains("referral_updated"));assertTrue((public["events"] as List<*>).isEmpty())
                assertTrue(RecruitmentDb.query("select id from hr_notification_task where application_record_id=?",listOf(id)).isEmpty())
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",id,mapOf("archived" to true),actor)}
                assertEquals(404,assertFailsWith<ZZException>{save(true,"归档修改",revision=revision)}.code)
            }
        }finally{redis.shutdown();Solon.stop()}
    }
}
