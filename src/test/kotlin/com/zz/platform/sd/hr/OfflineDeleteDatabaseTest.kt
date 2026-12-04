package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class OfflineDeleteDatabaseTest {
    @Test fun `delete archives only intake history and fences interrupted parsing`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38103","--dubbo.protocol.port=22303","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val fixture=IsolatedRecruitmentFixture()
        try {
            val offline=Solon.context().getBean(OfflineResumeService::class.java)
            val rootRow=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            val root=RecruitmentDb.Actor(JobRules.positiveId(rootRow["id"]),rootRow["name"].toString(),"employee")
            val jobs=Solon.context().getBean(JobRepository::class.java);val stamp=UUID.randomUUID().toString().take(8)
            val job=jobs.save(mapOf("jobCode" to "DELETE_$stamp","title" to "删除收录合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "验证归档删除","requirements" to "仅合成资料","categoryId" to JobTestFixtures.categoryId(),"firstInterviewMode" to "human"),JobAccess.Actor(root.id,root.name))
            val jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(root.id,root.name))
            val candidate=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "删除收录合成资料（非真人）","profile" to "{}","status" to "offline","revision" to 1),root)}
            fun assetFor(cid:Long)=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "synthetic-delete.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),root)}
            val asset=assetFor(candidate)
            val parse=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to candidate,"assetId" to asset,"state" to "needs_review","revision" to 1,"attempts" to 1,"output" to "{\"synthetic\":true}"),root)}
            var sequence=0
            fun intake(cid:Long=candidate,aid:Long=asset,pid:Long?=parse)=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to cid,"jobId" to jobId,"assetId" to aid,"parseId" to pid,"source" to "合成删除测试","importKey" to "$stamp-${sequence++}","state" to "awaiting_review","revision" to 1),root)}
            fun request(id:Long,revision:Int=1)=mapOf("id" to id,"expectedRevision" to revision)
            val id=intake()
            assertEquals(403,assertFailsWith<ZZException>{offline.delete(request(id),RecruitmentDb.Actor(-1,"无授权合成主体","employee"))}.code)
            assertEquals(400,assertFailsWith<ZZException>{offline.delete(mapOf("id" to id),root)}.code)
            assertEquals(409,assertFailsWith<ZZException>{offline.delete(request(id,99),root)}.code)
            for(state in listOf("pending","running")){
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",parse,mapOf("state" to state),root)}
                assertEquals(409,assertFailsWith<ZZException>{offline.delete(request(id),root)}.code)
                assertEquals(false,RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",id,"archived")["archived"])
            }
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",parse,mapOf("state" to "unknown"),root)}
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_offline_resume",id,mapOf("claimHash" to "synthetic-hash","claimCode" to "123456","expiresAt" to RecruitmentDb.now().plusHours(1)),root)}
            assertEquals(true,offline.delete(request(id),root)["ok"])
            val archived=RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",id,"archived,state,revision")
            assertEquals(true,archived["archived"]);assertEquals("closed",archived["state"]);assertEquals(2,archived["revision"])
            val fenced=RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_parse",parse,"state,revision,output::text as output")
            assertEquals("cancelled",fenced["state"]);assertEquals(2,fenced["revision"]);assertEquals(mapOf("synthetic" to true),RecruitmentDb.jsonMap(fenced["output"]))
            assertEquals(404,assertFailsWith<ZZException>{offline.detail(id,root)}.code)
            assertEquals(404,assertFailsWith<ZZException>{offline.delete(request(id,2),root)}.code)
            assertTrue((offline.list(mapOf("ids" to listOf(id)),root)["data"] as List<*>).isEmpty())
            val cleared=RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",id,"claim_hash,claim_code,expires_at")
            assertTrue(cleared.values.all{it==null})
            // Confirmed intake is protected even when its application later changes state.
            val secondCandidate=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "已确认保护合成资料（非真人）","profile" to "{}","status" to "offline","revision" to 1),root)}
            val secondAsset=assetFor(secondCandidate)
            val secondParse=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to secondCandidate,"assetId" to secondAsset,"state" to "needs_review","revision" to 2,"attempts" to 1),root)}
            val ready=intake(secondCandidate,secondAsset,secondParse)
            val applicationId=JobRules.positiveId(offline.confirm(mapOf("id" to ready,"expectedRevision" to 1,"name" to "删除收录合成资料（非真人）","phone" to "19900000001","resumeText" to "仅合成资料","parseRevision" to 2,"confirmed" to true),root)["id"])
            val before=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",applicationId,"id,state,revision,resume_version_id,snapshot::text as snapshot")
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_offline_resume",ready,mapOf("claimHash" to "synthetic-hash","claimCode" to "123456","expiresAt" to RecruitmentDb.now().plusHours(1)),root)}
            val revision=offline.detail(ready,root)["revision"].toString().toInt()
            for(state in listOf("ready","claimed","closed")){
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_offline_resume",ready,mapOf("state" to state),root)}
                assertEquals(409,assertFailsWith<ZZException>{offline.delete(request(ready,revision),root)}.code)
                assertEquals(false,RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",ready,"archived")["archived"])
            }
            assertEquals(before,RecruitmentDb.row(RecruitmentDb.db(),"hr_application",applicationId,"id,state,revision,resume_version_id,snapshot::text as snapshot"))
            val binding=RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",ready,"claim_hash,claim_code,expires_at")
            assertEquals("123456",binding["claimCode"]);assertNotNull(binding["expiresAt"])
            assertEquals(asset.toString(),RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",asset,"id")["id"].toString())
            assertEquals(candidate.toString(),RecruitmentDb.row(RecruitmentDb.db(),"hr_candidate",candidate,"id")["id"].toString())
            val audits=RecruitmentDb.query("select founder,metadata::text as metadata from hr_audit where entity_type='offline_resume' and operation='delete'",emptyList())
            assertEquals(1,audits.size);assertTrue(audits.all{it["founder"].toString()==root.id.toString()})
            val thirdCandidate=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "未解析删除合成资料（非真人）","profile" to "{}","status" to "offline","revision" to 1),root)}
            val uploaded=intake(thirdCandidate,assetFor(thirdCandidate),null)
            assertEquals(true,offline.delete(request(uploaded),root)["ok"])
        } finally {
            try{fixture.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
        }
    }
}
