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
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.*
import kotlin.test.*

/** Disposable schema and localhost-only providers; no existing model, agent or applicant is modified. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class AgentModelPoolDatabaseTest {
    @Test fun `multi model publish round robin idempotency concurrency media filtering and old versions work together`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38107","--dubbo.protocol.port=22307","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--hr.agent-queue.scope=fixture_model_pool","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val fixture=IsolatedRecruitmentFixture()
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val received=CopyOnWriteArrayList<String>()
        server.createContext("/v1/chat/completions"){exchange->try{
            val request=RecruitmentDb.json.readValue(exchange.requestBody,Map::class.java)
            received+=request["model"].toString()
            val content=RecruitmentDb.encode(mapOf("valid" to true,"issues" to emptyList<String>()))
            if(request["stream"]==true){
                exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0)
                exchange.responseBody.use{out->out.write(("data: "+RecruitmentDb.encode(mapOf("choices" to listOf(mapOf("index" to 0,"delta" to mapOf("content" to content),"finish_reason" to null))))+"\n\ndata: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n").toByteArray());out.flush()}
            }else{
                val body=RecruitmentDb.encode(mapOf("choices" to listOf(mapOf("finish_reason" to "stop","message" to mapOf("content" to content))))).toByteArray()
                exchange.responseHeaders.add("Content-Type","application/json");exchange.sendResponseHeaders(200,body.size.toLong());exchange.responseBody.use{it.write(body)}
            }
        }finally{exchange.close()}}
        server.start()
        Solon.cfg().put("hr.llm.allowed-hosts","127.0.0.1");Solon.cfg().put("hr.llm.allow-internal-http","true");Solon.cfg().put("hr.llm.allow-loopback-test","true")
        val models=Solon.context().getBean(ModelService::class.java);val agents=Solon.context().getBean(AgentService::class.java)
        val router=Solon.context().getBean(AgentModelRouter::class.java);val queue=Solon.context().getBean(AgentQueueService::class.java)
        val preview=Solon.context().getBean(AgentPreviewService::class.java)
        val timer=Executors.newSingleThreadScheduledExecutor()
        // The normal worker is disabled. This dispatcher only sees the disposable schema and fixture scope.
        timer.scheduleWithFixedDelay({try{queue.runOnce()}catch(_:Exception){}},0,100,TimeUnit.MILLISECONDS)
        try {
            val ids=(1..3).map{n->val model=models.save(mapOf("code" to "pool_$n","name" to "合成模型$n","baseUrl" to "http://127.0.0.1:${server.address.port}/v1","modelName" to "fixture-$n","authentication" to "none","imageInputEnabled" to (n==3)),RecruitmentDb.system)
                val id=JobRules.positiveId(model["id"]);assertEquals("succeeded",models.test(mapOf("id" to id,"expectedRevision" to model["revision"]),RecruitmentDb.system)["lastTestState"]);id}
            var agent=agents.save(mapOf("code" to "pool_review","name" to "合成轮询智能体","kind" to "review","modelIds" to ids.map{it.toString()},"prompt" to AgentContracts.prompt("review")),RecruitmentDb.system)
            val aid=JobRules.positiveId(agent["id"])
            assertEquals(ids.map{it.toString()},agent["modelIds"])
            val settings=RecruitmentDb.jsonMap(Files.readString(Path.of("src/main/resources/dataset-settings/hr/agent.list.json")))
            val configuredColumns=(RecruitmentDb.jsonMap(settings["joins"])["cols"] as List<*>).joinToString(",")
            val listing=RecruitmentDb.query("select $configuredColumns from hr_agent t1 left join hr_llm_model m on m.id=t1.model_id and m.tenant_id=t1.tenant_id and m.application_id=t1.application_id where t1.id=?",listOf(aid)).single()
            assertEquals("合成模型1、合成模型2、合成模型3",listing["modelName"],"The configured list query displays every model in binding order")
            val baseline=received.size
            agent=agents.publish(mapOf("id" to aid,"expectedRevision" to agent["revision"]),RecruitmentDb.system)
            assertEquals(3,received.size-baseline,"Publishing validates every model's business contract")
            val version=requireNotNull(agents.current("review"))
            assertEquals(ids.map{it.toString()},AgentModels.snapshots(version).map{it["id"]})
            val chosen=List(7){router.published(version,"ordered:$it")["id"].toString()}
            assertEquals(List(7){ids[it%3].toString()},chosen)
            assertEquals(chosen.first(),AgentModelRouter(models).published(version,"ordered:0")["id"].toString(),"A reconstructed router must reuse the durable choice")
            val count=RecruitmentDb.query("select count(*) as n from hr_agent_model_selection").single()["n"]
            router.published(version,"ordered:0")
            assertEquals(count,RecruitmentDb.query("select count(*) as n from hr_agent_model_selection").single()["n"])
            val executor=Executors.newFixedThreadPool(6)
            try {
                val concurrent=(1..12).map{n->executor.submit<String>{AgentModelRouter(models).published(version,"parallel:$n")["id"].toString()}}.map{it.get(20,TimeUnit.SECONDS)}
                assertEquals(ids.associate{it.toString() to 4},concurrent.groupingBy{it}.eachCount(),"Concurrent workers share one cursor")
                val same=(1..6).map{executor.submit<String>{router.published(version,"same-key")["id"].toString()}}.map{it.get(20,TimeUnit.SECONDS)}
                assertEquals(1,same.distinct().size)
            }finally{executor.shutdownNow()}
            assertEquals(ids[2].toString(),router.published(version,"image-only"){it["imageInputEnabled"]==true}["id"])
            RecruitmentDb.tx{RecruitmentDb.update(it,"hr_llm_model",ids[1],mapOf("status" to "disabled"),RecruitmentDb.system)}
            val available=List(6){router.published(version,"skip:$it")["id"].toString()}
            assertEquals(setOf(ids[0].toString(),ids[2].toString()),available.toSet())
            assertEquals(3,available.count{it==ids[0].toString()})
            val input=mapOf("id" to aid,"expectedRevision" to agent["revision"],"kind" to "review","modelIds" to ids.map{it.toString()},"prompt" to agent["prompt"],"text" to "合成调试输入","requestKey" to UUID.randomUUID().toString())
            val before=agents.row(aid);val first=preview.submit(input,RecruitmentDb.system);val repeat=preview.submit(input,RecruitmentDb.system)
            assertEquals(first["taskId"],repeat["taskId"]);assertEquals(first["modelName"],repeat["modelName"])
            assertEquals(before,agents.row(aid),"Dispatch does not save draft or change its revision/audit")
            assertEquals(true,first["debugOnly"])
            val response=Solon.context().getBean(AgentCallService::class.java).awaitPreview(JobRules.positiveId(first["callId"]),null){false}
            assertEquals(true,RecruitmentDb.jsonMap(response["output"])["valid"])
            val call=RecruitmentDb.row(RecruitmentDb.db(),"hr_agent_step_execution",JobRules.positiveId(first["callId"]),"model_name")
            assertEquals(first["modelName"],call["modelName"])
            val legacy=version-"modelSnapshots"
            assertEquals(ids.first().toString(),router.published(legacy,"legacy-version")["id"])
            val changed=agents.save(mapOf("id" to aid,"expectedRevision" to agent["revision"],"code" to agent["code"],"name" to agent["name"],"kind" to "review","prompt" to agent["prompt"],"modelIds" to listOf(ids[2].toString())),RecruitmentDb.system)
            assertEquals(3,AgentModels.snapshots(requireNotNull(agents.current("review"))).size,"Editing draft must not change the published pool")
            assertEquals(listOf(ids[2].toString()),changed["modelIds"])
            for(mid in listOf(ids.first(),ids.last()))RecruitmentDb.tx{RecruitmentDb.update(it,"hr_llm_model",mid,mapOf("status" to "disabled"),RecruitmentDb.system)}
            assertFalse(agents.ready("review"))
            assertEquals(503,assertFailsWith<ZZException>{router.published(version,"all-disabled")}.code)
        } finally {
            timer.shutdown();timer.awaitTermination(15,TimeUnit.SECONDS);queue.close();server.stop(0)
            try{fixture.close()}finally{try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}}
        }
    }
}
