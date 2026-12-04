package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.UUID
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class OfflineResumeReviewDatabaseTest {
    @Test fun `review defaults and edits atomically pin job source and history with guarded retries`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38109","--dubbo.protocol.port=22309","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val fixture=IsolatedRecruitmentFixture()
        val staffId=RecruitmentDb.id()
        try {
            val rootRow=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            val root=RecruitmentDb.Actor(JobRules.positiveId(rootRow["id"]),rootRow["name"].toString(),"employee")
            val service=Solon.context().getBean(OfflineResumeService::class.java)
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val ids=(1..3).map{index->
                val job=jobs.save(mapOf("jobCode" to "REVIEW_$index","title" to "核对合成岗位$index（非真实招聘）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成验证","requirements" to "仅合成资料"),JobAccess.Actor(root.id,root.name))
                val id=JobRules.positiveId(job["id"])
                if(index!=3)jobs.publish(id,1,JobAccess.Actor(root.id,root.name))
                id
            }
            val now=RecruitmentDb.now()
            RecruitmentDb.execute(getSysDb(),"insert into zz_user(id,code,name,status,founder,founder_name,found_time,updater,updater_name,update_time) values(?,?,?,1,0,?,?,0,?,?)",listOf(staffId,"rv_$staffId","合成核对员工","合成测试",now,"合成测试",now))
            RecruitmentDb.execute(getSysDb(),"insert into zz_tenant_application_user(id,user_id,tenant_id,application_id) values(?,?,?,?)",listOf(RecruitmentDb.id(),staffId)+RecruitmentDb.scope)
            RecruitmentDb.execute(getSysDb(),"insert into zz_user_role(id,user_id,tenant_id,application_id,role_id) values(?,?,?,?,?)",listOf(RecruitmentDb.id(),staffId)+RecruitmentDb.scope+HrAccess.RECRUITER)
            val staff=RecruitmentDb.Actor(staffId,"合成核对员工","employee")
            RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_employee_scope",mapOf("employeeId" to staffId,"roleId" to HrAccess.RECRUITER,"jobId" to ids[0],"enabled" to true,"revision" to 1),root)}
            var serial=0
            fun prepare():Map<String,Any?> = RecruitmentDb.tx{db->
                val index=++serial
                val candidate=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "待核对线下简历","profile" to "{}","status" to "offline","revision" to 1),root)
                val asset=RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to candidate,"kind" to "resume","fileName" to "synthetic.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to ResumeChecksums.sha256("review-$index".toByteArray()),"status" to "validated"),root)
                val parse=RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to candidate,"assetId" to asset,"state" to "needs_review","revision" to 1,"attempts" to 0,"output" to "{}"),root)
                val id=RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to candidate,"jobId" to ids[0],"assetId" to asset,"parseId" to parse,"source" to "原始合成来源","fileName" to "synthetic.pdf","importKey" to UUID.randomUUID().toString(),"state" to "awaiting_review","revision" to 1),root)
                mapOf("id" to id,"expectedRevision" to 1,"parseRevision" to 1,"name" to "合成候选人","phone" to "199000000"+index.toString().padStart(2,'0'),"resumeText" to "合成SQL项目","confirmed" to true)
            }
            val input=prepare();val intakeId=JobRules.positiveId(input["id"])
            val original=service.detail(intakeId,root)
            assertEquals(ids[0].toString(),original["jobId"].toString());assertEquals("核对合成岗位1（非真实招聘）",original["jobTitle"]);assertEquals("原始合成来源",original["source"])
            val edited=input+mapOf("jobId" to ids[1].toString(),"source" to "  核对后的内推来源  ")
            for((invalid,code) in listOf(
                (edited+("expectedRevision" to 2)) to 409,
                (edited+("parseRevision" to 2)) to 409,
                (edited+("jobId" to ids[2])) to 409,
                (edited+("jobId" to "invalid")) to 400,
                (edited+("source" to "   ")) to 400,
                (edited+("source" to "长".repeat(201))) to 400
            ))assertEquals(code,assertFailsWith<ZZException>{service.confirm(invalid,root)}.code)
            assertEquals(403,assertFailsWith<ZZException>{service.confirm(edited,staff)}.code)
            RecruitmentDb.execute("update hr_job set status='closed' where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+ids[1])
            assertEquals(409,assertFailsWith<ZZException>{service.confirm(edited,root)}.code)
            RecruitmentDb.execute("update hr_job set status='published' where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+ids[1])
            val unchanged=service.detail(intakeId,root)
            assertEquals(original["jobId"],unchanged["jobId"]);assertEquals(original["source"],unchanged["source"]);assertEquals(original["revision"],unchanged["revision"])
            assertNull(unchanged["applicationRecordId"]);assertEquals(0,RecruitmentDb.query("select count(*) as n from hr_resume_version",emptyList()).single()["n"].toString().toInt())
            val appId=JobRules.positiveId(service.confirm(edited,root)["id"])
            val saved=service.detail(intakeId,root)
            assertEquals(ids[1].toString(),saved["jobId"].toString());assertEquals("核对后的内推来源",saved["source"])
            val app=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",appId,"job_id,job_version_id,policy_id,state,snapshot::text as snapshot")
            assertEquals(ids[1].toString(),app["jobId"].toString());assertEquals(jobs.detail(ids[1])["publishedVersionId"].toString(),app["jobVersionId"].toString());assertEquals("screening_pending",app["state"])
            val snapshot=RecruitmentDb.jsonMap(app["snapshot"])
            assertEquals("核对合成岗位2（非真实招聘）",RecruitmentDb.jsonMap(snapshot["job"])["title"]);assertEquals("核对后的内推来源",snapshot["sourceDescription"])
            val policy=RecruitmentDb.query("select id,snapshot::text as snapshot from hr_recruitment_policy where tenant_id=? and application_id=? and job_id=? and kind='job' and status='published' order by version_no desc limit 1",RecruitmentDb.scope+ids[1]).firstOrNull()
            assertEquals(policy?.get("id")?.toString(),app["policyId"]?.toString());assertEquals(RecruitmentDb.jsonMap(policy?.get("snapshot")),RecruitmentDb.jsonMap(snapshot["policy"]))
            val event=RecruitmentDb.query("select reason,payload::text as payload from hr_application_event where application_record_id=?",listOf(appId)).single()
            val payload=RecruitmentDb.jsonMap(event["payload"])
            assertEquals("核对后的内推来源",event["reason"]);assertEquals(ids[0].toString(),payload["originalJobId"].toString());assertEquals("原始合成来源",payload["originalSource"])
            assertEquals(true,service.confirm(edited,root)["duplicate"])
            assertEquals(409,assertFailsWith<ZZException>{service.confirm(edited+("jobId" to ids[0]),root)}.code)
            assertEquals(409,assertFailsWith<ZZException>{service.confirm(edited+("source" to "再次修改"),root)}.code)
            assertEquals(1,RecruitmentDb.query("select count(*) as n from hr_application_event where application_record_id=?",listOf(appId)).single()["n"].toString().toInt())
            for(fields in listOf(emptyMap(),mapOf("source" to "仅修改来源"),mapOf("jobId" to ids[1]))){
                val legacy=prepare()+fields
                val legacyApp=JobRules.positiveId(service.confirm(legacy,root)["id"])
                val row=service.detail(JobRules.positiveId(legacy["id"]),root)
                assertEquals((fields["jobId"]?:ids[0]).toString(),row["jobId"].toString());assertEquals(fields["source"]?:"原始合成来源",row["source"])
                assertEquals(legacyApp.toString(),row["applicationRecordId"].toString());assertEquals(true,service.confirm(legacy,root)["duplicate"])
            }
        } finally {
            try {
                RecruitmentDb.execute(getSysDb(),"delete from zz_user_role where user_id=?",listOf(staffId))
                RecruitmentDb.execute(getSysDb(),"delete from zz_tenant_application_user where user_id=?",listOf(staffId))
                RecruitmentDb.execute(getSysDb(),"delete from zz_user where id=?",listOf(staffId))
            } finally {try{fixture.close()}finally{try{Solon.stopBlock()}finally{redis?.shutdown(0,5,java.util.concurrent.TimeUnit.SECONDS)}}}
        }
    }
}
