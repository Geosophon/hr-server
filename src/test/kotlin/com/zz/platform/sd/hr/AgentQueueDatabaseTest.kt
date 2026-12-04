package com.zz.platform.sd.hr

import com.sun.net.httpserver.HttpServer
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** Synthetic local provider only; restores capacity settings and removes its own queue fixtures. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class AgentQueueDatabaseTest {
    @Test fun `durable queue limits competing dispatchers and all completed outcomes release capacity`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38088","--dubbo.protocol.port=22229","--hr.worker.enabled=false","--hr.agent-queue.scope=fixture_AgentQueueDatabaseTest","--hr.agent-queue.enabled=false","--solon.env=test"))
        val queue=Solon.context().getBean(AgentQueueService::class.java)
        val gateway=Solon.context().getBean(LlmGateway::class.java)
        val capacity=Solon.context().getBean(AgentCapacityService::class.java)
        val restarted=AgentQueueService(gateway,capacity)
        val calls=Solon.context().getBean(AgentCallService::class.java)
        val agents=Solon.context().getBean(AgentService::class.java)
        val models=Solon.context().getBean(ModelService::class.java)
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val requests=AtomicInteger();val inFlight=AtomicInteger();val maximum=AtomicInteger()
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val serverThreads=Executors.newCachedThreadPool();server.executor=serverThreads
        val gate=CountDownLatch(1)
        server.createContext("/v1/chat/completions"){exchange->
            val n=inFlight.incrementAndGet();maximum.accumulateAndGet(n,::maxOf);requests.incrementAndGet()
            try{
                val body=LlmRules.json.readValue(exchange.requestBody,Map::class.java)
                val text=body["messages"].toString()
                when {
                    text.contains("fixture_failure")->{exchange.sendResponseHeaders(500,0);exchange.responseBody.use{it.write("{}".toByteArray())}}
                    text.contains("fixture_unknown")->exchange.close()
                    else->{exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0)
                        if(text.contains("fixture_hold"))gate.await(20,TimeUnit.SECONDS)
                        if(text.contains("fixture_timeout"))Thread.sleep(6500)
                        val content="Synthetic queue reply"
                        exchange.responseBody.use{out->out.write(("data: "+RecruitmentDb.encode(mapOf("choices" to listOf(mapOf("index" to 0,"delta" to mapOf("content" to content),"finish_reason" to null))))+"\n\ndata: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n").toByteArray());out.flush()}}
                }
            }catch(e:Exception){/* Timeout/cancellation intentionally closes this synthetic socket. */}
            finally{inFlight.decrementAndGet();exchange.close()}
        }
        server.start()
        Solon.cfg().put("hr.llm.allowed-hosts","127.0.0.1");Solon.cfg().put("hr.llm.allow-internal-http","true");Solon.cfg().put("hr.llm.allow-loopback-test","true")
        val fixtureCalls=mutableListOf<Long>();val fixtureOperations=mutableListOf<Long>();val original=mutableMapOf<Long,Map<String,Any?>>();var modelId:Long?=null
        fun task(id:Long)=RecruitmentDb.row(RecruitmentDb.db(),"hr_agent_task",id,"id,state,outcome,revision,execution_token,finished_at")
        fun eventually(seconds:Int=20,test:()->Boolean){val until=System.nanoTime()+TimeUnit.SECONDS.toNanos(seconds.toLong());while(!test()){if(System.nanoTime()>until)fail("Timed out waiting for synthetic queue assertion");Thread.sleep(100)}}
        try{
            val selected=RecruitmentDb.query("select id,kind,concurrency_limit,capacity_revision from hr_agent where tenant_id=? and application_id=? and status<>'disabled' order by id limit 2",RecruitmentDb.scope)
            assertEquals(2,selected.size)
            for(agent in selected)original[agent["id"].toString().toLong()]=agent
            val first=selected[0]["id"].toString().toLong();val second=selected[1]["id"].toString().toLong()
            val saved=models.save(mapOf("code" to "queue_fixture_${System.currentTimeMillis()}","name" to "合成队列验证（未用于招聘）","baseUrl" to "http://127.0.0.1:${server.address.port}/v1","modelName" to "synthetic-queue","authentication" to "none","timeoutSeconds" to 5,"concurrencyLimit" to 2),RecruitmentDb.system)
            modelId=saved["id"].toString().toLong()
            val model=models.internal(requireNotNull(modelId))
            val before=agents.row(first)
            val configured=agents.capacitySave(mapOf("id" to first,"capacityRevision" to before["capacityRevision"],"concurrencyLimit" to 2),RecruitmentDb.system)
            assertEquals(before["revision"],configured["revision"]);assertEquals(before["lastTestState"],configured["lastTestState"])
            assertEquals(409,assertFailsWith<ZZException>{agents.capacitySave(mapOf("id" to first,"capacityRevision" to before["capacityRevision"],"concurrencyLimit" to 3),RecruitmentDb.system)}.code)
            fun enqueue(text:String,agentId:Long=first,key:String=UUID.randomUUID().toString()):Pair<Long,Long>{
                val agent=agents.row(agentId)
                val call=calls.start(agentId,null,agent["kind"].toString(),"agent_debug",agentId,agent["revision"].toString().toInt(),prompt="Synthetic queue fixture",input=mapOf("text" to text),model=model,requestKey=key)
                if(call !in fixtureCalls)fixtureCalls+=call
                val id=queue.enqueue(call,model,LlmRules.previewRequest(model,"Synthetic queue fixture",text,emptyList(),null,emptyList()),true)
                return id to call
            }
            val key=UUID.randomUUID().toString();val firstTask=enqueue("fixture_hold",key=key)
            assertEquals(firstTask,enqueue("fixture_hold",key=key))
            val batch=listOf(firstTask)+List(4){enqueue("fixture_hold")}
            val competitors=Executors.newFixedThreadPool(2)
            try{val runs=listOf(competitors.submit{queue.runOnce()},competitors.submit{restarted.runOnce()});runs.forEach{it.get(10,TimeUnit.SECONDS)}}finally{competitors.shutdownNow()}
            eventually{requests.get()==2}
            assertEquals(2,queue.summary(first)["runningCount"]);assertEquals(3,queue.summary(first)["queuedCount"])
            // Lowering capacity never stops active calls and prevents further acquisition.
            val current=agents.row(first);agents.capacitySave(mapOf("id" to first,"capacityRevision" to current["capacityRevision"],"concurrencyLimit" to 1),RecruitmentDb.system)
            restarted.runOnce();assertEquals(2,requests.get())
            gate.countDown()
            eventually{queue.runOnce();restarted.runOnce();batch.all{task(it.first)["state"]=="completed"}}
            assertTrue(maximum.get()<=2);assertEquals(5,requests.get())
            assertTrue(batch.all{task(it.first)["outcome"]=="succeeded"&&task(it.first)["finishedAt"]!=null})
            // Reconstructing the dispatcher and repeating a read does not resend a completed request.
            assertEquals("Synthetic queue reply",restarted.await(firstTask.second)["output"])
            queue.enqueue(firstTask.second,model,emptyMap(),true);assertEquals(5,requests.get())
            assertEquals(0,queue.summary(first)["runningCount"])
            // Distinct agents still share a global model cap, across dispatcher instances.
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_llm_model",requireNotNull(modelId),mapOf("concurrencyLimit" to 1),RecruitmentDb.system)}
            val a=enqueue("fixture_ok");val b=enqueue("fixture_ok",second)
            val claimed=assertNotNull(queue.claim(a.first));assertNull(restarted.claim(b.first))
            queue.cancel(a.first,1);assertNotNull(restarted.claim(b.first));queue.cancel(b.first,1)
            assertEquals("cancelled",task(a.first)["outcome"]);assertEquals("cancelled",task(b.first)["outcome"])
            // A lost worker completes UNKNOWN and frees its slot before any manual reconciliation.
            val lost=enqueue("fixture_ok");assertNotNull(queue.claim(lost.first))
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_agent_task",lost.first,mapOf("leaseUntil" to RecruitmentDb.now().minusSeconds(1)),RecruitmentDb.system)}
            restarted.reap();assertEquals("unknown",task(lost.first)["outcome"])
            val following=enqueue("fixture_ok");assertNotNull(queue.claim(following.first));queue.cancel(following.first,1)
            assertEquals(0,queue.summary(first)["runningCount"])
            // Every network end condition releases capacity and allows a normal queued task to start.
            for((mode,outcome) in listOf("fixture_failure" to "failed","fixture_unknown" to "unknown","fixture_timeout" to "timeout")){
                val bad=enqueue(mode);val good=enqueue("fixture_ok")
                eventually(25){queue.runOnce();task(bad.first)["state"]=="completed"&&task(good.first)["state"]=="completed"}
                assertEquals(outcome,task(bad.first)["outcome"],mode);assertEquals("succeeded",task(good.first)["outcome"])
                assertEquals(0,queue.summary(first)["runningCount"])
            }
            // Retry creates a new durable execution; original terminal history is immutable.
            val lostRevision=task(lost.first)["revision"]
            assertFailsWith<ZZException>{queue.retry(mapOf("id" to lost.first,"revision" to lostRevision,"requestKey" to UUID.randomUUID().toString()),RecruitmentDb.system)}
            queue.reconcile(mapOf("id" to lost.first,"revision" to lostRevision,"note" to "合成调用未发送，可安全重试","safeToRetry" to true),RecruitmentDb.system)
            val retryInput=mapOf("id" to lost.first,"revision" to task(lost.first)["revision"],"requestKey" to UUID.randomUUID().toString())
            val retried=queue.retry(retryInput,RecruitmentDb.system);assertEquals(retried,queue.retry(retryInput,RecruitmentDb.system))
            val next=retried["taskId"].toString().toLong()
            fixtureCalls+=RecruitmentDb.row(RecruitmentDb.db(),"hr_agent_task",next,"call_id")["callId"].toString().toLong()
            eventually{restarted.runOnce();task(next)["state"]=="completed"}
            assertEquals("succeeded",task(next)["outcome"]);assertEquals("unknown",task(lost.first)["outcome"])
            // Recover an orphaned multi-step operation from its persisted input. A stale
            // source revision must end it without invoking any model or altering the draft.
            val operations=Solon.context().getBean(AgentOperationService::class.java)
            val beforeOperation=agents.row(first);val requestCount=requests.get()
            val operationInput=mapOf("id" to first,"expectedRevision" to beforeOperation["revision"],"requestKey" to UUID.randomUUID().toString())
            val accepted=operations.submit("test",operationInput,RecruitmentDb.system)
            assertEquals(accepted,operations.submit("test",operationInput,RecruitmentDb.system))
            val operationId=accepted["operationId"].toString().toLong();fixtureOperations+=operationId
            RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_agent_operation",operationId,mapOf("state" to "running","executionToken" to UUID.randomUUID().toString(),"leaseUntil" to RecruitmentDb.now().minusSeconds(1),"input" to RecruitmentDb.encode(mapOf("id" to first,"expectedRevision" to -1))),RecruitmentDb.system)}
            operations.runOnce()
            eventually{operations.list(first).single{it["id"].toString()==operationId.toString()}["state"]=="failed"}
            assertEquals(beforeOperation,agents.row(first));assertEquals(requestCount,requests.get())
            assertFalse(RecruitmentDb.encode(queue.list(first)).contains("requestBody"));assertFalse(RecruitmentDb.encode(queue.list(first)).contains("credentialRef"))
            assertEquals(0,queue.summary(first)["runningCount"])
        }finally{
            gate.countDown();queue.close();restarted.close();server.stop(0);serverThreads.shutdownNow()
            // Only fixture IDs are removed; no production calls, versions or role grants are touched.
            RecruitmentDb.tx{db->
                for(id in fixtureOperations)RecruitmentDb.execute(db,"delete from hr_agent_operation where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+id)
                for(call in fixtureCalls)RecruitmentDb.execute(db,"delete from hr_ai_capacity_lease where tenant_id=? and application_id=? and task_id in (select id from hr_agent_task where call_id=?)",RecruitmentDb.scope+call)
                for(call in fixtureCalls.asReversed())RecruitmentDb.execute(db,"delete from hr_agent_task where tenant_id=? and application_id=? and call_id=?",RecruitmentDb.scope+call)
                for(call in fixtureCalls)RecruitmentDb.execute(db,"delete from hr_agent_step_execution where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+call)
                for((id,row) in original)RecruitmentDb.update(db,"hr_agent",id,mapOf("concurrencyLimit" to row["concurrencyLimit"].toString().toInt(),"capacityRevision" to row["capacityRevision"].toString().toInt()),RecruitmentDb.system)
                modelId?.let{RecruitmentDb.update(db,"hr_llm_model",it,mapOf("status" to "disabled"),RecruitmentDb.system)}
            }
            try{Solon.stopBlock()}finally{redis.shutdown(0,5,TimeUnit.SECONDS)}
        }
    }
}
