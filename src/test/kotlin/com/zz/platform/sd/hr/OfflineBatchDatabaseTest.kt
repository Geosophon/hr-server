package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.UUID
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class OfflineBatchDatabaseTest {
    @Test fun `batch filtering history listing and archived intake visibility use real scoped queries`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--solon.env=test"))
        val offline=Solon.context().getBean(OfflineResumeService::class.java)
        val rootRow=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
        val actor=RecruitmentDb.Actor(JobRules.positiveId(rootRow["id"]),rootRow["name"].toString(),"employee")
        val job=RecruitmentDb.query("select id from hr_job where tenant_id=? and application_id=? and archived=false order by id limit 1",RecruitmentDb.scope).single()
        val candidates=mutableListOf<Long>();val intakes=mutableListOf<Long>();val stamp=UUID.randomUUID().toString().take(8)
        try {
            repeat(5){i->RecruitmentDb.tx{db->
                val cid=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "批次校验（非真人）","profile" to "{}","revision" to 1,"status" to "offline"),actor);candidates+=cid
                intakes+=RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to cid,"jobId" to JobRules.positiveId(job["id"]),"source" to "仅验证批次筛选","importKey" to "batch-test-$stamp-$i","fileName" to "batch-test-$stamp-$i.pdf","state" to if(i==4)"awaiting_file"else"awaiting_review","archived" to (i==3),"revision" to 1),actor)
            }}
            fun records(result:Map<String,Any?>)=(result["data"] as List<*>).map{RecruitmentDb.jsonMap(it)}
            val batch=offline.list(mapOf("ids" to listOf(intakes[0].toString(),intakes[1].toString(),intakes[3].toString()),"pageSize" to 30),actor)
            assertEquals(setOf(intakes[0].toString(),intakes[1].toString()),records(batch).map{it["id"].toString()}.toSet())
            assertTrue(records(batch).all{it["fileName"].toString().contains(stamp)})
            assertEquals("2",RecruitmentDb.jsonMap(batch["pageInfo"])["count"].toString())
            val history=offline.list(mapOf("keyword" to stamp),actor)
            assertEquals(3,records(history).size)
            assertTrue(records(offline.list(mapOf("ids" to listOf(intakes[4].toString())),actor)).isEmpty(),"Incomplete upload placeholders are not official records")
            assertEquals("batch-test-$stamp-0.pdf",offline.detail(intakes[0],actor)["fileName"])
            assertEquals(404,assertFailsWith<ZZException>{offline.detail(intakes[3],actor)}.code)
            for(ids in listOf(emptyList<String>(),List(31){intakes[0].toString()},listOf("not-an-id")))assertEquals(400,assertFailsWith<ZZException>{offline.list(mapOf("ids" to ids),actor)}.code)
        } finally {
            if(intakes.isNotEmpty())RecruitmentDb.execute("delete from hr_offline_resume where tenant_id=? and application_id=? and id in (${intakes.joinToString{"?"}})",RecruitmentDb.scope+intakes)
            if(candidates.isNotEmpty())RecruitmentDb.execute("delete from hr_candidate where tenant_id=? and application_id=? and id in (${candidates.joinToString{"?"}})",RecruitmentDb.scope+candidates)
            Solon.stop()
        }
    }
}
