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
class ScreeningScoresDatabaseTest {
    @Test fun `review adjustments remain auditable and lock atomically with interview arrangements`() {
        ConfigTable.IS_LOG_SQL_PARAM=false; ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38114","--dubbo.protocol.port=22314","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.mail-capture.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        try {
            var fixtureSchema: Any? = null
            IsolatedRecruitmentFixture().use {
                fixtureSchema=RecruitmentDb.query("select current_schema() as schema").single()["schema"]
                val user=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
                val actor=RecruitmentDb.Actor(JobRules.positiveId(user["id"]),user["name"].toString(),"employee")
                val jobs=Solon.context().getBean(JobRepository::class.java)
                val apps=Solon.context().getBean(ApplicationService::class.java)
                val service=Solon.context().getBean(RecruitmentService::class.java)
                val job=jobs.save(mapOf("jobCode" to "SCORE_FIXTURE","title" to "人工改分合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成岗位核对","requirements" to "合成项目经验"),JobAccess.Actor(actor.id,actor.name))
                val jid=JobRules.positiveId(job["id"]);jobs.publish(jid,1,JobAccess.Actor(actor.id,actor.name))
                var candidateId=0L
                val id=RecruitmentDb.tx { db ->
                    candidateId=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "人工改分合成候选人（非真人）","profile" to "{}","status" to "active","revision" to 1),actor)
                    val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidateId,"kind" to "resume","fileName" to "synthetic-score.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),actor)
                    val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidateId,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成项目经历","confirmed" to true),actor)
                    RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidateId,"jobId" to jid,"jobVersionId" to JobRules.positiveId(jobs.detail(jid)["publishedVersionId"]),"resumeVersionId" to resume,"state" to "screening_manual","revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("job" to mapOf("title" to "合成岗位")))),actor)
                }
                fun revision()=apps.owned(RecruitmentDb.db(),id,actor)["revision"]
                fun execution(score: Int, state: String="succeeded")=RecruitmentDb.tx { db -> RecruitmentDb.insert(db,"hr_ai_execution",mapOf("applicationRecordId" to id,"kind" to "screen","state" to state,"idempotencyKey" to UUID.randomUUID().toString(),"sourceRevision" to revision(),"payload" to "{}","report" to RecruitmentDb.encode(mapOf("score" to score,"summary" to "合成初筛依据")),"availableAt" to RecruitmentDb.now()),actor) }
                val originalExecution=execution(72)
                fun scores()=ScreeningScores.read(RecruitmentDb.db(),id)
                fun finalScore()=BigDecimal(scores()["finalScore"].toString())
                fun adjust(score: Any, reason: String="内部改分依据", expected: Any?=revision(), who: RecruitmentDb.Actor=actor)=service.screen(mapOf("id" to id,"expectedRevision" to expected,"action" to "adjustScore","score" to score,"scoreReason" to reason),who)
                fun sqlScore()=RecruitmentDb.query("select ${ScreeningScores.finalSql()} as score from hr_application t1 where t1.id=?",listOf(id)).single()["score"].toString().toBigDecimal()
                fun notifications()=RecruitmentDb.query("select count(*) as n from hr_notification_task where application_record_id=?",listOf(id)).single()["n"].toString().toInt()
                assertEquals(BigDecimal(72),finalScore());assertEquals(finalScore(),sqlScore())
                assertEquals(400,assertFailsWith<ZZException>{adjust(80,reason=" ")}.code)
                assertEquals(400,assertFailsWith<ZZException>{adjust(72)}.code)
                assertEquals(403,assertFailsWith<ZZException>{adjust(80,who=RecruitmentDb.Actor(RecruitmentDb.id(),"无授权合成员工","employee"))}.code)
                assertEquals(1,revision().toString().toInt());assertTrue((scores()["history"] as List<*>).isEmpty())
                service.screen(mapOf("id" to id,"expectedRevision" to revision(),"decision" to "pass","score" to 84.5,"scoreReason" to "内部核对项目经验"),actor)
                assertEquals("waiting_interview",apps.owned(RecruitmentDb.db(),id,actor)["state"])
                assertEquals(BigDecimal("84.5"),finalScore());assertEquals(finalScore(),sqlScore())
                val notices=notifications();assertEquals(2,notices)
                adjust(0);assertEquals(BigDecimal.ZERO,finalScore());assertEquals(finalScore(),sqlScore())
                assertEquals(409,assertFailsWith<ZZException>{adjust(99,expected=2)}.code)
                adjust(99);assertEquals(notices,notifications())
                assertEquals(3,(scores()["history"] as List<*>).size)
                assertEquals(BigDecimal(72),scores()["initialScore"])
                assertEquals("72",RecruitmentDb.query("select report->>'score' as score from hr_ai_execution where id=?",listOf(originalExecution)).single()["score"])
                val public=apps.candidateDetail(id,RecruitmentDb.Actor(candidateId,"合成候选人","candidate"))
                assertFalse(RecruitmentDb.encode(public).contains("内部"));assertFalse(RecruitmentDb.encode(public).contains(ScreeningScores.EVENT))
                val detail=service.detail(id,actor)["screeningScore"] as Map<*,*>
                assertEquals(true,detail["canAdjust"]);assertEquals(BigDecimal(99),detail["finalScore"])

                // A new screening cycle keeps history without applying old scores.
                RecruitmentDb.tx { db -> apps.event(db,apps.managed(db,id,actor,true),"screen_requested","screening_manual","合成重新初筛",actor) }
                val next=execution(60,"running")
                assertNull(scores()["finalScore"]);assertNull(sqlScoreOrNull(id))
                assertEquals(409,assertFailsWith<ZZException>{adjust(95)}.code)
                RecruitmentDb.tx { db -> RecruitmentDb.update(db,"hr_ai_execution",next,mapOf("state" to "succeeded"),actor) }
                assertEquals(BigDecimal(60),finalScore());adjust(65);assertEquals(BigDecimal(65),sqlScore())

                // A later failure in a combined review must roll back the score event too.
                val before=revision();val history=(scores()["history"] as List<*>).size
                RecruitmentDb.tx { db -> RecruitmentDb.execute(db,"create function fail_score_notice() returns trigger language plpgsql as 'begin raise exception ''synthetic notification failure''; end;';",emptyList());RecruitmentDb.execute(db,"create trigger fail_score_notice before insert on hr_notification_task for each row execute function fail_score_notice()",emptyList()) }
                assertFailsWith<ZZException>{service.screen(mapOf("id" to id,"expectedRevision" to before,"decision" to "reject","reason" to "合成复核拒绝","score" to 66,"scoreReason" to "内部事务回滚"),actor)}
                assertEquals(before,revision());assertEquals(history,(scores()["history"] as List<*>).size);assertEquals(BigDecimal(65),finalScore())
                RecruitmentDb.tx { db -> RecruitmentDb.execute(db,"drop trigger fail_score_notice on hr_notification_task",emptyList());RecruitmentDb.execute(db,"drop function fail_score_notice()",emptyList()) }
                service.screen(mapOf("id" to id,"expectedRevision" to revision(),"decision" to "pass"),actor)
                assertEquals(BigDecimal(65),finalScore());assertEquals(history,(scores()["history"] as List<*>).size)

                // The same application lock serializes scheduling with a concurrent adjustment.
                val beforeArrange=revision()
                val locked=CountDownLatch(1);val release=CountDownLatch(1);val pool=Executors.newFixedThreadPool(2)
                try {
                    val arrange=pool.submit { RecruitmentDb.tx { db ->
                        apps.managed(db,id,actor,true)
                        locked.countDown();check(release.await(10,TimeUnit.SECONDS))
                        val start=RecruitmentDb.now().plusDays(1)
                        RecruitmentDb.insert(db,"hr_appointment",mapOf("applicationRecordId" to id,"candidateId" to candidateId,"roundNo" to 1,"mode" to "human","startAt" to start,"endAt" to start.plusMinutes(30),"expiresAt" to start,"state" to "confirmed","revision" to 1),actor)
                    } }
                    assertTrue(locked.await(10,TimeUnit.SECONDS))
                    val adjusting=pool.submit<Int> { try { adjust(70,expected=beforeArrange);0 } catch(e:ZZException) { e.code } }
                    release.countDown();arrange.get(20,TimeUnit.SECONDS)
                    assertEquals(409,adjusting.get(20,TimeUnit.SECONDS));assertEquals(BigDecimal(65),finalScore())
                } finally { release.countDown();pool.shutdownNow() }
                assertEquals(false,(service.detail(id,actor)["screeningScore"] as Map<*,*>)["canAdjust"])
                // Cancellation does not erase that this application has already had an arrangement.
                RecruitmentDb.tx { db -> RecruitmentDb.updateWhere(db,"hr_appointment",mapOf("state" to "cancelled"),"application_record_id=?",listOf(id),actor) }
                assertEquals(409,assertFailsWith<ZZException>{adjust(70)}.code)
            }
            assertEquals(false,RecruitmentDb.query(getSysDb(),"select exists(select 1 from pg_namespace where nspname=?) as present",listOf(fixtureSchema)).single()["present"],"Disposable fixture schema must be removed")
        } finally { try { Solon.stopBlock() } finally { redis.shutdown(0,5,TimeUnit.SECONDS) } }
    }

    private fun sqlScoreOrNull(id: Long)=RecruitmentDb.query("select ${ScreeningScores.finalSql()} as score from hr_application t1 where t1.id=?",listOf(id)).single()["score"]
}
