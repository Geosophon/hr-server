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
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class ScreenSingleCallDatabaseTest {
    @Test fun `legacy null reviewer binding streams one screening call with job and all parsed parts`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--hr.agent-queue.scope=fixture_ScreenSingleCallDatabaseTest","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java);val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val gate=CountDownLatch(1);val requests=AtomicInteger();val pool=Executors.newSingleThreadExecutor()
        val job=mapOf("title" to "合成SQL岗位（非真实招聘）","requirements" to "SQL")
        val resume=ResumeRecord.data(mapOf("baseInfo" to mapOf("name" to "合成初筛校验（非真人）"),"jobIntent" to emptyMap<String,Any?>(),"education" to emptyList<Any>(),"workExperience" to emptyList<Any>(),"projects" to listOf(mapOf("name" to "合成数据库课程项目")),"skills" to listOf("SQL"),"certificates" to emptyList<Any>(),"supplementary" to emptyMap<String,Any?>(),"otherInfo" to mapOf("notes" to "合成补充信息")))
        val report=mapOf("report" to mapOf("recommendation" to "recommend_review","score" to 60.0,"summary" to "合成岗位与课程项目的匹配证据","evidence" to listOf("job","resume"),"missing" to emptyList<String>(),"dimensions" to emptyMap<String,Any?>()))
        server.createContext("/v1/chat/completions"){exchange->try{
            val body=LlmRules.json.readValue(exchange.requestBody,Map::class.java);assertEquals(true,body["stream"])
            val messages=body["messages"] as List<*>;val text=(messages.last() as Map<*,*>)["content"].toString();val probe=text.contains("synthetic_connection_test")
            exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0)
            exchange.responseBody.use{out->
                fun delta(value:Map<String,Any?>,finish:Any?=null){out.write(("data: "+LlmRules.json.writeValueAsString(mapOf("choices" to listOf(mapOf("index" to 0,"delta" to value,"finish_reason" to finish))))+"\n\n").toByteArray());out.flush()}
                if(probe){delta(mapOf("content" to "connected"));return@use}
                requests.incrementAndGet();val input=LlmRules.json.readValue(text,Map::class.java)
                assertEquals(setOf("job","resume","allowedEvidence"),input.keys);assertEquals(job,input["job"]);assertEquals(resume,input["resume"])
                delta(mapOf("reasoning_content" to "正在对照合成岗位与解析简历"));assertTrue(gate.await(15,TimeUnit.SECONDS))
                LlmRules.json.writeValueAsString(report).chunked(30).forEach{delta(mapOf("content" to it))};delta(emptyMap(),"stop")
                out.write("data: [DONE]\n\n".toByteArray());out.flush()
            }
        }catch(_:java.io.IOException){}finally{exchange.close()}}
        server.start();Solon.cfg().put("hr.llm.allowed-hosts","127.0.0.1");Solon.cfg().put("hr.llm.allow-internal-http","true");Solon.cfg().put("hr.llm.allow-loopback-test","true")
        val models=Solon.context().getBean(ModelService::class.java);val agents=Solon.context().getBean(InternalAgents::class.java);val feed=Solon.context().getBean(AgentCallFeed::class.java)
        val rootRow=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where code='root'").single();val root=RecruitmentDb.Actor(JobRules.positiveId(rootRow["id"]),rootRow["name"].toString(),"employee")
        var mid:Long?=null;var vid:Long?=null;var cid:Long?=null;var aid:Long?=null;var rid:Long?=null;var appId:Long?=null;var taskId:Long?=null
        try{
            val model=models.save(mapOf("code" to "screen_only_${System.currentTimeMillis()}","name" to "单次初筛合成模型（仅测试）","baseUrl" to "http://127.0.0.1:${server.address.port}/v1","modelName" to "synthetic-screen","authentication" to "none"),RecruitmentDb.system)
            mid=JobRules.positiveId(model["id"]);models.test(mapOf("id" to mid,"expectedRevision" to model["revision"]),RecruitmentDb.system)
            val agent=RecruitmentDb.query("select id,status from hr_agent where tenant_id=? and application_id=? and kind='screen'",RecruitmentDb.scope).single();assertEquals("published",agent["status"])
            vid=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_agent_version",mapOf("agentId" to JobRules.positiveId(agent["id"]),"versionNo" to 1100000000+(System.currentTimeMillis()%100000000).toInt(),"kind" to "screen","prompt" to AgentContracts.prompt("screen"),"modelId" to mid,"modelSnapshot" to RecruitmentDb.encode(models.internal(mid!!)),"publishedAt" to RecruitmentDb.now()),RecruitmentDb.system)}
            val binding=mapOf("provider" to "internal","versions" to mapOf("screen" to vid,"review" to null),"contractVersion" to "hr-ai-v1")
            val payload=mapOf("job" to job,"resumeData" to resume,"profile" to mapOf("name" to "旧摘要"),"assetId" to 123,"agentBinding" to binding)
            assertTrue(agents.bound(payload,"screen"));assertFalse(agents.bound(mapOf("agentBinding" to (binding+("versions" to mapOf("score" to vid,"review" to null)))),"score"));assertEquals(setOf("screen"),(agents.pin("screen")["versions"] as Map<*,*>).keys)
            val originalJob=RecruitmentDb.query("select id,published_version_id from hr_job where tenant_id=? and application_id=? and status='published' and archived=false limit 1",RecruitmentDb.scope).single()
            cid=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "合成初筛校验（非真人）","profile" to "{}","revision" to 1,"status" to "active"),root)}
            aid=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_asset",mapOf("candidateId" to cid,"kind" to "resume","fileName" to "synthetic-screen.pdf","storageKey" to UUID.randomUUID().toString(),"mimeType" to "application/pdf","byteSize" to 1,"sha256" to "0".repeat(64),"status" to "validated"),root)}
            rid=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to cid,"assetId" to aid,"versionNo" to 1,"profile" to "{}","resumeText" to "合成简历","confirmed" to true)+ResumeRecord.storage(resume,true),root)}
            appId=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_application",mapOf("candidateId" to cid,"jobId" to JobRules.positiveId(originalJob["id"]),"jobVersionId" to JobRules.positiveId(originalJob["publishedVersionId"]),"resumeVersionId" to rid,"state" to "screening_manual","revision" to 2,"idempotencyKey" to UUID.randomUUID().toString(),"snapshot" to RecruitmentDb.encode(payload)),root)}
            taskId=RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_ai_execution",mapOf("applicationRecordId" to appId,"kind" to "screen","state" to "running","attempts" to 1,"sourceRevision" to 2,"idempotencyKey" to UUID.randomUUID().toString(),"payload" to RecruitmentDb.encode(payload),"availableAt" to RecruitmentDb.now(),"leaseUntil" to RecruitmentDb.now().plusMinutes(10)),root)}
            val task=mapOf("id" to taskId,"applicationRecordId" to appId,"kind" to "screen","attempts" to 0,"sourceRevision" to 2,"payload" to payload);val input=mapOf("scope" to "application","id" to appId)
            val future=pool.submit(Callable{agents.run(task)});var snapshot=emptyMap<String,Any?>();val deadline=System.nanoTime()+10000000000L
            while(System.nanoTime()<deadline){snapshot=feed.snapshot(input,root);if((snapshot["calls"] as List<*>).any{call->(RecruitmentDb.jsonMap(call)["streamEvents"] as? List<*>)?.any{RecruitmentDb.jsonMap(it)["type"]=="reasoning"}==true})break;Thread.sleep(100)}
            assertEquals("简历初筛进行中",snapshot["statusText"]);assertFalse(future.isDone);assertEquals(1,(snapshot["calls"] as List<*>).size)
            gate.countDown();val result=future.get(15,TimeUnit.SECONDS);assertFalse(result.containsKey("review"));assertEquals(report,result);assertEquals(1,requests.get())
            assertEquals(result,agents.run(task));assertEquals(1,requests.get())
            val recorded=RecruitmentDb.jsonMap((feed.snapshot(input,root)["calls"] as List<*>).single());assertEquals("screen",recorded["kind"]);assertEquals("succeeded",recorded["state"]);assertEquals(AgentContracts.prepareInput("screen",payload),recorded["input"])
            val recordedId=JobRules.positiveId(recorded["id"])
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_agent_step_execution",recordedId,mapOf("state" to "unknown"),RecruitmentDb.system)}
            assertEquals(504,assertFailsWith<com.zz.platform.sd.core.exception.ZZException>{agents.run(task)}.code)
            assertEquals(1,requests.get(),"An UNKNOWN cached step must not be resent")
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_agent_step_execution",recordedId,mapOf("state" to "succeeded"),RecruitmentDb.system)}
            Solon.context().getBean(RecruitmentWorker::class.java).deferAiWriteback(task)
            assertEquals("RESULT_WRITEBACK_PENDING",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",requireNotNull(taskId),"error_code")["errorCode"])
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_ai_execution",taskId!!,mapOf("leaseUntil" to RecruitmentDb.now().minusSeconds(1)),RecruitmentDb.system)}
            Solon.context().getBean(RecruitmentWorker::class.java).dispatchAi(requireNotNull(taskId))
            assertEquals("succeeded",RecruitmentDb.row(RecruitmentDb.db(),"hr_ai_execution",requireNotNull(taskId),"state")["state"])
            assertEquals(1,requests.get(),"Recovered business writeback must reuse the persisted model result")
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_ai_execution",taskId!!,mapOf("state" to "blocked","errorCode" to "AGENT_VERSION_NOT_BOUND"),root)}
            assertEquals("需重新发起简历初筛",feed.snapshot(input,root)["statusText"])
        }finally{
            gate.countDown();pool.shutdownNow();pool.awaitTermination(10,TimeUnit.SECONDS)
            fun remove(table:String,id:Long?){id?.let{RecruitmentDb.execute("delete from $table where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+it)}}
            taskId?.let{parent->RecruitmentDb.tx{db->
                RecruitmentDb.execute(db,"delete from hr_ai_capacity_lease where tenant_id=? and application_id=? and task_id in (select t.id from hr_agent_task t join hr_agent_step_execution s on s.id=t.call_id where s.parent_execution_id=?)",RecruitmentDb.scope+parent)
                RecruitmentDb.execute(db,"delete from hr_agent_task where tenant_id=? and application_id=? and call_id in (select id from hr_agent_step_execution where parent_execution_id=?)",RecruitmentDb.scope+parent)
            }}
            taskId?.let{RecruitmentDb.execute("delete from hr_agent_step_execution where tenant_id=? and application_id=? and parent_execution_id=?",RecruitmentDb.scope+it)}
            remove("hr_ai_execution",taskId);remove("hr_application",appId);remove("hr_resume_version",rid);remove("hr_asset",aid);remove("hr_candidate",cid);remove("hr_agent_version",vid);remove("hr_llm_model",mid)
            server.stop(0);try{Solon.stopBlock()}finally{redis?.shutdown(0,5,TimeUnit.SECONDS)}
        }
    }
}
