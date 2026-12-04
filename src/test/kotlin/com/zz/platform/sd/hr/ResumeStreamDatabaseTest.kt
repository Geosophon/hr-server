package com.zz.platform.sd.hr

import com.sun.net.httpserver.HttpServer
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class ResumeStreamDatabaseTest {
    @Test fun `one actual parsing call streams durable deltas before finishing and truncated retries retain prior result`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--solon.env=test"))
        val gate=CountDownLatch(1);val calls=AtomicInteger();val truncated=AtomicBoolean(false);val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val output=mapOf<String,Any?>("baseInfo" to mapOf("name" to "合成流式校验（非真人）","phone" to "19900000001"),"jobIntent" to emptyMap<String,Any?>(),"education" to emptyList<Any>(),"workExperience" to emptyList<Any>(),"projects" to emptyList<Any>(),"skills" to listOf("SQL"),"certificates" to emptyList<Any>(),"supplementary" to emptyMap<String,Any?>())
        server.createContext("/v1/chat/completions"){exchange->try{
            val request=LlmRules.json.readValue(exchange.requestBody,Map::class.java);assertEquals(true,request["stream"])
            val messages=request["messages"] as List<*>;val probe=messages.toString().contains("synthetic_connection_test")
            exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0)
            exchange.responseBody.use{out->
                fun delta(value:Map<String,Any?>,finish:Any?=null){out.write(("data: "+LlmRules.json.writeValueAsString(mapOf("choices" to listOf(mapOf("index" to 0,"delta" to value,"finish_reason" to finish))))+"\n\n").toByteArray());out.flush()}
                if(probe){delta(mapOf("content" to "connected"));return@use}
                calls.incrementAndGet();assertTrue((messages.first() as Map<*,*>)["content"].toString().contains("只返回一个完整JSON对象"));assertFalse((messages.first() as Map<*,*>)["content"].toString().contains("当前为隔离调试"))
                delta(mapOf("reasoning_content" to "正在读取合成简历"))
                if(!truncated.get())assertTrue(gate.await(15,TimeUnit.SECONDS),"Observer must see the first persisted delta before model completion")
                val body=if(truncated.get())"{\"baseInfo\":"else LlmRules.json.writeValueAsString(output)
                body.chunked(25).forEach{delta(mapOf("content" to it))}
                delta(emptyMap(),if(truncated.get())"length"else"stop")
                out.write("data: {\"choices\":[],\"usage\":{\"total_tokens\":12}}\n\ndata: [DONE]\n\n".toByteArray());out.flush()
            }
        }catch(_:java.io.IOException){/* The connection probe deliberately closes on its first valid delta. */}finally{exchange.close()}}
        server.start();Solon.cfg().put("hr.llm.allowed-hosts","127.0.0.1");Solon.cfg().put("hr.llm.allow-internal-http","true");Solon.cfg().put("hr.llm.allow-loopback-test","true")
        val models=Solon.context().getBean(ModelService::class.java);val parser=Solon.context().getBean(ResumeParsingService::class.java);val offline=Solon.context().getBean(OfflineResumeService::class.java)
        val feed=Solon.context().getBean(AgentCallFeed::class.java)
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java);val executor=Executors.newSingleThreadExecutor()
        val rootRow=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single();val root=RecruitmentDb.Actor(JobRules.positiveId(rootRow["id"]),rootRow["name"].toString(),"employee")
        var mid:Long?=null;var vid:Long?=null;var cid:Long?=null;var aid:Long?=null;var pid:Long?=null;var iid:Long?=null;var file:Path?=null
        try{
            val model=models.save(mapOf("code" to "stream_fixture_${System.currentTimeMillis()}","name" to "合成流式模型（仅测试）","baseUrl" to "http://127.0.0.1:${server.address.port}/v1","modelName" to "synthetic-stream","authentication" to "none","imageInputEnabled" to true,"timeoutSeconds" to 30),RecruitmentDb.system)
            mid=JobRules.positiveId(model["id"]);models.test(mapOf("id" to mid,"expectedRevision" to model["revision"]),RecruitmentDb.system)
            val agent=RecruitmentDb.query("select id,status from hr_agent where tenant_id=? and application_id=? and kind='parse'",RecruitmentDb.scope).single();assertEquals("published",agent["status"])
            vid=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_agent_version",mapOf("agentId" to JobRules.positiveId(agent["id"]),"versionNo" to 1000000000+(System.currentTimeMillis()%100000000).toInt(),"kind" to "parse","prompt" to AgentContracts.prompt("parse"),"modelId" to mid,"modelSnapshot" to RecruitmentDb.encode(models.internal(mid!!)),"publishedAt" to RecruitmentDb.now()),RecruitmentDb.system)}
            cid=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "合成流式校验（非真人）","profile" to "{}","revision" to 1,"status" to "offline"),root)}
            val bytes=ResumeMedia.sampleImage();val key=UUID.randomUUID().toString();val raw=requireNotNull(javaClass.getResourceAsStream("/hr-ai-fixtures/synthetic-resume.png")).use{it.readAllBytes()}
            file=Path.of(".local/private-assets",key).toAbsolutePath();Files.createDirectories(file!!.parent);Files.write(file,raw)
            aid=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "synthetic-stream.png","storageKey" to key,"mimeType" to bytes.mime,"byteSize" to raw.size,"sha256" to java.security.MessageDigest.getInstance("SHA-256").digest(raw).joinToString(""){"%02x".format(it)},"status" to "validated"),root)}
            pid=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_resume_parse",mapOf("candidateId" to cid,"assetId" to aid,"agentVersionId" to vid,"state" to "pending","revision" to 1,"attempts" to 0),root)}
            val job=RecruitmentDb.query("select id from hr_job where tenant_id=? and application_id=? and archived=false and status='published' limit 1",RecruitmentDb.scope).single()
            iid=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_offline_resume",mapOf("candidateId" to cid,"jobId" to JobRules.positiveId(job["id"]),"assetId" to aid,"parseId" to pid,"source" to "合成流式验证","fileName" to "synthetic-stream.png","importKey" to key,"state" to "awaiting_review","revision" to 1),root)}
            val input=mapOf("scope" to "offline","id" to iid,"parseId" to pid,"parseRevision" to 1);val task=pid!!;val future=executor.submit{parser.runOnce(task)}
            var snapshot=emptyMap<String,Any?>();val deadline=System.nanoTime()+10000000000
            while(System.nanoTime()<deadline){snapshot=feed.snapshot(input,root);val record=(snapshot["calls"] as List<*>).firstOrNull()?.let{RecruitmentDb.jsonMap(it)};if((record?.get("streamEvents") as? List<*>)?.any{RecruitmentDb.jsonMap(it)["text"]=="正在读取合成简历"}==true)break;Thread.sleep(100)}
            val firstCall=RecruitmentDb.jsonMap((snapshot["calls"] as List<*>).first());assertTrue((firstCall["streamEvents"] as List<*>).any{RecruitmentDb.jsonMap(it)["text"]=="正在读取合成简历"});assertEquals("running",snapshot["state"]);assertFalse(future.isDone)
            val cursor=AgentCallFeedCursor();assertTrue(cursor.events(snapshot).any{it["type"]=="call"});assertEquals(1,cursor.events(snapshot).size)
            var ledger=emptyList<Map<String,Any?>>()
            val ledgerDeadline=System.nanoTime()+5000000000
            while(System.nanoTime()<ledgerDeadline){
                val call=RecruitmentDb.query("select stream_events::text as stream_events from hr_agent_step_execution where tenant_id=? and application_id=? and source_type='candidate_resume' and source_id=? order by found_time desc limit 1",RecruitmentDb.scope+task).firstOrNull()
                ledger=RecruitmentDb.jsonList(call?.get("streamEvents"));if(ledger.any{it["type"]=="reasoning"})break;Thread.sleep(50)
            }
            assertTrue(ledger.any{it["text"]=="正在读取合成简历"},"The shared agent ledger must save the first delta before model completion")
            gate.countDown();future.get(15,TimeUnit.SECONDS)
            val completed=feed.snapshot(input,root);assertEquals("needs_review",completed["state"]);val recorded=RecruitmentDb.jsonMap((completed["calls"] as List<*>).first());assertEquals("succeeded",recorded["state"]);assertEquals(output,LlmRules.json.readValue(recorded["outputText"].toString(),Map::class.java));assertTrue(cursor.events(completed).any{it["type"]=="call"})
            val agents=Solon.context().getBean(AgentCallService::class.java);assertTrue((agents.list(JobRules.positiveId(agent["id"]))["datas"] as List<*>).any{RecruitmentDb.jsonMap(it)["id"]==recorded["id"]})
            val candidate=RecruitmentDb.Actor(cid!!,"合成候选人","candidate");val ownInput=mapOf("scope" to "resume","id" to task,"parseRevision" to 1)
            assertFails{feed.snapshot(ownInput,candidate)}
            assertFails{feed.snapshot(ownInput,RecruitmentDb.Actor(cid!!+1,"另一个合成账号","candidate"))};assertFails{feed.snapshot(mapOf("scope" to "agent","id" to agent["id"]),candidate)}
            assertFails{feed.snapshot(mapOf("scope" to "agent","id" to agent["id"]),RecruitmentDb.Actor(cid!!,"无权限的合成员工","employee"))}
            assertEquals(1,calls.get());assertFails{feed.snapshot(input+("parseRevision" to 2),root)}
            val saved=RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_parse",task,"id,output::text as output,"+ResumeRecord.selectColumns)
            assertEquals(ResumeRecord.data(null,output),ResumeRecord.fromRow(saved))
            truncated.set(true);RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_resume_parse",task,mapOf("state" to "pending","revision" to 2,"parseTrace" to "{}"),root)}
            parser.runOnce(task);val incomplete=feed.snapshot(input+("parseRevision" to 2),root);assertEquals("failed",incomplete["state"]);val failed=RecruitmentDb.jsonMap((incomplete["calls"] as List<*>).first());assertEquals("failed",failed["state"]);assertTrue((failed["streamEvents"] as List<*>).any{RecruitmentDb.jsonMap(it)["truncated"]==true})
            assertEquals(saved["output"],RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_parse",task,"id,output::text as output")["output"]);assertEquals(2,calls.get())
        }finally{
            gate.countDown();executor.shutdownNow();executor.awaitTermination(10,TimeUnit.SECONDS)
            fun remove(table:String,id:Long?){id?.let{RecruitmentDb.execute("delete from $table where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+it)}}
            remove("hr_offline_resume",iid);pid?.let{RecruitmentDb.execute("delete from hr_agent_step_execution where tenant_id=? and application_id=? and source_type='candidate_resume' and source_id=?",RecruitmentDb.scope+it)}
            remove("hr_resume_parse",pid);remove("hr_asset",aid);remove("hr_candidate",cid);remove("hr_agent_version",vid);remove("hr_llm_model",mid);file?.let{Files.deleteIfExists(it)}
            server.stop(0);try{Solon.stopBlock()}finally{redis?.shutdown(0,5,TimeUnit.SECONDS)}
        }
    }
}
