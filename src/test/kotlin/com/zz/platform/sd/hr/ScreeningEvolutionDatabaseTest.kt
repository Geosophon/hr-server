package com.zz.platform.sd.hr

import com.sun.net.httpserver.HttpServer
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.*
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.net.InetSocketAddress
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

@EnabledIfSystemProperty(named = "hr.integration", matches = "true")
class ScreeningEvolutionDatabaseTest {
    @Test fun `isolated nightly workflow analyses replays publishes and restores without changing old results`() {
        ConfigTable.IS_LOG_SQL_PARAM = false
        ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR = false
        Solon.start(HrServerApp::class.java, arrayOf("--server.port=38084", "--dubbo.protocol.port=22225",
            "--solon.env=test", "--hr.worker.enabled=false", "--hr.agent-queue.enabled=false",
            "--hr.screening-evolution.enabled=true", "--hr.offer.documents.enabled=false", "--hr.meeting.enabled=false"))
        val redis = requireNotNull(Solon.context().getBean(org.redisson.api.RedissonClient::class.java))
        val isolated = IsolatedRecruitmentFixture()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = AtomicInteger()
        val oldClock = ScreeningEvolutionRules.clock
        val night = Instant.parse("2026-11-26T19:00:00Z")
        ScreeningEvolutionRules.clock = Clock.fixed(night, ZoneOffset.UTC)
        fun report(score: Int) = mapOf("report" to mapOf("recommendation" to "recommend_review", "score" to score,
            "summary" to "合成资料显示数据库项目实践", "evidence" to listOf("job", "resume"), "missing" to emptyList<String>(),
            "dimensions" to mapOf("practice" to score), "strengths" to listOf("SQL索引项目符合数据库实践要求"), "gaps" to emptyList<String>()))
        server.createContext("/v1/chat/completions") { exchange ->
            try {
                val body = RecruitmentDb.json.readValue(exchange.requestBody, Map::class.java)
                val messages = body["messages"] as List<*>
                val last = (messages.last() as Map<*, *>)["content"].toString()
                val prompt = (messages.first() as Map<*, *>)["content"].toString()
                val output: Any = if (last.contains("synthetic_connection_test")) "connected" else {
                    requests.incrementAndGet()
                    val input = RecruitmentDb.jsonMap(last)
                    if (input.containsKey("cases")) {
                        val cases = RecruitmentDb.jsonList(RecruitmentDb.encode(input["cases"]))
                        val evidence = mapOf("path" to "/input/resume/projects/0/description", "quote" to "SQL索引")
                        mapOf("findings" to cases.map { mapOf("caseId" to it["caseId"], "category" to "undervalued_project", "reason" to "简历已有数据库实践被低估", "evidence" to listOf(evidence)) },
                            "rules" to listOf(mapOf("jobId" to cases.first()["jobId"], "category" to "undervalued_project", "text" to "对明确描述SQL索引优化过程的项目实践给予相应实践评价。",
                                "supportCaseIds" to cases.map { it["caseId"] }, "evidence" to cases.map { evidence + ("caseId" to it["caseId"]) })))
                    } else {
                        val resume = RecruitmentDb.jsonMap(input["resume"])
                        val fixtureRole = resume["fixtureRole"]?.toString()
                        val changed = prompt.contains(ScreeningEvolutionContract.START)
                        report(when (fixtureRole) { "low" -> if (changed) 82 else 70; "negative" -> 50; else -> 85 })
                    }
                }
                val text = if (output is String) output else RecruitmentDb.encode(output)
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.use { stream ->
                    val frame = mapOf("choices" to listOf(mapOf("index" to 0, "delta" to mapOf("content" to text), "finish_reason" to "stop")))
                    stream.write(("data: " + RecruitmentDb.encode(frame) + "\n\ndata: [DONE]\n\n").toByteArray())
                }
            } finally { exchange.close() }
        }
        server.start()
        try {
            RecruitmentDb.tx { db -> RecruitmentDb.execute(db, requireNotNull(javaClass.getResource("/db/screening_evolution_schema.sql")).readText(), emptyList()) }
            RecruitmentDb.tx { db -> RecruitmentDb.execute(db, requireNotNull(javaClass.getResource("/db/screening_evolution_schema.sql")).readText(), emptyList()) }
            assertTrue(ScreeningEvolutionState.ready())
            Solon.cfg().put("hr.llm.allow-loopback-test", "true")
            Solon.cfg().put("hr.llm.allow-internal-http", "true")
            Solon.cfg().put("hr.llm.allowed-hosts", "127.0.0.1")
            val models = Solon.context().getBean(ModelService::class.java)
            val agents = Solon.context().getBean(AgentService::class.java)
            val evolution = Solon.context().getBean(ScreeningEvolutionService::class.java)
            val queue = Solon.context().getBean(AgentQueueService::class.java)
            val jobs = Solon.context().getBean(JobRepository::class.java)
            val rootRow = RecruitmentDb.query(getSysDb(), "select id,name from zz_user where code='root'").single()
            val actor = RecruitmentDb.Actor(JobRules.positiveId(rootRow["id"]), rootRow["name"].toString(), "employee")
            val jobActor = JobAccess.Actor(actor.id, actor.name)
            val model = models.save(mapOf("code" to "evolution_fixture", "name" to "合成复盘模型", "baseUrl" to "http://127.0.0.1:${server.address.port}/v1", "modelName" to "synthetic", "authentication" to "none"), actor)
            models.test(mapOf("id" to model["id"], "expectedRevision" to model["revision"]), actor)
            val saved = agents.save(mapOf("code" to "evolution_screen", "name" to "合成初筛", "kind" to "screen", "modelIds" to listOf(model["id"]), "prompt" to AgentContracts.prompt("screen")), actor)
            val published = agents.publish(mapOf("id" to saved["id"], "expectedRevision" to saved["revision"]), actor)
            val agentId = JobRules.positiveId(published["id"])
            val originalVersion = JobRules.positiveId(agents.row(agentId)["currentVersionId"])
            fun makeJob(code: String): Map<String, Any?> {
                val category = RecruitmentDb.query("select id from hr_job_category where tenant_id=? and application_id=? and parent_id is not null limit 1", RecruitmentDb.scope).single()
                val draft = jobs.save(mapOf("jobCode" to code, "title" to "合成数据库岗位$code", "departmentId" to jobs.departments().first()["id"], "location" to "合成地点",
                    "targetType" to "campus", "education" to "any", "responsibilities" to "数据库优化", "requirements" to "SQL索引", "categoryId" to category["id"],
                    "interviewDurationMinutes" to 30, "firstInterviewMode" to "human"), jobActor)
                return jobs.publish(JobRules.positiveId(draft["id"]), 1, jobActor)
            }
            val job = makeJob("EVOLVE_A")
            val otherJob = makeJob("EVOLVE_B")
            val initialReports = mutableListOf<Pair<Long, String>>()
            fun makeCandidate(index: Int, role: String) = RecruitmentDb.tx { db ->
                val position = if (role == "outside") otherJob else job
                val candidate = RecruitmentDb.insert(db, "hr_candidate", mapOf("name" to "合成候选人$index", "profile" to "{}", "status" to "active", "revision" to 1), actor)
                val asset = RecruitmentDb.insert(db, "hr_asset", mapOf("candidateId" to candidate, "kind" to "resume", "fileName" to "synthetic.pdf", "storageKey" to UUID.randomUUID().toString(), "mimeType" to "application/pdf", "byteSize" to 1, "sha256" to "0".repeat(64), "status" to "validated"), actor)
                val resume = RecruitmentDb.insert(db, "hr_resume_version", mapOf("candidateId" to candidate, "assetId" to asset, "versionNo" to 1, "profile" to "{}", "resumeText" to "合成简历", "confirmed" to true), actor)
                val app = RecruitmentDb.insert(db, "hr_application", mapOf("candidateId" to candidate, "jobId" to position["id"], "jobVersionId" to position["publishedVersionId"], "resumeVersionId" to resume,
                    "state" to "interview_passed", "revision" to 1, "idempotencyKey" to UUID.randomUUID().toString(), "snapshot" to "{}"), actor)
                val input = mapOf("job" to mapOf("title" to position["title"], "requirements" to "SQL索引", "_internalContext" to mapOf("jobId" to position["id"], "jobVersionId" to position["publishedVersionId"])),
                    "resume" to mapOf("fixtureRole" to if (role == "training") "low" else role, "projects" to listOf(mapOf("description" to "设计SQL索引优化查询"))))
                val screenScore = when (role) { "training", "low" -> 70; "negative" -> 50; else -> 85 }
                val result = RecruitmentDb.jsonMap(report(screenScore)["report"])
                val execution = RecruitmentDb.insert(db, "hr_ai_execution", mapOf("applicationRecordId" to app, "kind" to "screen", "state" to "succeeded", "attempts" to 1, "sourceRevision" to 1,
                    "idempotencyKey" to UUID.randomUUID().toString(), "availableAt" to ScreeningEvolutionRules.now().minusDays(3), "payload" to RecruitmentDb.encode(input + ("agentBinding" to mapOf("versions" to mapOf("screen" to originalVersion)))), "report" to RecruitmentDb.encode(result)), actor)
                RecruitmentDb.execute(db, "update hr_ai_execution set found_time=?,update_time=? where id=?", listOf(ScreeningEvolutionRules.now().minusDays(3), ScreeningEvolutionRules.now().minusDays(3), execution))
                RecruitmentDb.insert(db, "hr_agent_step_execution", mapOf("agentId" to agentId, "agentVersionId" to originalVersion, "kind" to "screen", "sourceType" to "application", "sourceId" to app,
                    "sourceRevision" to 1, "parentExecutionId" to execution, "attempt" to 1, "state" to "succeeded", "promptSnapshot" to AgentContracts.prompt("screen"), "input" to RecruitmentDb.encode(AgentContracts.prepareInput("screen", input)), "output" to RecruitmentDb.encode(report(screenScore))), actor)
                val appointment = RecruitmentDb.insert(db, "hr_appointment", mapOf("applicationRecordId" to app, "candidateId" to candidate, "roundNo" to 1, "mode" to "human", "startAt" to ScreeningEvolutionRules.now().minusDays(2),
                    "endAt" to ScreeningEvolutionRules.now().minusDays(2).plusMinutes(30), "expiresAt" to ScreeningEvolutionRules.now().minusDays(2), "state" to "completed"), actor)
                val evaluation = RecruitmentDb.insert(db, "hr_evaluation", mapOf("appointmentId" to appointment, "applicationRecordId" to app, "employeeId" to actor.id, "score" to if (role == "negative") 50 else 80,
                    "recommendation" to if (role == "negative") "reject" else "pass", "content" to "合成人工评价", "state" to "submitted", "submittedAt" to ScreeningEvolutionRules.now().minusDays(1)), actor)
                RecruitmentDb.insert(db, "hr_interview_result", mapOf("applicationRecordId" to app, "appointmentId" to appointment, "roundNo" to 1, "mode" to "human", "sourceType" to "evaluation", "sourceId" to evaluation,
                    "content" to "能够解释SQL索引和查询计划", "score" to if (role == "negative") 50 else 80, "conclusion" to if (role == "negative") "reject" else "pass", "submittedAt" to ScreeningEvolutionRules.now().minusDays(1)), actor)
                initialReports += execution to RecruitmentDb.encode(result)
            }
            (1..6).forEach { makeCandidate(it, "low") }
            (7..9).forEach { makeCandidate(it, "high") }
            (10..12).forEach { makeCandidate(it, "negative") }
            (13..15).forEach { makeCandidate(it, "outside") }
            val enabled = ScreeningEvolutionRules.defaults + ("enabled" to true)
            evolution.save(mapOf("id" to agentId, "expectedRevision" to 0, "config" to enabled), actor)
            val accepted = evolution.trigger(mapOf("id" to agentId, "expectedRevision" to 1, "requestKey" to "fixture-first"), actor)
            assertEquals(accepted["runId"], evolution.trigger(mapOf("id" to agentId, "expectedRevision" to 1, "requestKey" to "fixture-first"), actor)["runId"])
            val runId = JobRules.positiveId(accepted["runId"])
            val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(3)
            while (System.nanoTime() < deadline) {
                evolution.advance(runId, agentId)
                queue.runOnce()
                val state = RecruitmentDb.row(RecruitmentDb.db(), "hr_screening_evolution_run", runId, "state,error_message")
                if (state["state"] !in ScreeningEvolutionRules.activeStates) {
                    assertEquals("completed", state["state"], state["errorMessage"].toString()); break
                }
                Thread.sleep(20)
            }
            val complete = evolution.runDetail(agentId, runId, 1)
            assertEquals("completed", complete["state"], complete["errorMessage"].toString())
            assertEquals(50, complete["callsUsed"].toString().toInt())
            val current = agents.row(agentId)
            assertNotEquals(originalVersion.toString(), current["currentVersionId"].toString())
            assertTrue(current["prompt"].toString().contains(ScreeningEvolutionContract.START))
            val versionCount = agents.history(agentId).size
            evolution.advance(runId, agentId)
            assertEquals(versionCount, agents.history(agentId).size)
            for ((execution, original) in initialReports) assertEquals(RecruitmentDb.jsonMap(original), RecruitmentDb.jsonMap(RecruitmentDb.row(RecruitmentDb.db(), "hr_ai_execution", execution, "report::text as report")["report"]))
            val roles = RecruitmentDb.query("select candidate_id,count(*) as n from hr_screening_evolution_run_case where run_id=? group by candidate_id", listOf(runId))
            assertEquals(15, roles.size)
            assertTrue(roles.all { it["n"].toString() == "1" })
            // White-day requests stay queued, and a manual draft invalidates an in-flight proof.
            ScreeningEvolutionRules.clock = Clock.fixed(Instant.parse("2026-11-27T03:00:00Z"), ZoneOffset.UTC)
            val day = evolution.trigger(mapOf("id" to agentId, "expectedRevision" to 1, "requestKey" to "fixture-day"), actor)
            val dayId = JobRules.positiveId(day["runId"])
            val before = requests.get()
            evolution.advance(dayId, agentId)
            assertEquals("waiting_window", evolution.runDetail(agentId, dayId, 1)["state"])
            assertEquals(before, requests.get())
            RecruitmentDb.tx { db -> RecruitmentDb.update(db, "hr_agent", agentId, mapOf("revision" to current["revision"].toString().toInt() + 1), actor) }
            evolution.advance(dayId, agentId)
            assertEquals("conflict", evolution.runDetail(agentId, dayId, 1)["state"])
        } finally {
            ScreeningEvolutionRules.clock = oldClock
            server.stop(0)
            try { isolated.close() } finally { try { Solon.stopBlock() } finally { redis.shutdown(0, 5, TimeUnit.SECONDS) } }
        }
    }
}
