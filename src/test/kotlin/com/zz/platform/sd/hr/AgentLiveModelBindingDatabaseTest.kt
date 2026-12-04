package com.zz.platform.sd.hr

import com.sun.net.httpserver.HttpServer
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Real request routing against synthetic localhost providers and an isolated business schema/vault. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class AgentLiveModelBindingDatabaseTest {
    @Test fun `new calls follow current tested model settings without publishing while existing calls stay pinned`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        val vault=Files.createTempDirectory("hr-live-model-secrets-")
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38108","--dubbo.protocol.port=22308","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.agent-queue.scope=fixture_live_model","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--hr.llm.credentials-dir=$vault","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val fixture=IsolatedRecruitmentFixture()
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val received=CopyOnWriteArrayList<Map<String,Any?>>()
        fun handler(exchange:com.sun.net.httpserver.HttpExchange){try{
            val request=RecruitmentDb.json.readValue(exchange.requestBody,Map::class.java)
            // Record only a boolean for the synthetic credential, never an Authorization header.
            received+=mapOf("model" to request["model"],"path" to exchange.requestURI.path,"newKey" to (exchange.requestHeaders.getFirst("Authorization")=="Bearer fixture-new-key"),"limit" to request["max_completion_tokens"])
            val content=RecruitmentDb.encode(mapOf("valid" to true,"issues" to emptyList<String>()))
            exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0)
            exchange.responseBody.use{out->out.write(("data: "+RecruitmentDb.encode(mapOf("choices" to listOf(mapOf("index" to 0,"delta" to mapOf("content" to content),"finish_reason" to null))))+"\n\ndata: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n").toByteArray());out.flush()}
        }finally{exchange.close()}}
        server.createContext("/v1/chat/completions",::handler);server.createContext("/updated/chat/completions",::handler);server.start()
        Solon.cfg().put("hr.llm.allowed-hosts","127.0.0.1");Solon.cfg().put("hr.llm.allow-internal-http","true");Solon.cfg().put("hr.llm.allow-loopback-test","true")
        val models=Solon.context().getBean(ModelService::class.java);val agents=Solon.context().getBean(AgentService::class.java)
        val router=Solon.context().getBean(AgentModelRouter::class.java);val calls=Solon.context().getBean(AgentCallService::class.java);val queue=Solon.context().getBean(AgentQueueService::class.java)
        val dispatcher=Executors.newSingleThreadScheduledExecutor()
        try {
            val created=models.save(mapOf("code" to "live_binding","name" to "合成统一模型","baseUrl" to "http://127.0.0.1:${server.address.port}/v1","modelName" to "fixture-old","authentication" to "bearer","keyAction" to "replace","secret" to "fixture-old-key"),RecruitmentDb.system)
            val mid=JobRules.positiveId(created["id"])
            models.test(mapOf("id" to mid,"expectedRevision" to created["revision"]),RecruitmentDb.system)
            var agent=agents.save(mapOf("code" to "live_review","name" to "合成实时绑定智能体","kind" to "review","modelIds" to listOf(mid.toString()),"prompt" to AgentContracts.prompt("review")),RecruitmentDb.system)
            val aid=JobRules.positiveId(agent["id"])
            dispatcher.scheduleWithFixedDelay({try{queue.runOnce()}catch(_:Exception){}},0,100,TimeUnit.MILLISECONDS)
            agent=agents.publish(mapOf("id" to aid,"expectedRevision" to agent["revision"]),RecruitmentDb.system)
            dispatcher.shutdown();assertTrue(dispatcher.awaitTermination(10,TimeUnit.SECONDS))
            val version=requireNotNull(agents.current("review"));val baselineAgent=agents.row(aid)
            val frozen=AgentModels.snapshots(version).single();val old=router.published(version,"old-selection")
            assertTrue(agents.ready("review"))
            val prompt="仅供本地合成连接验证"
            val oldCall=calls.start(aid,JobRules.positiveId(version["id"]),"review","agent_debug",aid,agent["revision"].toString().toInt(),prompt=prompt,input=emptyMap(),model=old)
            val oldTask=calls.queuedPreview(oldCall,old,prompt,"synthetic",emptyList(),null,emptyList())
            // Update the one model entry, including credential and endpoint. Do not save or publish the agent.
            val edited=models.save(mapOf("id" to mid,"expectedRevision" to created["revision"],"code" to "live_binding","name" to "合成统一模型","baseUrl" to "http://127.0.0.1:${server.address.port}/updated","modelName" to "fixture-new","authentication" to "bearer","keyAction" to "replace","secret" to "fixture-new-key","maxOutputTokens" to 2048,"imageInputEnabled" to true),RecruitmentDb.system)
            assertFalse(agents.ready("review"),"Untested replacement is not silently used")
            assertEquals(503,assertFailsWith<ZZException>{router.published(version,"untested-new")}.code)
            models.test(mapOf("id" to mid,"expectedRevision" to edited["revision"]),RecruitmentDb.system)
            assertTrue(agents.ready("review"),"Current tested configuration restores readiness without publishing")
            val next=router.published(version,"new-selection"){it["imageInputEnabled"]==true}
            assertEquals(edited["revision"],next["revision"]);assertEquals("fixture-new",next["modelName"])
            assertEquals(2048,next["maxOutputTokens"]);assertNotEquals(old["credentialRef"],next["credentialRef"])
            assertEquals(old,AgentModelRouter(models).published(version,"old-selection"),"Recovery reuses the old request's exact model snapshot")
            assertEquals(next,AgentModelRouter(models).published(version,"new-selection"))
            assertEquals(frozen,AgentModels.snapshots(requireNotNull(agents.current("review"))).single(),"Historical publish evidence remains immutable")
            assertEquals(baselineAgent,agents.row(aid),"Model rotation never saves/revises/publishes the agent")
            assertEquals(1,RecruitmentDb.query("select count(*) as n from hr_agent_version").single()["n"].toString().toInt())
            // A pending old request is stopped, never rewritten to use another key/endpoint.
            val before=received.size;assertNull(queue.claim(oldTask));assertEquals(before,received.size)
            val stopped=RecruitmentDb.row(RecruitmentDb.db(),"hr_agent_task",oldTask,"outcome,error_message,model_snapshot::text as model_snapshot")
            assertEquals("blocked",stopped["outcome"]);assertTrue(stopped["errorMessage"].toString().contains("新调用会自动使用当前模型配置"))
            assertEquals(old["credentialRef"],RecruitmentDb.jsonMap(stopped["modelSnapshot"])["credentialRef"])
            val nextCall=calls.start(aid,JobRules.positiveId(version["id"]),"review","agent_debug",aid,agent["revision"].toString().toInt(),prompt=prompt,input=emptyMap(),model=next)
            calls.queuedPreview(nextCall,next,prompt,"synthetic",emptyList(),null,emptyList());queue.runOnce()
            assertEquals(true,RecruitmentDb.jsonMap(calls.awaitPreview(nextCall,null){false}["output"])["valid"])
            val request=received.last();assertEquals("fixture-new",request["model"]);assertEquals("/updated/chat/completions",request["path"]);assertEquals(true,request["newKey"]);assertEquals(2048,request["limit"])
            assertEquals(next["revision"],router.published(version-"modelSnapshots","legacy-new-selection")["revision"],"Legacy one-model versions follow the current connection too")
            val savedVersion=RecruitmentDb.row(RecruitmentDb.db(),"hr_agent_version",JobRules.positiveId(version["id"]),"model_snapshot::text as model_snapshot")
            assertEquals(frozen["credentialRef"],RecruitmentDb.jsonMap(savedVersion["modelSnapshot"])["credentialRef"])
        } finally {
            dispatcher.shutdownNow();dispatcher.awaitTermination(10,TimeUnit.SECONDS);queue.close();server.stop(0)
            try{fixture.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS);Files.walk(vault).use{stream->stream.sorted(Comparator.reverseOrder()).forEach{Files.deleteIfExists(it)}}}}
        }
    }
}
