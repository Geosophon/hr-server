package com.zz.platform.sd.hr

import com.sun.net.httpserver.HttpServer
import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

/** A local synthetic protocol server, never a real provider or real candidate. */
@EnabledIfSystemProperty(named="hr.integration",matches="true")
class AiManagementDatabaseTest {
    @Test fun `local protocol secret masking revisions publishing and disable are enforced`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38084","--dubbo.protocol.port=22225","--hr.worker.enabled=false","--solon.env=test"))
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val calls=AtomicInteger();val contractOk=java.util.concurrent.atomic.AtomicBoolean(false);val connectionOk=java.util.concurrent.atomic.AtomicBoolean(true);val key="synthetic-fixture-secret-only"
        server.createContext("/v1/chat/completions"){exchange->
            try {
                assertEquals("Bearer $key",exchange.requestHeaders.getFirst("Authorization"))
                val body=String(exchange.requestBody.readAllBytes())
                assertFalse(body.contains(key))
                val request=LlmRules.json.readValue(body,Map::class.java)
                val messages=request["messages"] as List<*>
                val input=LlmRules.json.readValue((messages.last() as Map<*,*>)["content"].toString(),Map::class.java)
                val output=if(input["purpose"]=="synthetic_connection_test")mapOf("ok" to true)else mapOf("valid" to if(contractOk.get())true else"invalid","issues" to emptyList<String>())
                calls.incrementAndGet()
                if(request["stream"]==true){
                    if(!connectionOk.get()){exchange.sendResponseHeaders(401,0);exchange.responseBody.use{it.write("{\"error\":{\"code\":\"synthetic_denied\"}}".toByteArray())};return@createContext}
                    exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0)
                    // Reasoning is valid connectivity, without requiring a final JSON answer.
                    exchange.responseBody.use{it.write("data: {\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"synthetic probe thought\"},\"finish_reason\":null}]}\n\n".toByteArray());it.flush()}
                    return@createContext
                }
                val response=LlmRules.json.writeValueAsBytes(mapOf("id" to "synthetic-call-${calls.get()}","choices" to listOf(mapOf("finish_reason" to "stop","message" to mapOf("content" to LlmRules.json.writeValueAsString(output)))),"usage" to mapOf("prompt_tokens" to 10,"completion_tokens" to 5,"total_tokens" to 15)))
                exchange.responseHeaders.add("Content-Type","application/json");exchange.sendResponseHeaders(200,response.size.toLong());exchange.responseBody.use{it.write(response)}
            }finally{exchange.close()}
        }
        server.start()
        val secretDir=Files.createTempDirectory("hr-ai-fixture-")
        Solon.cfg().put("hr.llm.allowed-hosts","127.0.0.1");Solon.cfg().put("hr.llm.allow-internal-http","true");Solon.cfg().put("hr.llm.allow-loopback-test","true");Solon.cfg().put("hr.llm.credentials-dir",secretDir.toString())
        val models=Solon.context().getBean(ModelService::class.java);val agents=Solon.context().getBean(AgentService::class.java)
        val redis=requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java)){"Test context RedissonClient not registered"}
        val user=getSysDb().selects("select id,name from zz_user where code=?",configs{params("root")}).getRow(0)
        val actor=RecruitmentDb.Actor(user.getLong("id"),user["name"].toString(),"employee")
        var modelId:Long?=null;var original:Map<String,Any?>?=null
        try {
            val input=mapOf<String,Any?>("code" to "test_model_${System.currentTimeMillis()}","name" to "合成接口fixture模型（未用于招聘）","baseUrl" to "http://127.0.0.1:${server.address.port}/v1","modelName" to "synthetic-model","keyAction" to "replace","secret" to key)
            val model=models.save(input,actor);val id=model["id"].toString().toLong();modelId=id
            assertEquals(true,model["credentialConfigured"])
            assertFalse(model.containsKey("credentialRef"));assertFalse(RecruitmentDb.encode(model).contains(key))
            assertFalse(models.ready(models.internal(id)))
            val tested=models.test(mapOf("id" to id,"expectedRevision" to 1),actor)
            assertEquals("succeeded",tested["lastTestState"])
            assertEquals(1,calls.get());assertTrue(models.ready(models.internal(id)))
            val file=secretDir.resolve("entries.json")
            assertFalse(Files.exists(file),"Model credentials no longer write machine-local files")
            val encrypted=RecruitmentDb.query("select cipher_text from hr_llm_credential where tenant_id=? and application_id=? and reference=?",RecruitmentDb.scope+models.internal(id)["credentialRef"]).single()["cipherText"].toString()
            assertFalse(encrypted.contains(key))
            val changedModel=models.save(input.filterKeys{it !in setOf("secret","keyAction")}+mapOf("id" to id,"expectedRevision" to tested["revision"],"keyAction" to "keep","timeoutSeconds" to 60),actor)
            assertFalse(models.ready(models.internal(id)));assertEquals(1,calls.get())
            val review=RecruitmentDb.query("select id from hr_agent where tenant_id=? and application_id=? and kind='review'",RecruitmentDb.scope).single()
            val agentId=review["id"].toString().toLong();original=agents.row(agentId)
            assertNull(original["currentVersionId"],"Fixture requires an unpublished review draft")
            val values=original.filterKeys{it in setOf("id","code","name","kind","description","modelId","prompt")}
            val draft=agents.save(values+mapOf("modelId" to id,"prompt" to AgentContracts.prompt("review"),"expectedRevision" to original["revision"]),actor)
            connectionOk.set(false)
            assertFails{agents.publish(mapOf("id" to agentId,"expectedRevision" to draft["revision"]),actor)}
            assertEquals(2,calls.get());assertEquals("untested",agents.detail(agentId)["lastTestState"]);assertNull(agents.row(agentId)["currentVersionId"])
            connectionOk.set(true)
            assertFails{agents.publish(mapOf("id" to agentId,"expectedRevision" to draft["revision"]),actor)}
            assertEquals(4,calls.get());assertEquals("succeeded",models.detail(id)["lastTestState"]);assertEquals(changedModel["revision"],models.detail(id)["lastTestRevision"])
            assertEquals("failed",agents.detail(agentId)["lastTestState"]);contractOk.set(true)
            val test=agents.test(mapOf("id" to agentId,"expectedRevision" to draft["revision"]),actor)
            assertEquals("succeeded",test["lastTestState"]);assertEquals(5,calls.get())
            val published=agents.publish(mapOf("id" to agentId,"expectedRevision" to draft["revision"]),actor)
            assertEquals("published",published["status"]);assertTrue(agents.ready("review"))
            val version=agents.history(agentId).first();assertEquals(AgentContracts.prompt("review"),version["prompt"])
            val changed=agents.save(values+mapOf("modelId" to id,"prompt" to AgentContracts.prompt("review")+"\n这是未发布的合成修改。","expectedRevision" to published["revision"]),actor)
            assertEquals(version["prompt"],agents.current("review")?.get("prompt"))
            assertFails{agents.publish(mapOf("id" to agentId,"expectedRevision" to published["revision"]),actor)}
            val autoPublished=agents.publish(mapOf("id" to agentId,"expectedRevision" to changed["revision"]),actor)
            assertEquals(published["versionNo"].toString().toInt()+1,autoPublished["versionNo"].toString().toInt());assertEquals(7,calls.get())
            val disabled=agents.disable(mapOf("id" to agentId,"expectedRevision" to autoPublished["revision"]),actor)
            assertFalse(agents.ready("review"))
            val enabled=agents.enable(mapOf("id" to agentId,"expectedRevision" to disabled["revision"]),actor)
            assertEquals("published",enabled["status"]);assertTrue(agents.ready("review"))
            val currentModel=models.detail(id)
            models.save(input.filterKeys{it !in setOf("secret","keyAction")}+mapOf("id" to id,"expectedRevision" to currentModel["revision"],"keyAction" to "clear"),actor)
            assertFalse(agents.ready("review"))
        } finally {
            try {
                // Restore the original draft and its binding, retaining clearly synthetic history.
                original?.let{row->RecruitmentDb.tx{db->
                    val maxVersion=RecruitmentDb.query(db,"select coalesce(max(version_no),0) as n from hr_agent_version where tenant_id=? and application_id=? and agent_id=?",RecruitmentDb.scope+row["id"].toString().toLong()).single()["n"].toString().toInt()
                    val restored=row.filterKeys{it!="id"}.mapValues{(k,v)->if(k=="modelId"||k=="currentVersionId")v?.toString()?.toLong()else v}+mapOf("versionNo" to maxVersion)
                    RecruitmentDb.update(db,"hr_agent",row["id"].toString().toLong(),restored,RecruitmentDb.system)
                    RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "agent","entityId" to row["id"].toString().toLong(),"operation" to "synthetic_fixture_restore","reason" to "恢复原草稿及绑定，保留合成版本历史","metadata" to RecruitmentDb.encode(mapOf("retainedVersion" to maxVersion))),RecruitmentDb.system)
                }}
                modelId?.let{id->val current=models.internal(id);RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_llm_model",id,mapOf("status" to "disabled","credentialRef" to null,"revision" to current["revision"].toString().toInt()+1),RecruitmentDb.system)}}
            } finally {
                server.stop(0)
                try{Solon.stopBlock()}finally{redis.shutdown(0,5,java.util.concurrent.TimeUnit.SECONDS)}
                // Disposable synthetic key material in the explicitly created temporary directory.
                Files.walk(secretDir).use{paths->paths.sorted(Comparator.reverseOrder()).forEach{Files.deleteIfExists(it)}}
            }
        }
    }
}
