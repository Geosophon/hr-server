package com.zz.platform.sd.hr

import com.sun.net.httpserver.HttpServer
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import org.noear.solon.core.handle.UploadedFile
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class OfflineRecommendationDatabaseTest {
    @Test fun `unknown job intake optionally recommends after parsing and exposes streaming calls before HR chooses job`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38129","--dubbo.protocol.port=22329","--hr.worker.enabled=false","--hr.mail-capture.enabled=false","--hr.agent-queue.enabled=false","--hr.agent-queue.scope=offline_recommend_fixture","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val fixture=IsolatedRecruitmentFixture()
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val recommended=CountDownLatch(1);val release=CountDownLatch(1)
        val parseCalls=AtomicInteger();val recommendCalls=AtomicInteger();val collecting=AtomicBoolean(false)
        val resume=mapOf<String,Any?>("baseInfo" to mapOf("name" to "合成测试候选人","phone" to "19900000001"),"jobIntent" to emptyMap<String,Any?>(),"education" to emptyList<Any>(),"workExperience" to emptyList<Any>(),"projects" to emptyList<Any>(),"skills" to listOf("SQL"),"certificates" to emptyList<Any>(),"supplementary" to emptyMap<String,Any?>())
        server.createContext("/v1/chat/completions"){exchange->try {
            val request=RecruitmentDb.json.readValue(exchange.requestBody,Map::class.java)
            val messages=request["messages"] as List<*>
            val text=(messages.last() as Map<*,*>)["content"].toString()
            val data=try{RecruitmentDb.jsonMap(text)}catch(_:Exception){emptyMap()}
            val jobs=(data["jobs"] as? List<*>)?.map{RecruitmentDb.jsonMap(it)}
            val probe=messages.toString().contains("synthetic_connection_test")
            val content=when {
                probe->"connected"
                jobs!=null->{recommendCalls.incrementAndGet();RecruitmentDb.encode(mapOf("rankings" to jobs.map{job->mapOf("jobId" to job["jobId"],"score" to 80,"summary" to "SQL技能符合岗位要求","strengths" to listOf("SQL"),"gaps" to emptyList<String>(),"missing" to emptyList<String>(),"evidence" to listOf("resume","job:${job["jobId"]}"))}))}
                else->{parseCalls.incrementAndGet();RecruitmentDb.encode(resume)}
            }
            if(request["stream"]==true){
                exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0)
                exchange.responseBody.use{out->
                    fun delta(value:Map<String,Any?>,finish:Any?=null){out.write(("data: "+RecruitmentDb.encode(mapOf("choices" to listOf(mapOf("index" to 0,"delta" to value,"finish_reason" to finish))))+"\n\n").toByteArray());out.flush()}
                    if(jobs!=null&&collecting.get()){delta(mapOf("reasoning_content" to "正在比较SQL技能与在招职位"));recommended.countDown();assertTrue(release.await(25,TimeUnit.SECONDS))}
                    delta(mapOf("content" to content));delta(emptyMap(),"stop");out.write("data: [DONE]\n\n".toByteArray())
                }
            }else{
                val body=RecruitmentDb.encode(mapOf("choices" to listOf(mapOf("finish_reason" to "stop","message" to mapOf("content" to content))))).toByteArray()
                exchange.responseHeaders.add("Content-Type","application/json");exchange.sendResponseHeaders(200,body.size.toLong());exchange.responseBody.use{it.write(body)}
            }
        }catch(_:java.io.IOException){/* The connection probe can close after its first delta. */}finally{exchange.close()}}
        server.start();Solon.cfg().put("hr.llm.allowed-hosts","127.0.0.1");Solon.cfg().put("hr.llm.allow-internal-http","true");Solon.cfg().put("hr.llm.allow-loopback-test","true")
        val queue=Solon.context().getBean(AgentQueueService::class.java)
        val timer=Executors.newSingleThreadScheduledExecutor();val executor=Executors.newSingleThreadExecutor()
        timer.scheduleWithFixedDelay({try{queue.runOnce()}catch(e:Exception){e.printStackTrace()}},0,100,TimeUnit.MILLISECONDS)
        val paths=mutableListOf<Path>()
        try {
            val user=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single()
            val actor=RecruitmentDb.Actor(JobRules.positiveId(user["id"]),user["name"].toString(),"employee")
            val jobs=Solon.context().getBean(JobRepository::class.java)
            val job=jobs.save(mapOf("jobCode" to "OFFLINE_REC","title" to "收录推荐合成岗位（非真实招聘）","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","targetType" to "any","education" to "any","responsibilities" to "SQL项目","requirements" to "数据库开发"),JobAccess.Actor(actor.id,actor.name))
            val jobId=JobRules.positiveId(job["id"]);jobs.publish(jobId,1,JobAccess.Actor(actor.id,actor.name))
            val excluded=jobs.save(mapOf("jobCode" to "OFFLINE_EXCLUDED","title" to "未选择的合成岗位","departmentId" to jobs.departments().first()["id"],"categoryId" to JobTestFixtures.categoryId(),"location" to "合成地点","targetType" to "any","education" to "any","responsibilities" to "SQL项目","requirements" to "数据库开发"),JobAccess.Actor(actor.id,actor.name))
            jobs.publish(JobRules.positiveId(excluded["id"]),1,JobAccess.Actor(actor.id,actor.name))
            val models=Solon.context().getBean(ModelService::class.java);val agents=Solon.context().getBean(AgentService::class.java)
            val model=models.save(mapOf("code" to "offline_fixture","name" to "合成收录模型","baseUrl" to "http://127.0.0.1:${server.address.port}/v1","modelName" to "synthetic","authentication" to "none","imageInputEnabled" to true),RecruitmentDb.system)
            val mid=JobRules.positiveId(model["id"]);models.test(mapOf("id" to mid,"expectedRevision" to model["revision"]),RecruitmentDb.system)
            for(kind in listOf("parse","recommend")){
                val agent=agents.save(mapOf("code" to "offline_$kind","name" to "合成$kind","kind" to kind,"modelIds" to listOf(mid.toString()),"prompt" to AgentContracts.prompt(kind)),RecruitmentDb.system)
                val aid=JobRules.positiveId(agent["id"])
                agents.publish(mapOf("id" to aid,"expectedRevision" to agent["revision"]),RecruitmentDb.system)
                assertEquals("published",agents.detail(aid)["status"])
            }
            collecting.set(true);parseCalls.set(0);recommendCalls.set(0)
            val offline=Solon.context().getBean(OfflineResumeService::class.java);val parser=Solon.context().getBean(ResumeParsingService::class.java);val assets=Solon.context().getBean(AssetService::class.java);val feed=Solon.context().getBean(AgentCallFeed::class.java)
            val bytes=requireNotNull(javaClass.getResourceAsStream("/hr-ai-fixtures/synthetic-resume.png")).use{it.readAllBytes()}
            fun intake(recommend:Boolean):Long {
                val prepared=offline.prepare(mapOf("jobId" to "uncertain","recommendJobs" to recommend,"recommendJobIds" to if(recommend)listOf(jobId.toString())else emptyList<String>(),"source" to "合成收录验证","importKey" to UUID.randomUUID().toString(),"fileName" to "synthetic.png","size" to bytes.size),actor)
                val permit=RecruitmentDb.jsonMap(prepared["permit"])
                val uploaded=assets.upload(permit["ticket"].toString(),UploadedFile("image/png",bytes.inputStream(),"synthetic.png"))
                paths.add(Path.of(".local/private-assets",RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(uploaded["id"]),"storage_key")["storageKey"].toString()))
                return JobRules.positiveId(prepared["id"])
            }
            assertEquals(400,assertFailsWith<ZZException>{offline.prepare(mapOf("jobId" to jobId,"recommendJobs" to true),actor)}.code)
            assertEquals(400,assertFailsWith<ZZException>{offline.prepare(mapOf("jobId" to "uncertain","recommendJobs" to true),actor)}.code)
            assertEquals(403,assertFailsWith<ZZException>{offline.prepare(mapOf("jobId" to "uncertain","recommendJobs" to true,"recommendJobIds" to listOf(jobId.toString())),RecruitmentDb.Actor(RecruitmentDb.id(),"无权员工","employee"))}.code)
            assertEquals(400,assertFailsWith<ZZException>{offline.prepare(mapOf("jobId" to "uncertain","recommendJobs" to true,"recommendJobIds" to listOf("1","2","3","4")),actor)}.code)
            val id=intake(true);assertNull(offline.detail(id,actor)["jobId"])
            assertEquals("不确定",offline.detail(id,actor)["jobTitle"])
            val uploadContext=RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(offline.detail(id,actor)["assetId"]),"upload_context::text as upload_context")["uploadContext"])
            assertEquals(listOf(jobId.toString()),uploadContext["recommendJobIds"])
            val groupKey=UUID.randomUUID().toString()
            val groupInput=mapOf("jobId" to "uncertain","recommendJobs" to true,"recommendJobIds" to listOf(jobId.toString()),"source" to "合成分组验证","importKey" to groupKey,"files" to listOf(mapOf("key" to "page-a","fileName" to "group.png","size" to bytes.size,"sha256" to "a".repeat(64))))
            offline.prepare(groupInput,actor)
            offline.prepare(groupInput,actor)
            assertEquals(409,assertFailsWith<ZZException>{offline.prepare(groupInput+("recommendJobIds" to listOf(excluded["id"].toString())),actor)}.code)
            val pid=parser.enqueueOfflineUploads().single()
            val future=executor.submit{parser.runOnce(pid)}
            assertTrue(recommended.await(20,TimeUnit.SECONDS))
            val running=offline.detail(id,actor);assertEquals("recommending",running["processingState"]);assertEquals("推荐职位中",running["processingLabel"])
            assertEquals(1,(offline.list(mapOf("processingState" to "recommending"),actor)["data"] as List<*>).size)
            val target=mapOf("scope" to "offline","id" to id,"parseId" to pid,"parseRevision" to 1)
            var snapshot=feed.snapshot(target,actor)
            repeat(25){if((snapshot["calls"] as List<*>).map{RecruitmentDb.jsonMap(it)}.any{it["kind"]=="recommend"&&(it["streamEvents"] as List<*>).isNotEmpty()})return@repeat;Thread.sleep(100);snapshot=feed.snapshot(target,actor)}
            assertEquals(setOf("parse","recommend"),(snapshot["calls"] as List<*>).map{RecruitmentDb.jsonMap(it)["kind"]}.toSet())
            assertEquals("推荐职位中",snapshot["statusText"])
            assertEquals(403,assertFailsWith<ZZException>{offline.detail(id,RecruitmentDb.Actor(RecruitmentDb.id(),"无授权合成员工","employee"))}.code)
            release.countDown();future.get(20,TimeUnit.SECONDS)
            val complete=offline.detail(id,actor);assertEquals("needs_review",complete["processingState"])
            val report=RecruitmentDb.jsonMap(complete["jobRecommendation"]);assertEquals("succeeded",report["state"])
            assertEquals(jobId.toString(),RecruitmentDb.jsonMap((report["rankings"] as List<*>).single())["jobId"])
            assertTrue(RecruitmentDb.query("select id from hr_application",emptyList()).isEmpty())
            assertEquals(400,assertFailsWith<ZZException>{offline.confirm(mapOf("id" to id,"expectedRevision" to complete["revision"],"parseRevision" to 1,"confirmed" to true,"name" to "合成简历","phone" to "19900000001"),actor)}.code)
            offline.confirm(mapOf("id" to id,"jobId" to jobId,"expectedRevision" to complete["revision"],"parseRevision" to 1,"confirmed" to true,"name" to "合成简历","phone" to "19900000001"),actor)
            assertEquals(jobId.toString(),offline.detail(id,actor)["jobId"].toString())
            assertEquals(1,recommendCalls.get());assertEquals(1,parseCalls.get())
            val replay=parser.recommend(mapOf("id" to pid,"revision" to 1,"attempts" to 1),mapOf("id" to id,"founder" to actor.id,"founderName" to actor.name),resume)
            assertEquals("succeeded",replay["state"]);assertEquals(1,recommendCalls.get(),"A durable completed recommendation must never invoke the provider twice")
            val noScope=parser.recommend(mapOf("id" to pid,"revision" to 1,"attempts" to 1),mapOf("founder" to actor.id,"founderName" to actor.name),resume)
            assertEquals("blocked",noScope["state"]);assertEquals(1,recommendCalls.get())
            // Failure to configure a recommender preserves facts and permits HR review.
            val rec=RecruitmentDb.query("select id from hr_agent where kind='recommend'",emptyList()).single()
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_agent",JobRules.positiveId(rec["id"]),mapOf("status" to "disabled"),RecruitmentDb.system)}
            val blocked=parser.recommend(mapOf("id" to pid,"revision" to 1,"attempts" to 1),mapOf("id" to id,"founder" to actor.id,"founderName" to actor.name),resume)
            assertEquals("blocked",blocked["state"])
            assertEquals(1,recommendCalls.get())
            // A separate unknown-job intake without the checkbox must only parse.
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_asset",JobRules.positiveId(complete["assetId"]),mapOf("sha256" to "f".repeat(64)),actor)}
            val noRecommend=intake(false);val next=parser.enqueueOfflineUploads().single();parser.runOnce(next)
            assertEquals("needs_review",offline.detail(noRecommend,actor)["processingState"]);assertNull(offline.detail(noRecommend,actor)["jobRecommendation"])
            assertEquals(1,recommendCalls.get());assertEquals(2,parseCalls.get())
        }finally{
            release.countDown();executor.shutdownNow();timer.shutdownNow();executor.awaitTermination(10,TimeUnit.SECONDS);timer.awaitTermination(10,TimeUnit.SECONDS)
            server.stop(0);paths.forEach{Files.deleteIfExists(it)}
            try{fixture.close()}finally{try{Solon.stopBlock()}finally{redis?.shutdown(0,5,TimeUnit.SECONDS)}}
        }
    }
}
