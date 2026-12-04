package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import org.noear.solon.core.handle.UploadedFile
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Own disposable schema, no real applicants or model configuration and no provider execution. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class OfflineAsyncIntakeDatabaseTest {
    @Test fun `complete grouped upload is immediately visible and durable recovery does not depend on a browser`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38101","--dubbo.protocol.port=22301","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val fixture=IsolatedRecruitmentFixture()
        val assets=Solon.context().getBean(AssetService::class.java);val offline=Solon.context().getBean(OfflineResumeService::class.java)
        val parser=Solon.context().getBean(ResumeParsingService::class.java);val jobs=Solon.context().getBean(JobRepository::class.java)
        val root=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
        val hr=RecruitmentDb.Actor(JobRules.positiveId(root["id"]),root["name"].toString(),"employee")
        val paths=mutableListOf<Path>();val stamp=UUID.randomUUID().toString().take(8)
        fun rows(result:Map<String,Any?>)=(result["data"] as List<*>).map{RecruitmentDb.jsonMap(it)}
        try {
            val category=RecruitmentDb.query("select c.id from hr_job_category c join hr_job_category p on p.id=c.parent_id where c.tenant_id=? and c.application_id=? and c.status='enabled' and p.status='enabled' order by c.id limit 1",RecruitmentDb.scope).single()
            val job=jobs.save(mapOf("jobCode" to "ASYNC_$stamp","title" to "异步收录合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"location" to "合成地点","headcount" to 1,"targetType" to "any","education" to "any","responsibilities" to "验证异步收录","requirements" to "仅合成资料","categoryId" to category["id"],"firstInterviewMode" to "human"),JobAccess.Actor(hr.id,hr.name))
            val jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(hr.id,hr.name))
            val bytes=requireNotNull(javaClass.getResourceAsStream("/hr-ai-fixtures/synthetic-resume.png")).use{it.readAllBytes()}
            val hash=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
            val files=(1..2).map{mapOf("key" to "p$it","fileName" to "async-$stamp-$it.png","size" to bytes.size,"sha256" to hash)}
            val input=mapOf("jobId" to jobId,"source" to "异步合成验证","importKey" to "async-$stamp","files" to files)
            val prepared=offline.prepare(input,hr);val intakeId=JobRules.positiveId(prepared["id"])
            val permits=(prepared["pages"] as List<*>).map{RecruitmentDb.jsonMap(it)}
            fun upload(index:Int):Map<String,Any?> {val permit=RecruitmentDb.jsonMap(permits[index]["permit"]);val result=assets.upload(permit["ticket"].toString(),UploadedFile("image/png",bytes.inputStream(),files[index]["fileName"].toString()));val asset=RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(result["id"]),"storage_key");paths.add(Path.of(".local/private-assets",asset["storageKey"].toString()));return result}
            assertTrue(rows(offline.list(mapOf("ids" to listOf(intakeId)),hr)).isEmpty())
            val first=upload(0);assertEquals(false,first["offlineReady"])
            assertTrue(rows(offline.list(mapOf("ids" to listOf(intakeId)),hr)).isEmpty(),"One page is not yet an intake record")
            val last=upload(1);assertEquals(true,last["offlineReady"]);assertEquals(intakeId.toString(),last["offlineResumeId"].toString())
            assertEquals(first["id"],last["resumeAssetId"],"Auto parsing targets the complete document's first page")
            val uploaded=rows(offline.list(emptyMap(),hr)).single();assertEquals("uploaded",uploaded["processingState"])
            assertNull(uploaded["parseId"]);assertTrue((uploaded["actions"] as List<*>).contains("parse"))
            assertEquals(1,rows(offline.list(mapOf("processingState" to "uploaded"),hr)).size)
            val assetId=JobRules.positiveId(last["resumeAssetId"])
            // The old browser parse request is deliberately never made. A fresh service recovers the outbox.
            val restarted=ResumeParsingService(Solon.context().getBean(AgentService::class.java),Solon.context().getBean(ModelService::class.java),assets,Solon.context().getBean(ResumeDocuments::class.java),Solon.context().getBean(AgentCallService::class.java),Solon.context().getBean(ResumeUploadSubmission::class.java))
            val taskId=try{restarted.enqueueOfflineUploads(assetId).single()}finally{restarted.destroy()}
            val complete=offline.detail(intakeId,hr);assertEquals("blocked",complete["processingState"],"Missing model never undoes a successful upload")
            assertEquals(taskId.toString(),RecruitmentDb.jsonMap(complete["parse"])["id"].toString())
            assertEquals(listOf("detail","retry","review"),complete["actions"])
            assertTrue(parser.enqueueOfflineUploads(assetId).isEmpty())
            assertTrue(rows(offline.list(mapOf("processingState" to "uploaded"),hr)).isEmpty())
            assertEquals(1,rows(offline.list(mapOf("processingState" to "blocked"),hr)).size)
            // Retry uses current revisions, and a stale second submission cannot enqueue again.
            val retry=mapOf("id" to intakeId,"expectedRevision" to complete["revision"],"parseId" to taskId,"parseRevision" to 1)
            assertEquals(2,RecruitmentDb.jsonMap(offline.parse(retry,hr)["parse"])["revision"])
            assertEquals(409,assertFailsWith<ZZException>{offline.parse(retry,hr)}.code)
            // A second document proves that simultaneous background wakeups only create one task.
            val second=offline.prepare(mapOf("jobId" to jobId,"source" to "异步合成验证","importKey" to "second-$stamp","fileName" to "single-$stamp.png","size" to bytes.size),hr)
            val permit=RecruitmentDb.jsonMap(second["permit"]);val single=assets.upload(permit["ticket"].toString(),UploadedFile("image/png",bytes.inputStream(),"single-$stamp.png"))
            val singleId=JobRules.positiveId(single["id"]);val key=RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",singleId,"storage_key")["storageKey"].toString();paths.add(Path.of(".local/private-assets",key))
            assertEquals(true,single["offlineReady"])
            val pool=Executors.newFixedThreadPool(2)
            try{val runs=List(2){pool.submit<List<Long>>{parser.enqueueOfflineUploads(singleId)}};assertEquals(1,runs.sumOf{it.get(10,TimeUnit.SECONDS).size})}finally{pool.shutdownNow()}
            assertEquals(2,RecruitmentDb.query("select id from hr_resume_parse where tenant_id=? and application_id=?",RecruitmentDb.scope).size)
            assertTrue(RecruitmentDb.query("select id from hr_agent_step_execution",emptyList()).isEmpty())
            assertTrue(RecruitmentDb.query("select id from hr_agent_task",emptyList()).isEmpty(),"No provider requests were executed")
            // A historical upload without the opt-in marker is not silently picked up on deployment.
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_asset",assetId,mapOf("uploadContext" to "{}"),hr)}
            assertEquals(403,assertFailsWith<ZZException>{RecruitmentDb.tx{db->parser.enqueueTask(db,mapOf("assetId" to assetId),RecruitmentDb.system)}}.code)
            // Confirmed intake must be screened before the optional binding action is available.
            val current=offline.detail(intakeId,hr)
            val applicationId=JobRules.positiveId(offline.confirm(mapOf("id" to intakeId,"expectedRevision" to current["revision"],"name" to "绑定门禁合成候选人（非真人）","phone" to "19900000001","resumeText" to "仅合成资料","parseRevision" to RecruitmentDb.jsonMap(current["parse"])["revision"],"confirmed" to true),hr)["id"])
            fun detail()=offline.detail(intakeId,hr)
            fun listed()=rows(offline.list(mapOf("ids" to listOf(intakeId)),hr)).single()
            fun issue()=offline.code(mapOf("id" to intakeId,"expectedRevision" to detail()["revision"]),hr)
            assertEquals("待初筛",detail()["processingLabel"])
            assertEquals(listOf("detail","withdraw"),detail()["actions"]);assertEquals(detail()["actions"],listed()["actions"])
            assertEquals(409,assertFailsWith<ZZException>{issue()}.code)
            val auth=Solon.context().getBean(CandidateAuth::class.java)
            val candidate=RecruitmentDb.tx{db->
                val cid=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "合成认领主体（非真人）","profile" to "{}","status" to "active","revision" to 1),hr)
                RecruitmentDb.insert(db,"hr_candidate_identity",mapOf("candidateId" to cid,"provider" to "wechat_mp","appid" to "wx_synthetic_binding","openid" to "synthetic_$stamp"),hr)
                val policy=RecruitmentDb.query(db,"select id from hr_recruitment_policy where tenant_id=? and application_id=? and kind='privacy' and status='published' order by version_no desc limit 1",RecruitmentDb.scope).first()
                RecruitmentDb.insert(db,"hr_consent",mapOf("candidateId" to cid,"policyId" to JobRules.positiveId(policy["id"]),"purpose" to "recruitment","accepted" to true),hr)
                // Simulate an old, prematurely issued code without changing any real records.
                RecruitmentDb.update(db,"hr_offline_resume",intakeId,mapOf("claimHash" to auth.hash("ABCDEFGHJKLMNPQR"),"claimPhone" to "19900000001","expiresAt" to RecruitmentDb.now().plusHours(1)),hr)
                RecruitmentDb.Actor(cid,"合成认领主体（非真人）","candidate")
            }
            CandidateHolder.set(CandidateHolder.Principal(candidate.id,candidate.name,0,"wechat_mp"))
            fun claim(code:Any?)=offline.claim(mapOf("phone" to "19900000001","code" to code,"confirmed" to true),candidate)
            assertEquals(400,assertFailsWith<ZZException>{claim("ABCDEFGHJKLMNPQR")}.code)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",applicationId,mapOf("state" to "screening_manual"),hr)}
            assertEquals("待初筛复核",detail()["processingLabel"]);assertFalse((detail()["actions"] as List<*>).contains("code"))
            assertEquals(409,assertFailsWith<ZZException>{issue()}.code)
            Solon.context().getBean(RecruitmentService::class.java).screen(mapOf("id" to applicationId,"expectedRevision" to 1,"decision" to "pass"),hr)
            assertEquals(true,detail()["screeningPassed"]);assertEquals("初筛已通过",detail()["processingLabel"])
            assertEquals(detail()["actions"],listed()["actions"]);assertTrue((listed()["actions"] as List<*>).contains("code"))
            val listConfig=RecruitmentDb.jsonMap(javaClass.getResource("/dataset-settings/hr/recruitment.applications.json")!!.readText())
            val joins=RecruitmentDb.jsonMap(listConfig["joins"])
            val select=(joins["cols"] as List<*>).joinToString(",")
            val from=(joins["joins"] as List<*>).joinToString(" "){val join=RecruitmentDb.jsonMap(it);"${join["type"]} join ${join["table"]} ${join["alias"]} on ${join["conditions"]}"}
            fun applicationListRow()=RecruitmentDb.query("select $select from hr_application t1 $from where t1.tenant_id=? and t1.application_id=? and t1.id=?",RecruitmentDb.scope+applicationId).single()
            val oldCode=issue();val code=issue()
            assertEquals(code["code"],applicationListRow()["bindingCode"],"Current code remains visible after refreshing the list")
            assertEquals(intakeId.toString(),applicationListRow()["offlineResumeId"])
            assertEquals(code["revision"].toString(),applicationListRow()["offlineRevision"].toString())
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_offline_resume",intakeId,mapOf("expiresAt" to RecruitmentDb.now().minusMinutes(1)),hr)}
            assertNull(applicationListRow()["bindingCode"],"Expired codes do not appear in the application list")
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_offline_resume",intakeId,mapOf("expiresAt" to RecruitmentDb.now().plusHours(1)),hr)}
            assertTrue(Regex("[0-9]{6}").matches(code["code"].toString()));assertNotEquals(oldCode["code"],code["code"])
            assertEquals(400,assertFailsWith<ZZException>{claim(oldCode["code"])}.code)
            assertEquals(409,assertFailsWith<ZZException>{offline.code(mapOf("id" to intakeId,"expectedRevision" to oldCode["revision"]),hr)}.code)
            for(ended in listOf("closed","withdrawn","not_hired","hired")){
                RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",applicationId,mapOf("state" to ended),hr)}
                assertNull(applicationListRow()["bindingCode"],"Finished applications hide the code");assertFalse((listed()["actions"] as List<*>).contains("code"));assertEquals(409,assertFailsWith<ZZException>{issue()}.code)
                assertEquals(400,assertFailsWith<ZZException>{claim(code["code"])}.code)
            }
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",applicationId,mapOf("state" to "waiting_interview","archived" to true),hr)}
            assertEquals(409,assertFailsWith<ZZException>{issue()}.code)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_application",applicationId,mapOf("archived" to false),hr)}
            val claimers=Executors.newFixedThreadPool(2)
            try {
                val outcomes=(1..2).map{claimers.submit<Boolean>{
                    CandidateHolder.set(CandidateHolder.Principal(candidate.id,candidate.name,0,"wechat_mp"))
                    try{assertEquals(true,claim(code["code"])["claimed"]);true}
                    catch(e:ZZException){assertEquals(400,e.code);false}
                    finally{CandidateHolder.clear()}
                }}
                assertEquals(1,outcomes.count{it.get(30,TimeUnit.SECONDS)},"Only one concurrent request consumes the binding code")
            } finally {claimers.shutdownNow()}
            assertNull(applicationListRow()["bindingCode"])
            assertEquals("claimed",applicationListRow()["offlineState"])
            assertNull(RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",intakeId,"id,claim_code")["claimCode"],"Claiming clears the saved code")
            val claimed=Solon.context().getBean(ApplicationService::class.java).owned(RecruitmentDb.db(),applicationId,candidate)
            assertEquals("waiting_interview",claimed["state"]);assertEquals("2",claimed["revision"].toString())
            assertEquals(listOf("detail","withdraw"),detail()["actions"])
            CandidateHolder.clear()

        } finally {
            CandidateHolder.clear()
            try{paths.forEach{Files.deleteIfExists(it)};fixture.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
        }
    }
}
