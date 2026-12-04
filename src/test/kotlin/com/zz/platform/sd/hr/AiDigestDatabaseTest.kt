package com.zz.platform.sd.hr

import com.sun.net.httpserver.HttpServer
import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.core.tool.SessionContextHolder
import com.zz.platform.sd.core.model.*
import java.util.Date
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.digest.*
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named = "hr.integration", matches = "true")
class AiDigestDatabaseTest {
    @Test fun settingsGenerationRecoveryAndRecipientAccessUseIsolatedStorage() {
        ConfigTable.IS_LOG_SQL_PARAM = false; ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR = false
        Solon.start(HrServerApp::class.java, arrayOf("--server.port=38135", "--dubbo.protocol.port=22335", "--hr.mail-capture.enabled=false", "--hr.meeting.enabled=false", "--hr.livekit.enabled=false", "--hr.rtcTranscription.enabled=false", "--hr.wechat.message.enabled=false", "--hr.worker.enabled=false", "--hr.agent-queue.enabled=false", "--hr.ai-digest.enabled=false", "--hr.offer.documents.enabled=false", "--solon.env=test", "--hr.wecom.api-enabled=false"))
        val fixture = IsolatedRecruitmentFixture()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            try {
                val body = RecruitmentDb.jsonMap(exchange.requestBody.readBytes().decodeToString())
                val messages = body["messages"] as List<*>
                val user = messages.map { RecruitmentDb.jsonMap(it) }.last { it["role"] == "user" }["content"].toString()
                val input = runCatching { RecruitmentDb.jsonMap(user) }.getOrDefault(emptyMap())
                val candidates = (input["candidates"] as? List<*>).orEmpty().map { RecruitmentDb.jsonMap(it) }
                val items = candidates.map { candidate -> mapOf("candidateId" to candidate["id"].toString(), "category" to "opensource", "eventKey" to "synthetic-release-${candidate["id"]}", "title" to "合成项目更新", "summary" to "公开代码更新", "facts" to listOf(mapOf("text" to "公开下载代码", "quote" to candidate["content"].toString().take(16))), "analysis" to "供研发验证", "scenarios" to "技术验证", "availability" to "已公开", "limitations" to "性能待验证", "score" to 80) }
                val content = RecruitmentDb.encode(mapOf("items" to items))
                if (body["stream"] == true) {
                    exchange.responseHeaders.add("Content-Type", "text/event-stream"); exchange.sendResponseHeaders(200, 0)
                    exchange.responseBody.use { out ->
                        out.write(("data: " + RecruitmentDb.encode(mapOf("choices" to listOf(mapOf("delta" to mapOf("content" to content), "finish_reason" to null)))) + "\n\n").toByteArray())
                        out.write("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n".toByteArray())
                    }
                } else {
                    val response = RecruitmentDb.encode(mapOf("choices" to listOf(mapOf("finish_reason" to "stop", "message" to mapOf("content" to content))))).toByteArray()
                    exchange.responseHeaders.add("Content-Type", "application/json"); exchange.sendResponseHeaders(200, response.size.toLong()); exchange.responseBody.use { it.write(response) }
                }
            } finally { exchange.close() }
        }
        server.start()
        Solon.cfg().put("hr.llm.allowed-hosts", "127.0.0.1"); Solon.cfg().put("hr.llm.allow-internal-http", "true"); Solon.cfg().put("hr.llm.allow-loopback-test", "true")
        val timer = Executors.newSingleThreadScheduledExecutor()
        try {
            RecruitmentDb.tx { db -> RecruitmentDb.execute(db, requireNotNull(javaClass.getResourceAsStream("/db/ai_digest_schema.sql")).bufferedReader().use { it.readText() }, emptyList()) }
            val rootRow = RecruitmentDb.query(getSysDb(), "select id,name from zz_user where code='root'").single()
            val root = RecruitmentDb.Actor(JobRules.positiveId(rootRow["id"]), rootRow["name"].toString(), "employee")
            val recipient = RecruitmentDb.query(getSysDb(), "select id,name from zz_user where name='刘辉' and status=1").single()
            val person = RecruitmentDb.Actor(JobRules.positiveId(recipient["id"]), "刘辉", "employee")
            val service = Solon.context().getBean(AiDigestService::class.java)
            val sources = Solon.context().getBean(AiDigestSources::class.java)
            val legacySource = RecruitmentDb.tx { db -> RecruitmentDb.insert(db, "hr_ai_digest_source", mapOf("code" to "openai", "url" to AiDigestSources.initial.first()[2], "adapter" to "rss", "nextPollAt" to RecruitmentDb.now().plusHours(8)), root) }
            assertNotNull(sources.claim("openai", false))
            assertNull(sources.claim("openai", false))
            RecruitmentDb.tx { db -> RecruitmentDb.update(db, "hr_ai_digest_source", legacySource, mapOf("state" to "failed", "leaseToken" to null, "leaseUntil" to null), root) }
            assertNull(sources.claim("openai", true))
            RecruitmentDb.tx { db -> RecruitmentDb.update(db, "hr_ai_digest_source", legacySource, mapOf("nextPollAt" to RecruitmentDb.now().minusMinutes(1)), root) }
            assertNotNull(sources.claim("openai", false))
            RecruitmentDb.tx { db -> RecruitmentDb.update(db, "hr_ai_digest_source", legacySource, mapOf("enabled" to false), root) }
            val models = Solon.context().getBean(ModelService::class.java)
            val agents = Solon.context().getBean(AgentService::class.java)
            val queue = Solon.context().getBean(AgentQueueService::class.java)
            val defaults = service.settings()
            val config = mapOf("categories" to defaults["categories"], "recipientIds" to listOf(person.id.toString()))
            val saved = service.save(config + ("expectedRevision" to 0), root)
            assertEquals(1, saved["revision"].toString().toInt())
            assertFalse(saved["wecomEnabled"] as Boolean)
            assertTrue(service.recipients(mapOf("keyword" to "刘辉")).any { it["value"].toString() == person.id.toString() })
            assertEquals(409, assertFailsWith<ZZException> { service.save(config + ("expectedRevision" to 0), root) }.code)
            val model = models.save(mapOf("code" to "digest_fixture", "name" to "合成资讯模型", "baseUrl" to "http://127.0.0.1:${server.address.port}/v1", "modelName" to "synthetic", "authentication" to "none"), RecruitmentDb.system)
            models.test(mapOf("id" to model["id"], "expectedRevision" to model["revision"]), RecruitmentDb.system)
            timer.scheduleWithFixedDelay({ queue.runOnce() }, 0, 50, TimeUnit.MILLISECONDS)
            val agent = agents.save(mapOf("code" to "digest_fixture", "name" to "合成资讯智能体", "kind" to "ai_digest", "modelIds" to listOf(model["id"]), "prompt" to AiDigestContract.prompt), RecruitmentDb.system)
            agents.publish(mapOf("id" to agent["id"], "expectedRevision" to agent["revision"]), RecruitmentDb.system)
            Solon.cfg().put("hr.ai-digest.enabled", "true")
            val source = RecruitmentDb.tx { db -> RecruitmentDb.insert(db, "hr_ai_digest_source", mapOf("code" to "synthetic", "url" to "https://openai.com/news/rss.xml", "adapter" to "rss", "state" to "ready", "nextPollAt" to RecruitmentDb.now().plusDays(1)), root) }
            RecruitmentDb.tx { db -> RecruitmentDb.insert(db, "hr_ai_digest_candidate", mapOf("sourceId" to source, "externalId" to "synthetic-1", "canonicalUrl" to "https://openai.com/news/synthetic", "title" to "合成资讯", "sourceName" to "合成来源", "publishedAt" to RecruitmentDb.now().minusHours(1), "content" to "合成项目发布了可公开下载的代码，许可证为Apache-2.0，实际性能需要进一步验证。", "contentHash" to "0".repeat(64)), root) }
            // An earlier combined generation/send task must not block local manual collection.
            service.schedule(AiDigestRules.localTime(java.time.LocalDate.now(AiDigestRules.zone), 10))
            Solon.cfg().put("solon.env", "dev")
            // Recipient bindings are checked when sending, after collection has completed.
            val request = config + mapOf("recipientIds" to listOf("9223372036854775806"), "requestKey" to UUID.randomUUID().toString())
            val result = service.collect(request, root)
            assertEquals(result["id"], service.collect(request, root)["id"])
            val changed = request + ("categories" to AiDigestRules.defaults.map { it + ("count" to 1) })
            assertEquals(409, assertFailsWith<ZZException> { service.collect(changed, root) }.code)
            val id = JobRules.positiveId(result["id"])
            val sendInput = mapOf("id" to id.toString(), "recipientIds" to listOf(person.id.toString()))
            assertEquals(503, assertFailsWith<ZZException> { service.send(sendInput, root) }.code)
            Solon.cfg().put("hr.wecom.api-enabled", "true")
            assertEquals(409, assertFailsWith<ZZException> { service.send(sendInput, root) }.code)
            Solon.cfg().put("hr.wecom.api-enabled", "false")
            // Drive the normal worker entry point. Notification workers remain disabled.
            val worker = Solon.context().getBean(AiDigestWorker::class.java)
            for (iteration in 0 until 100) {
                if (service.row(id)["state"] == "ready") break
                RecruitmentDb.tx { db ->
                    val changes = mutableMapOf<String, Any?>("availableAt" to RecruitmentDb.now())
                    // Simulate process loss after the first durable model call was created.
                    if (iteration == 1) changes.putAll(mapOf("leaseToken" to "expired-process", "leaseUntil" to RecruitmentDb.now().minusMinutes(1)))
                    RecruitmentDb.update(db, "hr_ai_digest", id, changes, root)
                }
                worker.runOnce()
                Thread.sleep(50)
            }
            val prepared = service.row(id)
            assertEquals("ready", prepared["state"])
            assertTrue(RecruitmentDb.query("select id from hr_notification_task where event_type=?", listOf(AiDigestRules.EVENT)).isEmpty())
            val progress = service.progress(id, root)
            assertEquals("ready", progress["state"])
            assertEquals(1, (progress["items"] as List<*>).size)
            val collectionSnapshot = prepared["configSnapshot"].toString()
            val daily = RecruitmentDb.query("select id from hr_ai_digest where trigger_kind='daily'").single()
            val dailySettings = service.detail(JobRules.positiveId(daily["id"]), root)["settingsSnapshot"] as Map<*, *>
            val frozenPerson = (dailySettings["recipients"] as List<*>).single() as Map<*, *>
            assertEquals(person.id.toString(), frozenPerson["value"])
            assertEquals(person.name, frozenPerson["label"])
            assertEquals("queued", RecruitmentDb.query("select state from hr_ai_digest where trigger_kind='daily'").single()["state"])
            assertEquals(503, assertFailsWith<ZZException> { service.send(sendInput, root) }.code)
            Solon.cfg().put("solon.env", "test")
            Solon.cfg().put("hr.wecom.api-enabled", "true")
            service.send(sendInput, root)
            service.send(sendInput, root)
            val published = service.row(id)
            assertEquals("published", published["state"])
            assertEquals("1", published["itemCount"].toString())
            assertEquals(collectionSnapshot, published["configSnapshot"].toString())
            val callId = RecruitmentDb.query("select id,state from hr_agent_step_execution where source_type='ai_digest'").single()
            assertEquals("succeeded", callId["state"])
            val detail = service.detail(id, root)
            val settingsSnapshot = detail["settingsSnapshot"] as Map<*, *>
            assertEquals(config["categories"], settingsSnapshot["categories"])
            assertEquals("9223372036854775806", ((settingsSnapshot["recipients"] as List<*>).single() as Map<*, *>)["value"])
            val recordedCall = (detail["calls"] as List<*>).single() as Map<*, *>
            assertEquals(callId["id"].toString(), recordedCall["id"].toString())
            assertTrue((recordedCall["streamEvents"] as List<*>).isNotEmpty())
            service.schedule(AiDigestRules.localTime(java.time.LocalDate.now(AiDigestRules.zone), 10))
            PlatformHolder.setTenant("zz"); PlatformHolder.setApplication("hr")
            val listing = Solon.context().getBean(AiDigestListDataset::class.java)
            fun list(extra: Map<String, Any?> = emptyMap()): List<*> = SessionContextHolder.withSession(Session("synthetic-digest", Date(), User(code="root", name=root.name).apply { this.id=root.id }, listOf("root"))) {
                val response = listing.execute(Context(ZZUrl("hr", "qw", "aiDigestList", "search"), mutableMapOf("aiDigest.list" to (mapOf("page" to 1, "pageSize" to 20, "requireConfig" to 1) + extra)))) as Map<*, *>
                response["data"] as List<*>
            }
            assertEquals(2, list().size)
            val listed = list().map { it as Map<*, *> }.single { it["id"].toString() == id.toString() }
            assertEquals(published["businessDate"].toString(), listed["businessDate"])
            assertEquals(RecruitmentDb.instant(published["foundTime"]).withNano(0), RecruitmentDb.instant(listed["foundTime"]).withNano(0))
            assertEquals(1, list(mapOf("state" to "published", "dispatchState" to "pending")).size)
            assertTrue(list(mapOf("state" to "failed")).isEmpty())
            PlatformHolder.clear()
            assertEquals(1, (service.detail(id, person)["items"] as List<*>).size)
            assertEquals(403, assertFailsWith<ZZException> { service.detail(id, person.copy(id = person.id + 999)) }.code)
            // Exercise the actual session interceptor and Mapping of the notification target.
            val sessions = Solon.context().getBean(com.zz.platform.sd.core.tool.SessionTool::class.java)
            val redis = Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
            val session = Session(UUID.randomUUID().toString(), Date(System.currentTimeMillis()+60000), User(code="digest_http",name=person.name,status=1).apply { this.id=person.id }, emptyList(), Tenant(tenantId="zz"), Application(applicationId="hr"))
            val bucket = redis.getBucket<Session>(sessions.getSessionKey(session.sessionId))
            bucket.set(session, java.time.Duration.ofMinutes(1))
            try {
                val client = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(5)).build()
                fun request(token: String): Map<String, Any?> {
                    val url = "http://127.0.0.1:38135" + Solon.cfg().get("server.context-path") + "/hr/qw/aiDigestView/detail"
                    val builder = java.net.http.HttpRequest.newBuilder(java.net.URI(url)).timeout(java.time.Duration.ofSeconds(10)).header("Content-Type","application/json")
                    if (token.isNotEmpty()) builder.header("sessionId",token)
                    val response = client.send(builder.POST(java.net.http.HttpRequest.BodyPublishers.ofString(RecruitmentDb.encode(mapOf("aiDigest.receivedDetail" to mapOf("id" to id.toString()))))).build(),java.net.http.HttpResponse.BodyHandlers.ofString())
                    return RecruitmentDb.jsonMap(response.body())
                }
                assertEquals("200",request(session.sessionId)["code"].toString())
                assertEquals("401",request("")["code"].toString())
            } finally { bucket.delete(); assertFalse(bucket.isExists) }
            val notices = RecruitmentDb.query("select id,event_type,recipient_id,payload::text as payload,channel,state from hr_notification_task where event_type=?", listOf(AiDigestRules.EVENT))
            assertEquals(1, notices.size)
            assertEquals("pending", notices.single()["state"])
            assertNull(service.validateNotice(notices.single()))
            service.schedule(AiDigestRules.localTime(java.time.LocalDate.now(AiDigestRules.zone), 10))
            service.schedule(AiDigestRules.localTime(java.time.LocalDate.now(AiDigestRules.zone), 10))
            assertEquals("1", RecruitmentDb.query("select count(*) as n from hr_ai_digest where trigger_kind='daily'").single()["n"].toString())
            // Settings changes preserve the already-created configuration snapshot.
            val before = published["configSnapshot"].toString()
            val nextCategories = AiDigestRules.defaults.map { it + ("prompt" to "下一次采集的新提示词") }
            service.save(config + mapOf("categories" to nextCategories, "expectedRevision" to 1), root)
            assertEquals(before, service.row(id)["configSnapshot"].toString())
            assertEquals(config["categories"], (service.detail(id, root)["settingsSnapshot"] as Map<*, *>)["categories"])
            // Read all batches of this collection, including histories longer than the usual 20-call page.
            val originalCall = RecruitmentDb.row(RecruitmentDb.db(), "hr_agent_step_execution", JobRules.positiveId(callId["id"]), "agent_id,agent_version_id")
            val calls = Solon.context().getBean(AgentCallService::class.java)
            repeat(21) {
                calls.start(JobRules.positiveId(originalCall["agentId"]), JobRules.positiveId(originalCall["agentVersionId"]), "ai_digest", "ai_digest", id, 1, prompt = "合成历史调用", input = emptyMap(), model = mapOf("name" to "合成回放模型"))
            }
            val history = service.detail(id, root)["calls"] as List<*>
            assertEquals(22, history.size)
            assertEquals(callId["id"].toString(), (history.first() as Map<*, *>)["id"].toString())
            // Historical records without frozen names show the stored IDs.
            val dailyId = JobRules.positiveId(daily["id"])
            val legacy = RecruitmentDb.jsonMap(service.row(dailyId)["configSnapshot"]) - "recipientSnapshot" - "identities"
            RecruitmentDb.tx { db -> RecruitmentDb.update(db, "hr_ai_digest", dailyId, mapOf("configSnapshot" to RecruitmentDb.encode(legacy)), root) }
            val legacySettings = service.detail(dailyId, root)["settingsSnapshot"] as Map<*, *>
            assertEquals(false, legacySettings["capturedAtCollection"])
            val legacyPerson = (legacySettings["recipients"] as List<*>).single() as Map<*, *>
            assertEquals(person.id.toString(), legacyPerson["value"])
            assertNull(legacyPerson["label"])
        } finally {
            timer.shutdown(); if (!timer.awaitTermination(10, TimeUnit.SECONDS)) timer.shutdownNow(); server.stop(0); Solon.cfg().put("hr.ai-digest.enabled", "false"); fixture.close(); Solon.stop()
        }
    }
}
