package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.logging.FailureLog
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.recruitment.RecruitmentRules
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import java.time.LocalDateTime
import java.util.UUID

@Component
class ScreeningEvolutionService(
    private val agents: AgentService,
    private val models: ModelService,
    private val calls: AgentCallService,
    private val queue: AgentQueueService,
    private val samples: ScreeningEvolutionSamples
) {
    private fun id(row: Map<String, Any?>) = JobRules.positiveId(row["id"])
    private fun lock(db: AnylineService<*>, agentId: Long) {
        RecruitmentDb.query(db, "select pg_advisory_xact_lock(hashtext(?))", listOf("hr:${RecruitmentDb.scope[0]}:screening-evolution:$agentId"))
    }
    private fun agent(agentId: Long, db: AnylineService<*> = RecruitmentDb.db()): Map<String, Any?> {
        val row = agents.row(agentId, db)
        if (row["kind"] != "screen") JobRules.fail("每周自进化适用于初筛智能体", 400)
        return row
    }
    private fun requireReady() {
        if (!ScreeningEvolutionState.ready()) JobRules.fail("请先完成初筛自进化兼容迁移", 503)
    }
    private fun config(db: AnylineService<*>, agentId: Long): Map<String, Any?>? = RecruitmentDb.query(db,
        "select * from hr_screening_evolution_config where tenant_id=? and application_id=? and agent_id=?", RecruitmentDb.scope + agentId).firstOrNull()
    private fun run(db: AnylineService<*>, runId: Long) = RecruitmentDb.row(db, "hr_screening_evolution_run", runId, "*")
    private fun settings(row: Map<String, Any?>) = RecruitmentDb.jsonMap(row["snapshot"])
    private fun frozen(db: AnylineService<*>, runId: Long) = RecruitmentDb.query(db,
        "select * from hr_screening_evolution_run_case where tenant_id=? and application_id=? and run_id=? order by id", RecruitmentDb.scope + runId)
    private fun probes(db: AnylineService<*>, runId: Long) = RecruitmentDb.query(db,
        "select * from hr_screening_evolution_probe where tenant_id=? and application_id=? and run_id=? order by id", RecruitmentDb.scope + runId)

    fun detail(agentId: Long): Map<String, Any?> {
        agent(agentId)
        val ready = ScreeningEvolutionState.ready()
        val value = if (ready) config(RecruitmentDb.db(), agentId) else null
        return mapOf("id" to agentId.toString(), "schemaReady" to ready, "deploymentEnabled" to ScreeningEvolutionState.enabled(),
            "config" to (value?.let { settings(it) } ?: ScreeningEvolutionRules.defaults), "revision" to (value?.get("revision") ?: 0),
            "nextDueAt" to value?.get("nextDueAt"), "timezone" to "Asia/Shanghai", "caseLimit" to 2000)
    }

    fun save(input: Map<String, Any?>, actor: RecruitmentDb.Actor): Map<String, Any?> {
        JobRules.rejectUnknown(input, setOf("id", "expectedRevision", "config"))
        requireReady()
        val agentId = JobRules.positiveId(input["id"])
        val data = ScreeningEvolutionRules.config(RecruitmentDb.jsonMap(input["config"]))
        RecruitmentDb.tx { db ->
            lock(db, agentId)
            val current = agent(agentId, db)
            if (data["enabled"] == true && (current["status"] != "published" || !ScreeningEvolutionState.enabled()))
                JobRules.fail("请先发布初筛智能体并启用服务端自进化开关", 409)
            val old = config(db, agentId)
            if ((old?.get("revision") ?: 0).toString() != input["expectedRevision"].toString()) JobRules.fail("复盘配置已修改，请刷新", 409)
            val now = ScreeningEvolutionRules.now()
            val due = if (old == null || settings(old)["enabled"] != true) ScreeningEvolutionRules.nextWindow(data, now)
                else ScreeningEvolutionRules.nextDue(data, now)
            val changes = mapOf("snapshot" to RecruitmentDb.encode(data), "nextDueAt" to due,
                "revision" to ((old?.get("revision")?.toString()?.toInt() ?: 0) + 1))
            if (old == null) RecruitmentDb.insert(db, "hr_screening_evolution_config", changes + ("agentId" to agentId), actor)
            else RecruitmentDb.update(db, "hr_screening_evolution_config", id(old), changes, actor)
            // A configuration revision invalidates every pending proof. Its successor recollects evidence.
            RecruitmentDb.updateWhere(db, "hr_screening_evolution_run", mapOf("state" to "conflict", "finishedAt" to now,
                "errorMessage" to "配置已更新，本批次证据和预算快照失效"),
                "agent_id=? and state in ('collecting','analysing','validating','publishing','waiting_window')", listOf(agentId), actor)
            RecruitmentDb.insert(db, "hr_audit", mapOf("entityType" to "screening_evolution", "entityId" to agentId,
                "operation" to "configure", "reason" to "每周初筛复盘配置", "metadata" to RecruitmentDb.encode(data)), actor)
        }
        return detail(agentId)
    }

    fun trigger(input: Map<String, Any?>, actor: RecruitmentDb.Actor, restore: Boolean = false): Map<String, Any?> {
        val allowed = setOf("id", "expectedRevision", "requestKey") + if (restore) setOf("targetVersionId", "reason") else emptySet()
        JobRules.rejectUnknown(input, allowed)
        requireReady()
        val agentId = JobRules.positiveId(input["id"])
        val key = RecruitmentRules.text(input, "requestKey", 100, true)
        return RecruitmentDb.tx { db ->
            lock(db, agentId)
            val current = agent(agentId, db)
            val cfg = config(db, agentId) ?: JobRules.fail("请先保存并启用复盘配置", 409)
            val same = RecruitmentDb.query(db, "select id,kind,restored_from_version_id from hr_screening_evolution_run where tenant_id=? and application_id=? and agent_id=? and request_key=?",
                RecruitmentDb.scope + listOf(agentId, "manual:$key")).firstOrNull()
            if (same != null) {
                if ((same["kind"] == "restore") != restore || restore && same["restoredFromVersionId"].toString() != input["targetVersionId"].toString())
                    JobRules.fail("请求标识已用于其它操作", 409)
                return@tx mapOf("runId" to same["id"], "state" to "accepted")
            }
            val revision = if (restore) current["revision"] else cfg["revision"]
            if (revision.toString() != input["expectedRevision"].toString()) JobRules.fail("配置或智能体已变化，请刷新", 409)
            val target = if (restore) {
                RecruitmentRules.text(input, "reason", 1000, true)
                RecruitmentDb.row(db, "hr_agent_version", JobRules.positiveId(input["targetVersionId"]), "id,agent_id,prompt")
                    .also { if (it["agentId"].toString() != agentId.toString()) JobRules.fail("恢复版本不属于此智能体", 400) }
            } else null
            val created = create(db, cfg, "manual:$key", actor, target, input["reason"]?.toString())
            mapOf("runId" to created.toString(), "state" to "accepted")
        }
    }

    fun list(agentId: Long, page: Int): Map<String, Any?> {
        agent(agentId); requireReady()
        val count = RecruitmentDb.query("select count(*) as n from hr_screening_evolution_run where tenant_id=? and application_id=? and agent_id=?", RecruitmentDb.scope + agentId).single()["n"]
        val rows = RecruitmentDb.query("select id,kind,state,phase,calls_used,error_message,found_time,finished_at,published_version_id from hr_screening_evolution_run where tenant_id=? and application_id=? and agent_id=? order by found_time desc,id desc limit 20 offset ?", RecruitmentDb.scope + listOf(agentId, (page - 1) * 20))
        return mapOf("datas" to rows, "total" to count, "page" to page, "pageSize" to 20)
    }

    fun runDetail(agentId: Long, runId: Long, page: Int): Map<String, Any?> {
        agent(agentId); requireReady()
        val db = RecruitmentDb.db()
        val row = run(db, runId)
        if (row["agentId"].toString() != agentId.toString()) JobRules.fail("复盘记录不属于此智能体", 404)
        val pool = RecruitmentDb.query(db, "select id,application_record_id,result_id,snapshot::text as snapshot from hr_screening_evolution_case where tenant_id=? and application_id=? and agent_id=? order by update_time desc,id desc limit 20 offset ?", RecruitmentDb.scope + listOf(agentId, (page - 1) * 20))
        val count = RecruitmentDb.query(db, "select count(*) as n from hr_screening_evolution_case where tenant_id=? and application_id=? and agent_id=?", RecruitmentDb.scope + agentId).single()["n"]
        return row.filterKeys { it !in setOf("snapshot", "executionToken", "leaseUntil") } + mapOf(
            "report" to RecruitmentDb.jsonMap(row["report"]), "result" to RecruitmentDb.jsonMap(row["result"]),
            "baselinePrompt" to settings(row)["baselinePrompt"],
            "cases" to frozen(db, runId).map { it + ("snapshot" to RecruitmentDb.jsonMap(it["snapshot"])) },
            "pool" to pool.map { it + ("snapshot" to RecruitmentDb.jsonMap(it["snapshot"])) }, "poolTotal" to count,
            "probes" to probes(db, runId).map { it.filterKeys { k -> k !in setOf("input", "prompt") } + ("output" to RecruitmentDb.jsonMap(it["output"])) })
    }

    private fun create(db: AnylineService<*>, cfg: Map<String, Any?>, key: String, actor: RecruitmentDb.Actor,
                       target: Map<String, Any?>? = null, reason: String? = null): Long {
        val current = agent(JobRules.positiveId(cfg["agentId"]), db)
        val data = settings(cfg)
        if (!ScreeningEvolutionState.enabled() || data["enabled"] != true || current["status"] != "published") JobRules.fail("复盘功能尚未启用", 409)
        if (current["revision"].toString() != current["publishedRevision"].toString()) JobRules.fail("初筛存在未发布的人工草稿，请先处理", 409)
        if (RecruitmentDb.query(db, "select id from hr_screening_evolution_run where tenant_id=? and application_id=? and agent_id=? and state in ('collecting','analysing','validating','publishing','waiting_window')", RecruitmentDb.scope + cfg["agentId"]).isNotEmpty())
            JobRules.fail("已有复盘执行中，请等待完成", 409)
        val pool = AgentModels.ids(current).map { models.internal(it, db) }
        if (pool.isEmpty() || pool.any { !models.ready(it) }) JobRules.fail("全部初筛绑定模型须先通过连接测试", 409)
        val now = ScreeningEvolutionRules.now()
        val full = cfg["historyAt"] == null || RecruitmentDb.instant(cfg["historyAt"]).plusDays(28) <= now
        val cursor = if (full || cfg["watermark"] == null) LocalDateTime.of(1970, 1, 1, 0, 0) else RecruitmentDb.instant(cfg["watermark"]).minusDays(7)
        val snapshot = mapOf("config" to data, "configRevision" to cfg["revision"], "agentRevision" to current["revision"],
            "versionId" to current["currentVersionId"], "baselinePrompt" to current["prompt"],
            "modelIds" to pool.map { it["id"].toString() }, "modelRevisions" to pool.associate { it["id"].toString() to it["revision"].toString() },
            "fullScan" to full, "reason" to reason)
        return RecruitmentDb.insert(db, "hr_screening_evolution_run", mapOf("agentId" to cfg["agentId"], "configId" to id(cfg),
            "requestKey" to key, "kind" to if (target == null) "evolve" else "restore", "state" to if (target == null) "collecting" else "validating",
            "phase" to if (target == null) "collecting" else "validating", "snapshot" to RecruitmentDb.encode(snapshot),
            "candidatePrompt" to target?.get("prompt"), "restoredFromVersionId" to target?.get("id"),
            "cursorAt" to cursor, "cutoffAt" to now, "availableAt" to ScreeningEvolutionRules.nextWindow(data, now)), actor)
    }

    fun runOnce() {
        if (!ScreeningEvolutionState.enabled()) return
        if (!ScreeningEvolutionState.ready()) { FailureLog.warn("screening.evolution.schema.missing", IllegalStateException("初筛自进化迁移尚未完成")); return }
        val now = ScreeningEvolutionRules.now()
        val due = RecruitmentDb.query("select * from hr_screening_evolution_config where tenant_id=? and application_id=? and snapshot->>'enabled'='true' and next_due_at<=? order by next_due_at limit 10", RecruitmentDb.scope + now)
        for (cfg in due) {
            try { RecruitmentDb.tx { db ->
                val agentId = JobRules.positiveId(cfg["agentId"]); lock(db, agentId)
                val current = config(db, agentId) ?: return@tx
                if (RecruitmentDb.instant(current["nextDueAt"]) > now) return@tx
                val active = RecruitmentDb.query(db, "select id from hr_screening_evolution_run where tenant_id=? and application_id=? and agent_id=? and state in ('collecting','analysing','validating','publishing','waiting_window')", RecruitmentDb.scope + agentId)
                if (active.isNotEmpty()) return@tx
                create(db, current, "weekly:${current["nextDueAt"]}", RecruitmentDb.system)
                RecruitmentDb.update(db, "hr_screening_evolution_config", id(current), mapOf("nextDueAt" to ScreeningEvolutionRules.nextDue(settings(current), now)), RecruitmentDb.system)
            } } catch (e: Exception) { FailureLog.warn("screening.evolution.schedule.failed", e, "agentId" to cfg["agentId"]) }
        }
        val runs = RecruitmentDb.query("select id,agent_id from hr_screening_evolution_run where tenant_id=? and application_id=? and state in ('collecting','analysing','validating','publishing','waiting_window') and available_at<=? order by available_at,id limit 10", RecruitmentDb.scope + now)
        for (entry in runs) {
            try { advance(JobRules.positiveId(entry["id"]), JobRules.positiveId(entry["agentId"])) }
            catch (e: Exception) {
                FailureLog.warn("screening.evolution.advance.failed", e, "runId" to entry["id"])
                val business = e as? com.zz.platform.sd.core.exception.ZZException
                if (business?.code in setOf(400, 409, 502, 503)) RecruitmentDb.tx { db ->
                    lock(db, JobRules.positiveId(entry["agentId"]))
                    val current = run(db, JobRules.positiveId(entry["id"]))
                    if (current["state"] in ScreeningEvolutionRules.activeStates + "waiting_window")
                        finish(db, current, if (business?.code == 409) "conflict" else "failed", business?.message ?: "复盘执行未完成")
                }
            }
        }
    }

    internal fun advance(runId: Long, agentId: Long) = RecruitmentDb.tx { db ->
        lock(db, agentId)
        val row = run(db, runId)
        if (row["state"] !in ScreeningEvolutionRules.activeStates + "waiting_window") return@tx
        val snapshot = settings(row)
        val cfg = config(db, agentId) ?: return@tx
        val data = settings(cfg)
        val current = agent(agentId, db)
        val revisionMatches = snapshot["configRevision"].toString() == cfg["revision"].toString() &&
            snapshot["agentRevision"].toString() == current["revision"].toString() && snapshot["versionId"].toString() == current["currentVersionId"].toString()
        if (data["enabled"] != true || current["status"] != "published" || !revisionMatches) {
            finish(db, row, "conflict", "配置、人工草稿或发布版本已变化"); return@tx
        }
        val now = ScreeningEvolutionRules.now()
        if (!ScreeningEvolutionRules.inWindow(data, now)) {
            RecruitmentDb.update(db, "hr_screening_evolution_run", runId, mapOf("state" to "waiting_window", "availableAt" to ScreeningEvolutionRules.nextWindow(data, now)), RecruitmentDb.system)
            return@tx
        }
        val phase = row["phase"].toString()
        RecruitmentDb.update(db, "hr_screening_evolution_run", runId, mapOf("state" to phase, "executionToken" to UUID.randomUUID().toString(), "leaseUntil" to now.plusSeconds(45)), RecruitmentDb.system)
        val pool = AgentModels.ids(current).map { models.internal(it, db) }
        val revisions = RecruitmentDb.jsonMap(snapshot["modelRevisions"])
        if (pool.map { it["id"].toString() } != snapshot["modelIds"] || pool.any { !models.ready(it) || revisions[it["id"].toString()].toString() != it["revision"].toString() }) {
            finish(db, row, "conflict", "验证期间模型池或模型修订已变化"); return@tx
        }
        when (phase) {
            "collecting" -> if (samples.collect(db, row)) prepare(db, run(db, runId), cfg, pool)
            "analysing" -> analyse(db, row, data, pool)
            "validating" -> validate(db, row, data, pool)
            "publishing" -> publish(db, row, cfg, pool)
        }
    }

    private fun prepare(db: AnylineService<*>, row: Map<String, Any?>, cfg: Map<String, Any?>, pool: List<Map<String, Any?>>) {
        val data = settings(cfg)
        val selected = samples.select(db, row, data)
        val snapshot = settings(row)
        RecruitmentDb.update(db, "hr_screening_evolution_config", id(cfg), mapOf("watermark" to RecruitmentDb.instant(row["cutoffAt"])) +
            if (snapshot["fullScan"] == true) mapOf("historyAt" to ScreeningEvolutionRules.now()) else emptyMap(), RecruitmentDb.system)
        if (prepareMonitor(db, row, pool)) return
        if (selected.isEmpty()) { finish(db, row, "insufficient", "案例已收集，等待同岗位支持案例及12名独立验证候选人"); return }
        for (item in selected) {
            val live = samples.read(db, JobRules.positiveId(RecruitmentDb.jsonMap(item["snapshot"])["resultId"])) ?: continue
            if (live["eligible"] != true) { finish(db, row, "conflict", "选择样本时正式反馈已变化"); return }
            RecruitmentDb.insert(db, "hr_screening_evolution_run_case", mapOf("runId" to id(row), "caseId" to id(item),
                "candidateId" to item["candidateId"], "role" to item["role"], "snapshot" to RecruitmentDb.encode(live), "fingerprint" to ScreeningEvolutionRules.fingerprint(live)), RecruitmentDb.system)
        }
        val training = frozen(db, id(row)).filter { it["role"] == "training" }
        for (item in training) RecruitmentDb.update(db, "hr_screening_evolution_case", JobRules.positiveId(item["caseId"]), mapOf("trainingUsed" to true), RecruitmentDb.system)
        val input = mapOf("minimumSupport" to ScreeningEvolutionRules.number(data, "minSupport"), "cases" to training.map { item ->
            val sample = RecruitmentDb.jsonMap(item["snapshot"])
            val resume = RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(sample["input"])["resume"])
            val name = RecruitmentDb.jsonMap(resume["baseInfo"])["name"]?.toString().orEmpty()
            ScreeningEvolutionContract.anonymize(sample + ("caseId" to item["caseId"].toString()), listOf(name))
        })
        addProbe(db, row, "analysis", pool.first(), "analysis", input, ScreeningEvolutionContract.prompt)
        phase(db, row, "analysing")
    }

    private fun prepareMonitor(db: AnylineService<*>, row: Map<String, Any?>, pool: List<Map<String, Any?>>): Boolean {
        val versionId = settings(row)["versionId"]
        val version = RecruitmentDb.row(db, "hr_agent_version", JobRules.positiveId(versionId), "id,prompt,evolution_run_id,restored_from_version_id")
        if (version["evolutionRunId"] == null || version["restoredFromVersionId"] != null) return false
        val original = run(db, JobRules.positiveId(version["evolutionRunId"]))
        if (original["kind"] != "evolve") return false
        val count = RecruitmentDb.query(db, """
            select count(distinct candidate_id) as n from hr_screening_evolution_case
            where tenant_id=? and application_id=? and agent_id=? and snapshot->>'agentVersionId'=?
              and snapshot->>'sourceType' in ('evaluation','team_evaluation')
        """, RecruitmentDb.scope + listOf(row["agentId"], versionId.toString())).single()["n"].toString().toInt()
        if (count < 10) return false
        val previous = RecruitmentDb.query(db, """
            select snapshot::text as snapshot,result::text as result from hr_screening_evolution_run
            where tenant_id=? and application_id=? and agent_id=? and kind='monitor' and finished_at is not null
              and snapshot->>'versionId'=? order by found_time desc,id desc limit 1
        """, RecruitmentDb.scope + listOf(row["agentId"], versionId.toString())).firstOrNull()
        if (previous != null && (RecruitmentDb.jsonMap(previous["result"])["regressionKeys"] as? List<*>)?.isEmpty() == true &&
            count < (RecruitmentDb.jsonMap(previous["snapshot"])["feedbackCount"]?.toString()?.toIntOrNull() ?: 0) + 10) return false
        val cases = frozen(db, id(original))
        if (cases.count { it["role"] != "training" } < 12 || cases.any { !samples.current(db, it) }) return false
        for (sample in cases) RecruitmentDb.insert(db, "hr_screening_evolution_run_case", mapOf("runId" to id(row),
            "caseId" to sample["caseId"], "candidateId" to sample["candidateId"], "role" to sample["role"],
            "snapshot" to sample["snapshot"], "fingerprint" to sample["fingerprint"]), RecruitmentDb.system)
        val snapshot = settings(row) + mapOf("baselinePrompt" to settings(original)["baselinePrompt"], "feedbackCount" to count,
            "monitoredRunId" to id(original).toString(), "restoreVersionId" to settings(original)["versionId"])
        val updated = row + mapOf("kind" to "monitor", "snapshot" to snapshot, "candidatePrompt" to version["prompt"])
        RecruitmentDb.update(db, "hr_screening_evolution_run", id(row), mapOf("kind" to "monitor", "snapshot" to RecruitmentDb.encode(snapshot),
            "candidatePrompt" to version["prompt"], "report" to RecruitmentDb.encode(mapOf("message" to "当前初筛版本已累计10名候选人的正式人工反馈，开始配对复核"))), RecruitmentDb.system)
        buildValidation(db, updated, pool)
        phase(db, row, "validating")
        return true
    }

    private fun addProbe(db: AnylineService<*>, row: Map<String, Any?>, key: String, model: Map<String, Any?>,
                         variant: String, input: Map<String, Any?>, prompt: String, caseId: Any? = null, repetition: Int = 0) {
        RecruitmentDb.insert(db, "hr_screening_evolution_probe", mapOf("runId" to id(row), "stepKey" to key,
            "modelId" to model["id"], "variant" to variant, "caseId" to caseId, "repetition" to repetition,
            "input" to RecruitmentDb.encode(input), "prompt" to prompt), RecruitmentDb.system)
    }

    private fun progress(db: AnylineService<*>, row: Map<String, Any?>, data: Map<String, Any?>, pool: List<Map<String, Any?>>): Boolean {
        val all = probes(db, id(row))
        val pending = all.firstOrNull { it["state"] != "succeeded" } ?: return true
        if (pending["state"] == "pending") {
            if (row["callsUsed"].toString().toInt() >= ScreeningEvolutionRules.number(data, "callBudget")) {
                finish(db, row, "budget_exhausted", "本批已达到模型请求预算，请核对预算配置后建立新批次"); return false
            }
            val model = pool.single { it["id"].toString() == pending["modelId"].toString() }
            val input = RecruitmentDb.jsonMap(pending["input"])
            val prompt = pending["prompt"].toString()
            val callId = calls.start(JobRules.positiveId(row["agentId"]), null, "screen", ScreeningEvolutionState.SOURCE, id(pending),
                settings(row)["agentRevision"].toString().toInt(), prompt = prompt, input = input, model = model,
                requestKey = "evolution:${id(row)}:${pending["stepKey"]}:${pending["attempt"]}", transactionDb = db)
            val deadline = ScreeningEvolutionRules.windowEnd(data, ScreeningEvolutionRules.now()).minusSeconds(5)
            if (deadline <= ScreeningEvolutionRules.now().plusSeconds(5)) return false
            queue.enqueue(callId, model, LlmRules.request(model, prompt, input), transactionDb = db, executeBefore = deadline)
            RecruitmentDb.update(db, "hr_screening_evolution_probe", id(pending), mapOf("state" to "queued", "callId" to callId), RecruitmentDb.system)
            RecruitmentDb.update(db, "hr_screening_evolution_run", id(row), mapOf("callsUsed" to row["callsUsed"].toString().toInt() + 1), RecruitmentDb.system)
            return false
        }
        val call = RecruitmentDb.row(db, "hr_agent_step_execution", JobRules.positiveId(pending["callId"]), "id,state,output::text as output,error_message")
        if (call["state"] in setOf("queued", "running")) return false
        if (call["state"] !in setOf("result_ready", "succeeded")) {
            val state = if (call["state"] in setOf("unknown", "timeout", "cancelled")) "needs_review" else "failed"
            finish(db, row, state, call["errorMessage"]?.toString() ?: "模型请求未完成，请从调用记录核对结果")
            return false
        }
        val output = RecruitmentDb.jsonMap(call["output"])
        val checked = if (pending["variant"] == "analysis") ScreeningEvolutionContract.validate(output, RecruitmentDb.jsonMap(pending["input"]), ScreeningEvolutionRules.number(data, "minSupport"))
            else AgentContracts.validateFresh("screen", output, RecruitmentDb.jsonMap(pending["input"]))
        calls.finish(JobRules.positiveId(pending["callId"]), "succeeded", output = checked, transactionDb = db)
        RecruitmentDb.update(db, "hr_screening_evolution_probe", id(pending), mapOf("state" to "succeeded", "output" to RecruitmentDb.encode(checked)), RecruitmentDb.system)
        return all.count { it["state"] != "succeeded" } == 1
    }

    private fun analyse(db: AnylineService<*>, row: Map<String, Any?>, data: Map<String, Any?>, pool: List<Map<String, Any?>>) {
        if (!progress(db, row, data, pool)) return
        val probe = probes(db, id(row)).single { it["variant"] == "analysis" }
        val report = RecruitmentDb.jsonMap(probe["output"])
        RecruitmentDb.update(db, "hr_screening_evolution_run", id(row), mapOf("report" to RecruitmentDb.encode(report)), RecruitmentDb.system)
        if ((report["rules"] as? List<*>)?.isEmpty() != false) { finish(db, row, "report_only", "复盘完成，可复用的评分修订证据不足"); return }
        if (frozen(db, id(row)).count { it["role"] != "training" } < 12) {
            finish(db, row, "insufficient", "原因分析已完成，自动调整等待12名独立验证候选人"); return
        }
        val candidate = ScreeningEvolutionContract.candidate(settings(row)["baselinePrompt"].toString(), report)
        RecruitmentDb.update(db, "hr_screening_evolution_run", id(row), mapOf("candidatePrompt" to candidate), RecruitmentDb.system)
        buildValidation(db, row + ("candidatePrompt" to candidate), pool)
        phase(db, row, "validating")
    }

    private fun buildValidation(db: AnylineService<*>, row: Map<String, Any?>, pool: List<Map<String, Any?>>) {
        for (model in pool) {
            if (row["kind"] != "restore") for (sample in frozen(db, id(row)).filter { it["role"] != "training" }) {
                val input = AgentContracts.prepareInput("screen", RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(sample["snapshot"])["input"]))
                for (variant in listOf("before", "after")) for (repeat in 1..2) {
                    val prompt = if (variant == "before") settings(row)["baselinePrompt"].toString() else row["candidatePrompt"].toString()
                    addProbe(db, row, "${model["id"]}:${sample["caseId"]}:$variant:$repeat", model, variant, input,
                        AgentContracts.instructions("screen", prompt), sample["caseId"], repeat)
                }
            }
            addProbe(db, row, "${model["id"]}:synthetic", model, "synthetic", AgentContracts.prepareInput("screen", AgentContracts.sample("screen")),
                AgentContracts.instructions("screen", row["candidatePrompt"].toString()))
            if (row["kind"] == "monitor") addProbe(db, row, "${model["id"]}:synthetic_before", model, "synthetic_before",
                AgentContracts.prepareInput("screen", AgentContracts.sample("screen")), AgentContracts.instructions("screen", settings(row)["baselinePrompt"].toString()))
        }
    }

    private fun validate(db: AnylineService<*>, row: Map<String, Any?>, data: Map<String, Any?>, pool: List<Map<String, Any?>>) {
        if (probes(db, id(row)).isEmpty()) buildValidation(db, row, pool)
        val required = probes(db, id(row)).count { it["state"] != "succeeded" }
        if (required + row["callsUsed"].toString().toInt() > ScreeningEvolutionRules.number(data, "callBudget")) {
            finish(db, row, "budget_exhausted", "完整回测预计还需${required}次请求，超过本批剩余预算"); return
        }
        if (!progress(db, row, data, pool)) return
        val all = probes(db, id(row))
        val outcomes = if (row["kind"] == "restore") listOf(mapOf("valid" to true, "kind" to "restore")) else pool.map { model ->
            val selected = all.filter { it["modelId"].toString() == model["id"].toString() }
            val pairs = frozen(db, id(row)).filter { it["role"] != "training" }.map { sample ->
                fun reports(variant: String) = selected.filter { it["caseId"].toString() == sample["caseId"].toString() && it["variant"] == variant }
                    .sortedBy { it["repetition"].toString().toInt() }.map { RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(it["output"])["report"]) }
                mapOf("caseId" to sample["caseId"], "role" to sample["role"], "before" to reports("before"), "after" to reports("after"))
            }
            ScreeningEvolutionRules.metrics(pairs, data) + ("modelId" to model["id"])
        }
        val valid = outcomes.all { it["valid"] == true }
        val regression = outcomes.flatMap { model ->
            RecruitmentDb.jsonList(RecruitmentDb.encode(model["details"])).filter { it["role"] != "low" && it["valid"] != true }
                .map { "${model["modelId"]}:${it["caseId"]}:${it["role"]}" }
        }.sorted()
        RecruitmentDb.update(db, "hr_screening_evolution_run", id(row), mapOf("result" to RecruitmentDb.encode(mapOf("valid" to valid, "models" to outcomes, "regressionKeys" to regression))), RecruitmentDb.system)
        if (row["kind"] == "monitor") {
            finishMonitor(db, row, data, outcomes, regression)
            return
        }
        if (!valid) { finish(db, row, "validation_failed", "候选修订未通过全部模型的配对回测"); return }
        if (data["autoPublish"] != true && row["kind"] != "restore") { finish(db, row, "report_only", "回测通过，自动发布已关闭"); return }
        phase(db, row, "publishing")
    }

    private fun finishMonitor(db: AnylineService<*>, row: Map<String, Any?>, data: Map<String, Any?>,
                              outcomes: List<Map<String, Any?>>, regression: List<String>) {
        val threshold = ScreeningEvolutionRules.number(data, "screenThreshold").toDouble()
        val baselineValid = outcomes.all { model ->
            val details = RecruitmentDb.jsonList(RecruitmentDb.encode(model["details"]))
            details.filter { it["role"] == "high" }.all { it["before"].toString().toDouble() >= threshold } &&
                details.filter { it["role"] == "negative" }.all { it["before"].toString().toDouble() < threshold } &&
                probes(db, id(row)).filter { it["modelId"].toString() == model["modelId"].toString() && it["variant"] == "before" }
                    .filter { probe -> frozen(db, id(row)).any { it["caseId"].toString() == probe["caseId"].toString() && it["role"] == "negative" } }
                    .all { RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(it["output"])["report"])["recommendation"] != "recommend_pass" }
        }
        val snapshot = settings(row)
        val earlier = RecruitmentDb.query(db, """
            select snapshot::text as snapshot,result::text as result from hr_screening_evolution_run
            where tenant_id=? and application_id=? and agent_id=? and kind='monitor' and id<>?
              and snapshot->>'versionId'=? and finished_at is not null order by found_time desc,id desc limit 1
        """, RecruitmentDb.scope + listOf(row["agentId"], id(row), snapshot["versionId"].toString())).firstOrNull()
        val sameModels = earlier != null && RecruitmentDb.jsonMap(earlier["snapshot"])["modelRevisions"] == snapshot["modelRevisions"]
        val repeated = sameModels && RecruitmentDb.jsonMap(earlier?.get("result"))["regressionKeys"] == regression
        finish(db, row, "monitored", if (regression.isEmpty()) "当前版本复核完成，回测明细已保存" else "发现对照组退化，已保存复核证据")
        if (regression.isNotEmpty() && baselineValid && repeated && data["autoPublish"] == true) {
            val cfg = config(db, JobRules.positiveId(row["agentId"])) ?: return
            val target = RecruitmentDb.row(db, "hr_agent_version", JobRules.positiveId(snapshot["restoreVersionId"]), "id,agent_id,prompt")
            create(db, cfg, "auto-restore:${snapshot["versionId"]}", RecruitmentDb.system, target, "两次独立复核出现同一对照组退化，恢复已验证基线")
        }
    }

    private fun publish(db: AnylineService<*>, row: Map<String, Any?>, cfg: Map<String, Any?>, pool: List<Map<String, Any?>>) {
        if (!ScreeningEvolutionRules.inWindow(settings(cfg), ScreeningEvolutionRules.now())) return
        if (RecruitmentDb.jsonMap(row["result"])["valid"] != true) JobRules.fail("本批次缺少完整回测证明", 409)
        val cases = frozen(db, id(row))
        if (cases.any { !samples.current(db, it) }) { finish(db, row, "conflict", "发布前案例来源或正式面试反馈已变化"); return }
        val snapshot = settings(row)
        val current = agents.row(JobRules.positiveId(row["agentId"]), db, true)
        if (current["revision"].toString() != snapshot["agentRevision"].toString() || current["currentVersionId"].toString() != snapshot["versionId"].toString() || current["status"] != "published")
            JobRules.fail("人工草稿或发布版本已变化", 409)
        val locked = pool.map { models.internal(JobRules.positiveId(it["id"]), db, true) }
        if (locked.any { m -> m["revision"].toString() != RecruitmentDb.jsonMap(snapshot["modelRevisions"])[m["id"].toString()].toString() || !models.ready(m) })
            JobRules.fail("回测后模型已变化", 409)
        val versionId = agents.publishVerified(db, current, locked, row["candidatePrompt"].toString(), RecruitmentDb.system,
            evolutionRunId = id(row), restoredFromVersionId = row["restoredFromVersionId"]?.let { JobRules.positiveId(it) })
        RecruitmentDb.update(db, "hr_screening_evolution_run", id(row), mapOf("publishedVersionId" to versionId), RecruitmentDb.system)
        finish(db, row, "completed", "已发布初筛新版本")
    }

    private fun phase(db: AnylineService<*>, row: Map<String, Any?>, value: String) {
        RecruitmentDb.update(db, "hr_screening_evolution_run", id(row), mapOf("phase" to value, "state" to value, "availableAt" to ScreeningEvolutionRules.now()), RecruitmentDb.system)
    }
    private fun finish(db: AnylineService<*>, row: Map<String, Any?>, state: String, message: String) {
        RecruitmentDb.update(db, "hr_screening_evolution_run", id(row), mapOf("state" to state, "errorMessage" to message.take(1000),
            "finishedAt" to ScreeningEvolutionRules.now(), "leaseUntil" to null, "executionToken" to null), RecruitmentDb.system)
    }
}
