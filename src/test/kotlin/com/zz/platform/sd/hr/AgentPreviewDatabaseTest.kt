package com.zz.platform.sd.hr

import com.sun.net.httpserver.HttpServer
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class AgentPreviewDatabaseTest {
    @Test fun `unsaved prompt text and file preview do not save draft publish or alter structural test result`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--hr.agent-queue.scope=fixture_AgentPreviewDatabaseTest","--solon.env=test"))
        val calls=AtomicInteger();val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/v1/chat/completions"){exchange->try{
            val request=LlmRules.json.readValue(exchange.requestBody,Map::class.java)
            val messages=request["messages"] as List<*>;val content=(messages.last() as Map<*,*>)["content"].toString()
            val connection=content.contains("synthetic_connection_test")
            if(!connection){assertTrue((messages.first() as Map<*,*>)["content"].toString().startsWith("Unsaved synthetic prompt"));assertTrue(content.contains("Synthetic attachment text"))}
            calls.incrementAndGet()
            if(request["stream"]==true){
                exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0)
                exchange.responseBody.use{out->
                    for(delta in listOf(mapOf("reasoning_content" to "Synthetic provider trace"),mapOf("content" to "Synthetic streaming reply"))){out.write(("data: "+LlmRules.json.writeValueAsString(mapOf("choices" to listOf(mapOf("index" to 0,"delta" to delta,"finish_reason" to null))))+"\n\n").toByteArray());out.flush()}
                    out.write("data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n".toByteArray());out.flush()}
            }else{val response=LlmRules.json.writeValueAsBytes(mapOf("choices" to listOf(mapOf("finish_reason" to "stop","message" to mapOf("content" to if(connection)"{\"ok\":true}"else"Synthetic preview reply","reasoning_content" to if(connection)null else"Synthetic provider trace"))),"usage" to mapOf("total_tokens" to 10)))
                exchange.sendResponseHeaders(200,response.size.toLong());exchange.responseBody.use{it.write(response)}}
        }finally{exchange.close()}}
        server.start();Solon.cfg().put("hr.llm.allowed-hosts","127.0.0.1");Solon.cfg().put("hr.llm.allow-internal-http","true");Solon.cfg().put("hr.llm.allow-loopback-test","true")
        val models=Solon.context().getBean(ModelService::class.java);val agents=Solon.context().getBean(AgentService::class.java);val preview=Solon.context().getBean(AgentPreviewService::class.java)
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java);var modelId:Long?=null
        try{
            val model=models.save(mapOf("code" to "debug_fixture_${System.currentTimeMillis()}","name" to "合成交互调试fixture（未用于招聘）","baseUrl" to "http://127.0.0.1:${server.address.port}/v1","modelName" to "synthetic-debug","authentication" to "none"),RecruitmentDb.system)
            val id=model["id"].toString().toLong();modelId=id;models.test(mapOf("id" to id,"expectedRevision" to model["revision"]),RecruitmentDb.system)
            val selected=RecruitmentDb.query("select id from hr_agent where tenant_id=? and application_id=? and kind='review'",RecruitmentDb.scope).single()["id"].toString().toLong()
            val before=agents.row(selected);val versions=agents.history(selected)
            val input=mapOf<String,Any?>("id" to selected,"expectedRevision" to before["revision"],"kind" to "review","modelId" to id,"prompt" to "Unsaved synthetic prompt","text" to "Synthetic debug question","history" to listOf(mapOf("role" to "user","content" to "Earlier synthetic question"),mapOf("role" to "assistant","content" to "Earlier synthetic reply")),"attachments" to listOf(mapOf("name" to "fixture.txt","data" to Base64.getEncoder().encodeToString("Synthetic attachment text".toByteArray()))))
            val result=preview.preview(input)
            assertEquals("Synthetic streaming reply",result["output"]);assertEquals("Synthetic provider trace",result["reasoning"]);assertEquals(true,result["debugOnly"])
            assertEquals(before,agents.row(selected));assertEquals(versions,agents.history(selected));assertEquals(2,calls.get())
            val events=mutableListOf<Map<String,Any?>>()
            preview.stream(input,{events+=it},{false});assertEquals("Synthetic provider trace",events.first{it["type"]=="reasoning"}["text"]);assertEquals("done",events.last()["type"])
            val stop=java.util.concurrent.atomic.AtomicBoolean(false)
            assertFailsWith<java.util.concurrent.CancellationException>{preview.stream(input,{if(it["type"]=="reasoning")stop.set(true)},stop::get)}
            assertEquals(before,agents.row(selected));assertEquals(versions,agents.history(selected))
            assertFails{preview.preview(input+("expectedRevision" to -1))};assertEquals(4,calls.get())
        }finally{
            Solon.context().getBean(AgentQueueService::class.java).close()
            try{modelId?.let{model->RecruitmentDb.tx{db->
                val fixtureCalls=RecruitmentDb.query(db,"select call_id from hr_agent_task where tenant_id=? and application_id=? and model_id=?",RecruitmentDb.scope+model)
                RecruitmentDb.execute(db,"delete from hr_ai_capacity_lease where tenant_id=? and application_id=? and model_id=?",RecruitmentDb.scope+model)
                RecruitmentDb.execute(db,"delete from hr_agent_task where tenant_id=? and application_id=? and model_id=?",RecruitmentDb.scope+model)
                for(call in fixtureCalls)RecruitmentDb.execute(db,"delete from hr_agent_step_execution where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+call["callId"].toString().toLong())
                RecruitmentDb.update(db,"hr_llm_model",model,mapOf("status" to "disabled","revision" to 2),RecruitmentDb.system)
            }}}
            finally{server.stop(0);try{Solon.stopBlock()}finally{redis.shutdown(0,5,java.util.concurrent.TimeUnit.SECONDS)}}
        }
    }
}
