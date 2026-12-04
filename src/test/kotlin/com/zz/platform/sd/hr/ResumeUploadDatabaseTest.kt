package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.AgentCallService
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import org.noear.solon.core.handle.UploadedFile
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class ResumeUploadDatabaseTest {
    @Test fun `trusted openid document submission and automatic structured saving survive browser logout`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--solon.env=test"))
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        val identity=Solon.context().getBean(WechatIdentity::class.java);val auth=Solon.context().getBean(CandidateAuth::class.java)
        val assets=Solon.context().getBean(AssetService::class.java);val parser=Solon.context().getBean(ResumeParsingService::class.java)
        val submissions=Solon.context().getBean(ResumeUploadSubmission::class.java);val applications=Solon.context().getBean(ApplicationService::class.java)
        val ledger=Solon.context().getBean(AgentCallService::class.java)
        val candidates=mutableListOf<Long>();val calls=mutableListOf<Long>()
        val stamp=UUID.randomUUID().toString().replace("-","").take(12);val appid="wxSyntheticUpload$stamp";val openid="synthetic_upload_$stamp"
        try {
            val cid=identity.resolve(appid,openid,null);candidates+=cid
            val foreign=identity.resolve(appid,"synthetic_foreign_$stamp",null);candidates+=foreign
            val actor=RecruitmentDb.Actor(cid,"合成微信上传（非真人）","candidate")
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_candidate",cid,mapOf("name" to actor.name),RecruitmentDb.system)}
            fun session():Long=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_candidate_session",mapOf("candidateId" to cid,"identityProvider" to "wechat_mp","identityAppid" to appid,"tokenHash" to auth.hash(auth.secret()),"csrfHash" to auth.hash(auth.secret()),"expiresAt" to RecruitmentDb.now().plusHours(1)),actor)}
            val sid=session();CandidateHolder.set(CandidateHolder.Principal(cid,actor.name,sid,"wechat_mp"))
            val policy=RecruitmentDb.query("select id from hr_recruitment_policy where tenant_id=? and application_id=? and kind='privacy' and status='published' order by version_no desc limit 1",RecruitmentDb.scope).single()
            RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_consent",mapOf("candidateId" to cid,"policyId" to JobRules.positiveId(policy["id"]),"purpose" to "recruitment","accepted" to true),actor)}
            val job=RecruitmentDb.query("select id,published_version_id from hr_job where tenant_id=? and application_id=? and archived=false and status='published' and job_code like 'CAMPUS2026_%' order by id limit 1",RecruitmentDb.scope).single()
            val bytes=requireNotNull(javaClass.getResourceAsStream("/hr-ai-fixtures/synthetic-resume.pdf")).use{it.readAllBytes()}+"\n% synthetic upload $stamp\n".toByteArray()
            val request=mapOf("fileName" to "synthetic-background-$stamp.pdf","size" to bytes.size,"purpose" to "resume","jobId" to job["id"],"isReferral" to true,"referrerName" to " 合成推荐人 ")
            assertEquals(400,assertFailsWith<ZZException>{assets.uploadTicket(request+("openid" to "forged"),actor)}.code)
            assertEquals(400,assertFailsWith<ZZException>{assets.uploadTicket(request+("referrerName" to "  "),actor)}.code)
            val permit=assets.uploadTicket(request,actor)
            var assetId=0L;var parseId=0L
            val uploaded=assets.upload(permit["ticket"].toString(),UploadedFile("application/pdf",bytes.inputStream(),request["fileName"].toString())){db,id,owner->
                assetId=id
                val before=RecruitmentDb.jsonMap(RecruitmentDb.row(db,"hr_asset",id,"upload_context::text as upload_context")["uploadContext"])
                assertEquals(openid,before["wechatOpenid"],"Identity is saved before enqueue")
                assertEquals(appid,before["wechatAppid"])
                assertEquals(true,before["isReferral"]);assertEquals("合成推荐人",before["referrerName"])
                parseId=parser.enqueueTask(db,mapOf("assetId" to id),owner)
                // Hold this synthetic task in the upload transaction, so a live worker cannot call a real model.
                RecruitmentDb.update(db,"hr_resume_parse",parseId,mapOf("state" to "running","leaseUntil" to RecruitmentDb.now().plusHours(1)),RecruitmentDb.system)
                submissions.prepare(db,id,parseId,owner);parseId
            }
            val app=JobRules.positiveId(uploaded["applicationRecordId"])
            assertEquals(true,uploaded["autoSubmitted"])
            val initialSnapshot=RecruitmentDb.jsonMap(applications.owned(RecruitmentDb.db(),app,actor)["snapshot"])
            assertEquals(true,initialSnapshot["isReferral"]);assertEquals("合成推荐人",initialSnapshot["referrerName"])
            assertEquals("resume_pending",applications.owned(RecruitmentDb.db(),app,actor)["state"])
            assertEquals(job["publishedVersionId"].toString(),applications.owned(RecruitmentDb.db(),app,actor)["jobVersionId"].toString())
            assertEquals(1,parser.uploads(actor).size)
            assertEquals(0,parser.uploads(RecruitmentDb.Actor(foreign,"其它合成身份","candidate")).size)
            assertEquals(403,assertFailsWith<ZZException>{parser.detail(parseId,RecruitmentDb.Actor(foreign,"其它合成身份","candidate"))}.code)
            assertEquals(401,run{
                CandidateHolder.set(CandidateHolder.Principal(cid,actor.name,sid+1000,"wechat_mp"))
                assertFailsWith<ZZException>{assets.uploadTicket(request,actor)}.code
            })
            CandidateHolder.set(CandidateHolder.Principal(cid,actor.name,sid,"wechat_mp"))
            val failedPermit=assets.uploadTicket(request+mapOf("fileName" to "synthetic-rollback-$stamp.pdf"),actor)
            assertFailsWith<ZZException>{assets.upload(failedPermit["ticket"].toString(),UploadedFile("application/pdf",bytes.inputStream(),"synthetic-rollback-$stamp.pdf")){_,_,_->throw ZZException(code=503,message="合成排队失败")}}
            assertEquals(1,parser.uploads(actor).size,"Queue failure rolls back the file record as well")
            assertNull(RecruitmentDb.query("select used_at from hr_asset_ticket where tenant_id=? and application_id=? and token_hash=?",RecruitmentDb.scope+auth.hash(failedPermit["ticket"].toString())).single()["usedAt"])
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_candidate_session",sid,mapOf("revokedAt" to RecruitmentDb.now()),actor)}
            CandidateHolder.clear()
            val output=mapOf<String,Any?>("baseInfo" to mapOf("name" to "合成解析申请者（非真人）","gender" to "女","phone" to "19900000001"),"jobIntent" to mapOf("targetPosition" to "测试工程师","expectedLocation" to "宁波","salaryMin" to "8k","salaryMax" to "12k"),"education" to listOf(mapOf("school" to "合成大学","degree" to "bachelor","major" to "计算机")),"workExperience" to listOf(mapOf("company" to "合成公司","position" to "测试")),"projects" to listOf(mapOf("name" to "合成项目")),"skills" to listOf("SQL"),"certificates" to listOf(mapOf("name" to "合成证书")),"supplementary" to mapOf("note" to "合成资料"),"otherInfo" to mapOf("note" to "额外合成信息"),"resumeText" to "合成结构化简历（非真人）")
            RecruitmentDb.tx{db->
                submissions.lockParents(db,assetId,cid)
                RecruitmentDb.update(db,"hr_resume_parse",parseId,mapOf("state" to "needs_review","output" to RecruitmentDb.encode(output),"leaseUntil" to null)+ResumeRecord.storage(ResumeRecord.data(null,output)),RecruitmentDb.system)
                submissions.finish(db,assetId,parseId,1,output)
                submissions.finish(db,assetId,parseId,1,output)
            }
            assertEquals(cid,identity.resolve(appid,openid,null),"Returning with the same openid finds the same records")
            CandidateHolder.set(CandidateHolder.Principal(cid,actor.name,session(),"wechat_mp"))
            val record=parser.uploads(actor,assetId).single()
            assertEquals(app.toString(),record["submittedApplicationId"])
            assertEquals("已解析保存",record["stateLabel"])
            val result=applications.owned(RecruitmentDb.db(),app,actor)
            assertEquals("screening_pending",result["state"])
            val parsedSnapshot=RecruitmentDb.jsonMap(result["snapshot"])
            assertEquals(true,parsedSnapshot["isReferral"]);assertEquals("合成推荐人",parsedSnapshot["referrerName"])
            assertEquals(2,result["revision"])
            val saved=RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_version",JobRules.positiveId(record["resumeVersionId"]),"id,resume_name,gender,resume_phone,education_level,school,major,work_experience,target_job,intended_location,salary_min,salary_max,resume_reviewed,"+ResumeRecord.selectColumns)
            val data=ResumeRecord.fromRow(saved);assertEquals(ResumeRecord.parts.keys,data.keys)
            assertEquals("合成解析申请者（非真人）",saved["resumeName"]);assertEquals("女",saved["gender"]);assertEquals("19900000001",saved["resumePhone"])
            assertEquals("合成大学",saved["school"]);assertEquals("计算机",saved["major"]);assertEquals("测试工程师",saved["targetJob"]);assertEquals("宁波",saved["intendedLocation"])
            assertEquals(0,saved["salaryMin"].toString().toBigDecimal().compareTo("8000".toBigDecimal()))
            assertEquals(false,saved["resumeReviewed"])
            assertEquals(2,applications.resumes(actor).size,"Raw document and extracted result remain separate versions")
            assertEquals("model_extracted",RecruitmentDb.row(RecruitmentDb.db(),"hr_candidate",cid,"contact_status")["contactStatus"])
            assertTrue(RecruitmentDb.query("select id from hr_ai_execution where tenant_id=? and application_id=? and application_record_id=?",RecruitmentDb.scope+app).isEmpty(),"Submission does not silently run screening")
            val version=RecruitmentDb.query("select v.id,v.agent_id from hr_resume_parse p join hr_agent_version v on v.id=p.agent_version_id where p.tenant_id=? and p.application_id=? and p.id=?",RecruitmentDb.scope+parseId).single()
            val step=ledger.start(JobRules.positiveId(version["agentId"]),JobRules.positiveId(version["id"]),"parse","candidate_resume",parseId,1,1,prompt="合成关联校验，不调用模型",input=mapOf("syntheticFixture" to true),model=mapOf("name" to "合成关联（未调用模型）"));calls+=step
            assertTrue(ledger.source("application",app).any{it["id"].toString()==step.toString()},"Staff application feed includes its resume parser call")
        } finally {
            CandidateHolder.clear()
            try{RecruitmentDb.tx{db->
                calls.forEach{id->RecruitmentDb.execute(db,"delete from hr_agent_step_execution where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+id)}
                candidates.forEach{cid->
                    val rows=RecruitmentDb.query(db,"select storage_key from hr_asset where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+cid)
                    rows.forEach{row->val key=row["storageKey"].toString();if(Regex("[a-f0-9-]{36}").matches(key))Files.deleteIfExists(Path.of(".local/private-assets",key))}
                    for(table in listOf("hr_application_event","hr_application","hr_resume_version","hr_resume_parse","hr_asset_ticket","hr_asset","hr_consent","hr_candidate_session","hr_candidate_identity")){
                        val where=if(table=="hr_application_event")"application_record_id in (select id from hr_application where tenant_id=? and application_id=? and candidate_id=?)"else"candidate_id=?"
                        val params=RecruitmentDb.scope+(if(table=="hr_application_event")RecruitmentDb.scope+cid else listOf(cid))
                        RecruitmentDb.execute(db,"delete from $table where tenant_id=? and application_id=? and $where",params)
                    }
                    RecruitmentDb.execute(db,"delete from hr_candidate where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+cid)
                }
            }}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
        }
    }
}
