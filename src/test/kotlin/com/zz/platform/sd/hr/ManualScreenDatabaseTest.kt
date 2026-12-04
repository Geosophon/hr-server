package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.noear.solon.Solon
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class ManualScreenDatabaseTest {
    @Test fun `only explicit screening calls AI and audit exposes a polite default message`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--solon.env=test"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        val apps=Solon.context().getBean(ApplicationService::class.java);val service=Solon.context().getBean(RecruitmentService::class.java);val jobs=Solon.context().getBean(JobRepository::class.java)
        val user=getSysDb().selects("select id,name from zz_user where code=?",configs{params("root")}).getRow(0)
        val root=RecruitmentDb.Actor(user.getLong("id"),user["name"].toString(),"employee")
        val ids=mutableListOf<Long>();val people=mutableListOf<RecruitmentDb.Actor>();var jobId:Long?=null
        try {
            val job=jobs.save(mapOf("jobCode" to "MANUAL_${System.currentTimeMillis()}","title" to "手动初筛合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "验证手动初筛与审核","requirements" to "不含真实人员"),JobAccess.Actor(root.id,root.name))
            jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(root.id,root.name))
            val policy=requireNotNull(Solon.context().getBean(PrivacyService::class.java).current("privacy"))
            repeat(4){index->
                val actor=RecruitmentDb.tx{db->val id=RecruitmentDb.id();val person=RecruitmentDb.Actor(id,"手动初筛合成$index（非真人）","candidate");RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to "19"+id.toString().takeLast(9),"name" to person.name,"profile" to "{}","status" to "active","revision" to 1),person,id);RecruitmentDb.insert(db,"hr_consent",mapOf("candidateId" to id,"policyId" to JobRules.positiveId(policy["id"]),"purpose" to "recruitment","accepted" to true),person);person};people+=actor
                apps.saveProfile(mapOf("expectedRevision" to 1,"profile" to mapOf("name" to actor.name,"education" to "bachelor","major" to "软件工程","studentType" to "campus","graduationYear" to 2026)),actor)
                val asset=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to actor.id,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to ResumeChecksums.sha256(actor.id.toString().toByteArray()),"status" to "validated"),actor)}
                val resume=apps.saveResume(mapOf("assetId" to asset,"resumeText" to "合成简历，不评估真实人员","confirmed" to true),actor)
                val input=mapOf("jobId" to jobId,"resumeVersionId" to resume["id"],"idempotencyKey" to UUID.randomUUID().toString(),"confirmed" to true)
                val app=apps.apply(input,actor);val id=JobRules.positiveId(app["id"]);ids+=id
                assertEquals("screening_pending",app["state"]);assertEquals(true,apps.apply(input,actor)["duplicate"])
                assertTrue(RecruitmentDb.query("select id from hr_ai_execution where tenant_id=? and application_id=? and application_record_id=?",RecruitmentDb.scope+id).isEmpty())
            }
            val requested=service.runScreen(mapOf("id" to ids[0],"expectedRevision" to 1),root) as Map<*,*>
            assertEquals("pending",requested["state"])
            assertEquals("简历初筛中",apps.candidateDetail(ids[0],people[0])["stateLabel"])
            assertEquals(409,assertFailsWith<ZZException>{service.runScreen(mapOf("id" to ids[0],"expectedRevision" to 2),root)}.code)
            val execution=RecruitmentDb.query("select id,source_revision,payload::text as payload from hr_ai_execution where tenant_id=? and application_id=? and application_record_id=?",RecruitmentDb.scope+ids[0]).single()
            assertEquals("2",execution["sourceRevision"].toString());assertTrue(RecruitmentDb.jsonMap(execution["payload"]).containsKey("agentBinding"))
            assertEquals(400,assertFailsWith<ZZException>{service.screen(mapOf("id" to ids[0],"expectedRevision" to 2,"decision" to "reject","reason" to " "),root)}.code)
            service.screen(mapOf("id" to ids[0],"expectedRevision" to 2,"decision" to "reject","reason" to "合成原因：与本岗位当前要求暂不匹配"),root)
            val public=apps.candidateDetail(ids[0],people[0]);assertEquals(CandidateProgress.ENDED,public["stateLabel"]);assertEquals(CandidateProgress.REJECTED,public["candidateMessage"]);assertEquals(CandidateProgress.REJECTED,public["rejectionReason"])
            val text=RecruitmentDb.encode(public);assertFalse(text.contains("合成原因"));assertFalse(text.contains("agentBinding"));assertFalse(text.contains("sourceRevision"));assertFalse(text.contains("score"))
            assertEquals(CandidateProgress.ENDED,apps.candidateList(people[0]).single()["stateLabel"]);assertEquals(CandidateProgress.REJECTED,apps.candidateList(people[0]).single()["candidateMessage"])
            assertEquals("cancelled",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",JobRules.positiveId(execution["id"]),"id,state")["state"])
            assertEquals(403,assertFailsWith<ZZException>{apps.candidateDetail(ids[0],people[1])}.code)
            service.screen(mapOf("id" to ids[1],"expectedRevision" to 1,"decision" to "pass"),root)
            assertEquals("waiting_first",apps.candidateDetail(ids[1],people[1])["state"])
            val unknown=service.runScreen(mapOf("id" to ids[2],"expectedRevision" to 1),root) as Map<*,*>
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_ai_execution",JobRules.positiveId(unknown["executionId"]),mapOf("state" to "unknown"),RecruitmentDb.system)}
            assertEquals(409,assertFailsWith<ZZException>{service.runScreen(mapOf("id" to ids[2],"expectedRevision" to 2),root)}.code)
            if(java.lang.Boolean.getBoolean("hr.ui.fixture")){
                val path=java.nio.file.Path.of(".local/manual-screen-ui-fixture.json")
                java.nio.file.Files.writeString(path,RecruitmentDb.encode(mapOf("applicationId" to ids[3].toString(),"candidateId" to people[3].id.toString(),"jobId" to jobId.toString())))
                java.nio.file.Files.setPosixFilePermissions(path,java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"))
            }
        }finally{
            try{ids.filterNot{java.lang.Boolean.getBoolean("hr.ui.fixture")&&ids.size==4&&it==ids[3]}.forEach{id->RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",id,mapOf("state" to "closed"),RecruitmentDb.system);for(table in listOf("hr_ai_execution","hr_notification_task"))RecruitmentDb.updateWhere(db,table,mapOf("state" to "cancelled","leaseUntil" to null),"application_record_id=? and state in ('pending','running','unknown','blocked','retry_wait')",listOf(id),RecruitmentDb.system)}};jobId?.let{jobs.close(it,JobRules.positiveId(jobs.detail(it)["revision"]).toInt(),JobAccess.Actor(root.id,root.name))}}
            finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
        }
    }
}
