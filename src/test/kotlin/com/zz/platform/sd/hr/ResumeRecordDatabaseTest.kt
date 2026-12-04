package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class ResumeRecordDatabaseTest {
    @Test fun `online and offline confirmation preserve nine parts extracted facts and immutable edits`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val apps=Solon.context().getBean(ApplicationService::class.java);val offline=Solon.context().getBean(OfflineResumeService::class.java)
        val rootRow=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single();val root=RecruitmentDb.Actor(JobRules.positiveId(rootRow["id"]),rootRow["name"].toString(),"employee")
        val identities=Solon.context().getBean(WechatIdentity::class.java);val nonce=UUID.randomUUID().toString()
        val candidates=mutableListOf<Long>();val assets=mutableListOf<Long>();val parses=mutableListOf<Long>();val intakes=mutableListOf<Long>();val versions=mutableListOf<Long>();val applications=mutableListOf<Long>()
        val output=mapOf<String,Any?>("baseInfo" to mapOf("name" to "结构校验（非真人）","gender" to "女","phone" to "19900000001"),"jobIntent" to mapOf("position" to "合成智能体岗","location" to "上海","salaryExpectation" to "15-20K/月"),"education" to listOf(mapOf("school" to "合成大学","degree" to "硕士","major" to "计算机")),"workExperience" to listOf(mapOf("company" to "合成公司","position" to "实习生")),"projects" to listOf(mapOf("name" to "原始合成项目")),"skills" to listOf("Python"),"certificates" to emptyList<Any>(),"supplementary" to emptyMap<String,Any?>())
        val fixture=IsolatedRecruitmentFixture()
        try {
            for(mode in listOf("online","offline")){
                val cid=if(mode=="online")identities.resolve("wxSyntheticResume",nonce,null)else RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "待核对线下简历","profile" to "{}","revision" to 1,"status" to "offline"),root)}
                candidates+=cid
                val aid=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "synthetic-record.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),root)};assets+=aid
                val pid=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to cid,"assetId" to aid,"state" to "needs_review","revision" to 1,"attempts" to 0,"output" to RecruitmentDb.encode(output))+ResumeRecord.storage(ResumeRecord.data(null,output)),root)};parses+=pid
                val parsed=RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_parse",pid,"id,resume_name,gender,resume_phone,education_level,school,major,target_job,intended_location,salary_min,salary_max,"+ResumeRecord.selectColumns)
                assertEquals("女",parsed["gender"]);assertEquals("合成大学",parsed["school"]);assertEquals(0,BigDecimal(parsed["salaryMin"].toString()).compareTo(BigDecimal(15000)))
                val data=ResumeRecord.data(null,output)+( "projects" to listOf(mapOf("name" to "核对后合成项目")))+("otherInfo" to mapOf("notes" to "已核对补充"))
                val input=mapOf("assetId" to aid,"parseId" to pid,"parseRevision" to 1,"name" to "结构校验（非真人）","phone" to "19900000001","resumeData" to data,"confirmed" to true)
                val version:Long
                if(mode=="online"){
                    val actor=RecruitmentDb.Actor(cid,"合成微信候选人","candidate")
                    version=JobRules.positiveId(apps.confirmResume(input,actor)["id"]);versions+=version
                    assertEquals(true,apps.confirmResume(input,actor)["duplicate"])
                    assertEquals(409,assertFailsWith<ZZException>{apps.confirmResume(input+("resumeData" to data+("otherInfo" to mapOf("notes" to "不能改写旧版本"))),actor)}.code)
                }else{
                    val jobs=Solon.context().getBean(com.zz.platform.sd.hr.job.JobRepository::class.java)
                    val job=jobs.save(mapOf("jobCode" to "RECOVERY_${nonce.take(8)}","title" to "简历恢复合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "合成验证","requirements" to "仅合成资料","categoryId" to JobTestFixtures.categoryId(),"firstInterviewMode" to "human"),com.zz.platform.sd.hr.job.JobAccess.Actor(root.id,root.name))
                    jobs.publish(JobRules.positiveId(job["id"]),1,com.zz.platform.sd.hr.job.JobAccess.Actor(root.id,root.name))
                    val iid=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to cid,"jobId" to JobRules.positiveId(job["id"]),"assetId" to aid,"parseId" to pid,"source" to "合成结构验证","fileName" to "synthetic-record.pdf","importKey" to nonce,"state" to "awaiting_review","revision" to 1),root)};intakes+=iid
                    fun retryInput():Map<String,Any?> {
                        val record=offline.detail(iid,root);val parsed=RecruitmentDb.jsonMap(record["parse"])
                        return mapOf("id" to iid,"expectedRevision" to record["revision"],"parseId" to parsed["id"],"parseRevision" to parsed["revision"])
                    }
                    // Unknown results need an acknowledged recovery choice, not an ordinary retry.
                    RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",pid,mapOf("state" to "unknown"),root)}
                    val interrupted=retryInput()
                    assertEquals(400,assertFailsWith<ZZException>{offline.parse(interrupted+("resolution" to "manual"),root)}.code)
                    val manual=offline.parse(interrupted+mapOf("resolution" to "manual","confirmed" to true),root)
                    assertEquals("needs_manual",RecruitmentDb.jsonMap(manual["parse"])["state"])
                    assertEquals(interrupted["parseRevision"].toString().toInt()+1,RecruitmentDb.jsonMap(manual["parse"])["revision"])
                    assertEquals(listOf("detail","retry","review"),manual["actions"])
                    assertEquals(409,assertFailsWith<ZZException>{offline.parse(interrupted+mapOf("resolution" to "retry","confirmed" to true),root)}.code)
                    assertEquals(output,RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_parse",pid,"output::text as output")["output"]))
                    RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",pid,mapOf("state" to "unknown"),root)}
                    val interruptedAgain=retryInput()
                    val recovered=offline.parse(interruptedAgain+mapOf("resolution" to "retry","confirmed" to true),root)
                    assertTrue(RecruitmentDb.jsonMap(recovered["parse"])["state"] in setOf("pending","blocked"))
                    assertEquals(interruptedAgain["parseRevision"].toString().toInt()+1,RecruitmentDb.jsonMap(recovered["parse"])["revision"])
                    val recoveryAudits=RecruitmentDb.query("select founder,metadata::text as metadata from hr_audit where tenant_id=? and application_id=? and entity_type='offline_resume' and entity_id=? and operation='resolve_parse_unknown'",RecruitmentDb.scope+iid)
                    assertEquals(setOf("manual","retry"),recoveryAudits.map{RecruitmentDb.jsonMap(it["metadata"])["resolution"]}.toSet())
                    assertTrue(recoveryAudits.all{it["founder"].toString()==root.id.toString()})
                    for(state in listOf("blocked","failed","needs_manual","needs_review")){
                        RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",pid,mapOf("state" to state),root)}
                        val retry=retryInput();val restarted=offline.parse(retry,root);val parsed=RecruitmentDb.jsonMap(restarted["parse"])
                        assertTrue(parsed["state"] in setOf("pending","blocked"));assertEquals(retry["parseRevision"].toString().toInt()+1,parsed["revision"])
                        assertEquals(retry["expectedRevision"].toString().toInt()+1,restarted["revision"])
                        val retained=RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_parse",pid,"id,output::text as output,"+ResumeRecord.selectColumns)
                        assertEquals(output,RecruitmentDb.jsonMap(retained["output"]));assertEquals(ResumeRecord.data(null,output),ResumeRecord.fromRow(retained))
                        assertEquals(409,assertFailsWith<ZZException>{offline.parse(retry,root)}.code)
                        for(active in listOf("pending","running","unknown")){
                            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",pid,mapOf("state" to active),root)}
                            assertEquals(409,assertFailsWith<ZZException>{offline.parse(retryInput(),root)}.code)
                        }
                    }
                    RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",pid,mapOf("state" to "needs_review"),root)}
                    val latest=retryInput()
                    val checked=input.filterKeys{it !in setOf("assetId","parseId") }+mapOf("id" to iid,"expectedRevision" to latest["expectedRevision"],"parseRevision" to latest["parseRevision"])
                    assertEquals(409,assertFailsWith<ZZException>{offline.confirm(checked+("parseRevision" to 1),root)}.code)
                    val appId=JobRules.positiveId(offline.confirm(checked,root)["id"]);applications+=appId
                    assertEquals(409,assertFailsWith<ZZException>{offline.parse(latest,root)}.code)
                    val app=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",appId,"id,resume_version_id,snapshot::text as snapshot");version=JobRules.positiveId(app["resumeVersionId"]);versions+=version
                    val snapshot=RecruitmentDb.jsonMap(app["snapshot"])
                    assertEquals(data,RecruitmentDb.jsonMap(snapshot["resumeData"]));assertEquals("合成大学",RecruitmentDb.jsonMap(snapshot["resumeFields"])["school"])
                    assertEquals(true,offline.confirm(checked,root)["duplicate"])
                    assertEquals(409,assertFailsWith<ZZException>{offline.confirm(checked+("resumeData" to data+("otherInfo" to mapOf("notes" to "不能改写旧版本"))),root)}.code)
                }
                val saved=RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_version",version,"id,resume_name,gender,resume_phone,education_level,school,major,work_experience,target_job,intended_location,salary_min,salary_max,resume_reviewed,"+ResumeRecord.selectColumns)
                assertEquals(data,ResumeRecord.fromRow(saved));assertEquals(true,saved["resumeReviewed"]);assertEquals("硕士",saved["educationLevel"]);assertEquals("合成智能体岗",saved["targetJob"]);assertEquals("上海",saved["intendedLocation"])
                assertEquals(0,BigDecimal(saved["salaryMax"].toString()).compareTo(BigDecimal(20000)))
            }
        }finally{
            fun remove(table:String,column:String,ids:List<Long>){if(ids.isNotEmpty())RecruitmentDb.execute("delete from $table where tenant_id=? and application_id=? and $column in (${ids.joinToString{"?"}})",RecruitmentDb.scope+ids)}
            remove("hr_application_event","application_record_id",applications);remove("hr_audit","entity_id",intakes);remove("hr_offline_resume","id",intakes);remove("hr_application","id",applications)
            remove("hr_audit","entity_id",candidates);remove("hr_resume_version","id",versions);remove("hr_resume_parse","id",parses);remove("hr_asset","id",assets);remove("hr_candidate_identity","candidate_id",candidates);remove("hr_candidate","id",candidates)
            try{fixture.close()}finally{try{Solon.stopBlock()}finally{redis?.shutdown(0,5,java.util.concurrent.TimeUnit.SECONDS)}}
        }
    }
}
