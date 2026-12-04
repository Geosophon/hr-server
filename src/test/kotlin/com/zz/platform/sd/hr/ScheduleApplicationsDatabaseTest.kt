package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.time.LocalDateTime
import java.util.UUID
import kotlin.test.*

/** Synthetic records in a disposable schema; no employee writes or notifications. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class ScheduleApplicationsDatabaseTest {
    @Test fun `picker counts filters and pages by latest screening review instead of last update`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38136","--dubbo.protocol.port=22336","--solon.env=test","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.mail-capture.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.livekit.enabled=false","--hr.rtcTranscription.enabled=false","--hr.wechat.message.enabled=false"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        try { IsolatedRecruitmentFixture().use {
            val actor=RecruitmentDb.Actor(RecruitmentDb.id(),"分页合成验证","employee")
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val job=jobs.save(mapOf("jobCode" to "PICKER_${UUID.randomUUID().toString().take(8)}","title" to "分页合成岗位","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","targetType" to "any","education" to "any","responsibilities" to "合成验证","requirements" to "非真实招聘"),JobAccess.Actor(actor.id,actor.name))
            val jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(actor.id,actor.name))
            val version=JobRules.positiveId(jobs.detail(jobId)["publishedVersionId"])
            val expected=RecruitmentDb.tx{db->
                val ids=(1..113).map{index->
                val candidate=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "分页合成候选人","phone" to "190"+index.toString().padStart(8,'0'),"status" to "active","profile" to "{}","revision" to 1),actor)
                val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),actor)
                val resume=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to candidate,"assetId" to asset,"versionNo" to 1,"profile" to "{}","resumeText" to "合成简历","confirmed" to true),actor)
                    val id=RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to candidate,"jobId" to jobId,"jobVersionId" to version,"resumeVersionId" to resume,"state" to "waiting_interview","currentRoundNo" to 1,"revision" to 1,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(mapOf("profile" to mapOf("name" to "分页合成候选人$index"),"job" to mapOf("title" to "分页合成岗位")))),actor)
                    if(index<113){
                        // Multiple reviews must neither duplicate rows nor inflate totals.
                        for(day in listOf(0,index)){
                            val event=RecruitmentDb.insert(db,"hr_application_event",mapOf("applicationRecordId" to id,"eventType" to "human_screen","payload" to "{\"decision\":\"pass\"}"),actor)
                            RecruitmentDb.execute(db,"update hr_application_event set found_time=? where id=?",listOf(LocalDateTime.of(2025,1,1,0,0).plusDays(day.toLong()),event))
                        }
                    }
                    // Reverse update order to ensure unrelated edits do not determine review order.
                    RecruitmentDb.execute(db,"update hr_application set update_time=? where id=?",listOf(LocalDateTime.of(2026,1,1,0,0).minusDays(index.toLong()),id))
                    id.toString()
                }
                ids.dropLast(1).reversed()+ids.last()
            }
            val service=Solon.context().getBean(RecruitmentService::class.java)
            fun query(extra:Map<String,Any?> = emptyMap())=service.selectApplications(mapOf("jobId" to jobId)+extra,actor)
            fun rows(result:Map<String,Any?>)=(result["rows"] as List<*>).map{(it as Map<*,*>)["id"].toString()}
            val first=query()
            assertEquals(113L,first["total"].toString().toLong())
            assertEquals(10,rows(first).size,"Default page must contain ten records")
            assertEquals(expected.take(10),rows(first))
            for(size in listOf(10,20,30,50,100)){
                val actual=mutableListOf<String>()
                for(page in 1..((113+size-1)/size)){
                    val result=query(mapOf("page" to page,"pageSize" to size))
                    assertEquals(113L,result["total"].toString().toLong())
                    assertEquals(expected.drop((page-1)*size).take(size),rows(result))
                    actual+=rows(result)
                }
                assertEquals(expected,actual)
            }
            val filtered=query(mapOf("keyword" to "候选人113","state" to "waiting_interview","roundNo" to 1))
            assertEquals(1L,filtered["total"].toString().toLong());assertEquals(listOf(expected.last()),rows(filtered))
            val empty=query(mapOf("keyword" to "不存在"))
            assertEquals(0L,empty["total"].toString().toLong());assertTrue(rows(empty).isEmpty())
            assertTrue(rows(query(mapOf("page" to 99))).isEmpty())
        }} finally {redis.shutdown();Solon.stop()}
    }
}
