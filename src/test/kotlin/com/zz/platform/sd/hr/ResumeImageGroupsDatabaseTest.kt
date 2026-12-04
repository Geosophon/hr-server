package com.zz.platform.sd.hr

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.AgentCallService
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import org.noear.solon.core.handle.UploadedFile
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Only isolated synthetic records; neither the grouping queue nor a real model is executed. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class ResumeImageGroupsDatabaseTest {
    @Test fun `multi image intake preserves manifest order retries ownership and grouping review`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--hr.offer.documents.enabled=false","--hr.agent-queue.enabled=false","--hr.agent-queue.scope=fixture_ResumeImageGroups","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val offline=Solon.context().getBean(OfflineResumeService::class.java);val assets=Solon.context().getBean(AssetService::class.java)
        val grouping=Solon.context().getBean(ResumeGroupingService::class.java);val calls=Solon.context().getBean(AgentCallService::class.java)
        val root=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
        val actor=RecruitmentDb.Actor(JobRules.positiveId(root["id"]),root["name"].toString(),"employee")
        val foreign=RecruitmentDb.Actor(RecruitmentDb.id(),"无权限合成员工","employee")
        val stamp=UUID.randomUUID().toString();val callsCreated=mutableListOf<Long>();var intakeId:Long?=null;var candidateId:Long?=null
        val bytes=requireNotNull(javaClass.getResourceAsStream("/hr-ai-fixtures/synthetic-resume.png")).use{it.readAllBytes()}
        val sha=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
        try {
            val job=RecruitmentDb.query("select id from hr_job where tenant_id=? and application_id=? and archived=false and status='published' order by id limit 1",RecruitmentDb.scope).single()
            val pages=listOf("c","a","b").map{mapOf("key" to it,"fileName" to "synthetic-$it-$stamp.png","size" to bytes.size,"sha256" to sha)}
            val request=mapOf("jobId" to job["id"],"source" to "分组测试（非真人）","importKey" to "synthetic-group-$stamp","files" to pages)
            assertFalse(HrAccess.hasButton(foreign,"applicationList","offlinePrepare"))
            val prepared=offline.prepare(request,actor);val id=JobRules.positiveId(prepared["id"]);intakeId=id
            val record=RecruitmentDb.row(RecruitmentDb.db(),"hr_offline_resume",id,"candidate_id")
            val cid=JobRules.positiveId(record["candidateId"]);candidateId=cid
            fun entries(result:Map<String,Any?>)=(result["pages"] as List<*>).map{RecruitmentDb.jsonMap(it)}
            val permits=entries(prepared)
            fun upload(page:Map<String,Any?>,content:ByteArray=bytes){val permit=RecruitmentDb.jsonMap(page["permit"]);val spec=pages.single{it["key"]==page["key"]};assets.upload(permit["ticket"].toString(),UploadedFile("image/png",content.inputStream(),spec["fileName"].toString()))}
            upload(permits[2]);upload(permits[0])
            assertEquals("awaiting_file",offline.detail(id,actor)["state"])
            assertEquals(409,assertFailsWith<ZZException>{offline.parse(mapOf("id" to id),actor)}.code)
            val retry=offline.prepare(request,actor);assertEquals(id.toString(),retry["id"].toString())
            assertEquals(2,entries(retry).count{it["assetId"]!=null});assertEquals(1,entries(retry).count{it["permit"]!=null})
            assertEquals(409,assertFailsWith<ZZException>{offline.prepare(request+("files" to pages.reversed()),actor)}.code)
            assertEquals(409,assertFailsWith<ZZException>{offline.prepare(request.filterKeys{it!="files"}+mapOf("fileName" to pages[0]["fileName"],"size" to bytes.size),actor)}.code)
            assertEquals(401,assertFailsWith<ZZException>{upload(permits[0])}.code,"A consumed upload ticket cannot be reused")
            val remaining=entries(retry).single{it["permit"]!=null}
            val corrupt=bytes.copyOf();corrupt[corrupt.lastIndex]=(corrupt.last().toInt() xor 1).toByte()
            assertEquals(409,assertFailsWith<ZZException>{upload(remaining,corrupt)}.code)
            upload(remaining)
            val detail=offline.detail(id,actor);assertEquals("awaiting_review",detail["state"])
            val savedPages=(detail["pages"] as List<*>).map{RecruitmentDb.jsonMap(it)}
            assertEquals(pages.map{it["fileName"]},savedPages.map{it["fileName"]})
            assertTrue(entries(offline.prepare(request,actor)).all{it["permit"]==null})
            val primary=JobRules.positiveId(detail["assetId"]);val owner=RecruitmentDb.Actor(cid,"合成候选人","candidate")
            val rootAsset=assets.resumeBytes(primary,owner).first
            val images=assets.resumeImages(rootAsset,owner)
            assertEquals(pages.map{it["fileName"]},images.map{it.first["fileName"]});assertTrue(images.all{it.second.contentEquals(bytes)})
            assertEquals(403,assertFailsWith<ZZException>{assets.resumeBytes(JobRules.positiveId(savedPages[1]["assetId"]),RecruitmentDb.Actor(cid+1,"其它候选人","candidate"))}.code)
            HrAccess.asset(foreign,JobRules.positiveId(savedPages[1]["assetId"]))
            savedPages.forEach{
                val permit=assets.downloadTicket(JobRules.positiveId(it["assetId"]),actor)
                assertNotNull(permit["ticket"])
                val manifest=(permit["files"] as List<*>).map{RecruitmentDb.jsonMap(it)}
                assertEquals(savedPages.map{it["assetId"].toString()},manifest.map{it["assetId"].toString()})
                assertEquals(pages.map{it["fileName"]},manifest.map{it["fileName"]})
            }
            val parser=RecruitmentDb.query("select id from hr_agent where tenant_id=? and application_id=? and kind='parse'",RecruitmentDb.scope).single()
            val output=mapOf("pages" to listOf("a","b").map{mapOf("key" to it,"name" to "合成姓名","phone" to "19900000001","email" to "")},"groups" to listOf(mapOf("pageKeys" to listOf("b","a"),"label" to "合成简历","basis" to "identity","reason" to "相同本人电话","evidence" to listOf("a","b").map{mapOf("key" to it,"quote" to "本人电话19900000001")})),"unassigned" to emptyList<Any>())
            val call=calls.start(JobRules.positiveId(parser["id"]),null,"parse","offline_grouping",actor.id,1,prompt="合成分组结果验证，不调用模型",input=mapOf("jobId" to job["id"],"ownerId" to actor.id.toString(),"files" to listOf(mapOf("key" to "a"),mapOf("key" to "b"))),model=emptyMap(),actor=actor);callsCreated+=call
            assertEquals("queued",grouping.status(mapOf("action" to "groupStatus","callId" to call),actor)["state"])
            assertEquals(403,assertFailsWith<ZZException>{grouping.status(mapOf("action" to "groupStatus","callId" to call),foreign)}.code)
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_agent_step_execution",call,mapOf("state" to "result_ready","output" to RecruitmentDb.encode(output)),actor)}
            val suggestion=grouping.status(mapOf("action" to "groupStatus","callId" to call),actor)
            assertEquals("succeeded",suggestion["state"]);assertEquals(true,RecruitmentDb.jsonMap(suggestion["suggestion"])["requiresHumanReview"])
            assertEquals("succeeded",grouping.status(mapOf("action" to "groupStatus","callId" to call),actor)["state"])
        } finally {
            try {
                RecruitmentDb.tx{db->
                    callsCreated.forEach{RecruitmentDb.execute(db,"delete from hr_agent_step_execution where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+it)}
                    candidateId?.let{cid->
                        val stored=RecruitmentDb.query(db,"select id,storage_key from hr_asset where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+cid)
                        stored.forEach{val key=it["storageKey"].toString();if(Regex("[a-f0-9-]{36}").matches(key))Files.deleteIfExists(Path.of(".local/private-assets",key));RecruitmentDb.execute(db,"delete from hr_audit where tenant_id=? and application_id=? and entity_type='asset' and entity_id=?",RecruitmentDb.scope+JobRules.positiveId(it["id"]))}
                        intakeId?.let{RecruitmentDb.execute(db,"delete from hr_offline_resume where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+it)}
                        for(table in listOf("hr_resume_parse","hr_asset_ticket","hr_asset"))RecruitmentDb.execute(db,"delete from $table where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+cid)
                        RecruitmentDb.execute(db,"delete from hr_candidate where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+cid)
                        assertTrue(RecruitmentDb.query(db,"select id from hr_candidate where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+cid).isEmpty())
                        assertTrue(RecruitmentDb.query(db,"select id from hr_asset_ticket where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+cid).isEmpty())
                        assertTrue(RecruitmentDb.query(db,"select id from hr_resume_parse where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+cid).isEmpty())
                    }
                }
            } finally {try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
        }
    }
}
