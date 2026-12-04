package com.zz.platform.sd.hr.digest

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import java.time.*

@Component
class AiDigestService(private val wecom: PlatformWecom, private val agents: AgentService, private val router: AgentModelRouter, private val calls: AgentCallService, private val queue: AgentQueueService) {
    companion object {
        fun enabled() = Solon.cfg().getBool("hr.ai-digest.enabled", false)
        fun sourceCurrent(db: AnylineService<*>, call: Map<String, Any?>): Boolean {
            val row = RecruitmentDb.query(db, "select state,call_refs::text as call_refs from hr_ai_digest where tenant_id=? and application_id=? and id=?", RecruitmentDb.scope + JobRules.positiveId(call["sourceId"])).firstOrNull() ?: return false
            return enabled() && row["state"] == "generating" && RecruitmentDb.jsonMap(row["callRefs"])["callId"].toString() == call["id"].toString()
        }
    }
    internal fun row(id: Long, db: AnylineService<*> = RecruitmentDb.db(), lock: Boolean = false) = RecruitmentDb.row(db, "hr_ai_digest", id, "*", lock)
    private fun configuration(row: Map<String, Any?>): Map<String, Any?> = mapOf("categories" to RecruitmentDb.jsonList(row["categories"]), "recipientIds" to RecruitmentDb.json.readValue(row["recipientIds"].toString(), List::class.java))
    fun settings(): Map<String, Any?> {
        val saved = RecruitmentDb.query("select * from hr_ai_digest_settings where tenant_id=? and application_id=?", RecruitmentDb.scope).singleOrNull()
        val defaultPeople = if (saved == null) RecruitmentDb.query(getSysDb(), "select distinct u.id from zz_user u join zz_tenant_application_user m on m.user_id=u.id where u.name=? and u.status=1 and m.tenant_id=? and m.application_id=?", listOf("刘辉") + RecruitmentDb.scope) else emptyList()
        val config = saved?.let { configuration(it) } ?: mapOf("categories" to AiDigestRules.defaults, "recipientIds" to if (defaultPeople.size == 1) listOf(defaultPeople.single()["id"].toString()) else emptyList<String>())
        val pending = RecruitmentDb.query("select id from hr_ai_digest where tenant_id=? and application_id=? and trigger_kind='manual' and config_snapshot->>'manualReview'='true' and state in ('queued','collecting','generating','ready') order by found_time desc,id desc limit 1", RecruitmentDb.scope).firstOrNull()
        return config + mapOf("pendingDigestId" to pending?.get("id"), "revision" to (saved?.get("revision") ?: 0), "recipients" to selectedPeople(config["recipientIds"] as List<*>), "enabled" to enabled(), "agentReady" to agents.ready("ai_digest"), "wecomEnabled" to WecomEnvironment.enabled())
    }
    private fun selectedPeople(ids: List<*>): List<Map<String, Any?>> {
        if (ids.isEmpty()) return emptyList()
        return RecruitmentDb.query(getSysDb(), "select distinct u.id as value,u.name as label from zz_user u join zz_tenant_application_user m on m.user_id=u.id where u.status=1 and m.tenant_id=? and m.application_id=? and u.id in (${ids.joinToString { "?" }})", RecruitmentDb.scope + ids.map { JobRules.positiveId(it) })
    }
    fun recipients(input: Map<String, Any?>): List<Map<String, Any?>> {
        JobRules.rejectUnknown(input, setOf("keyword", "page"))
        val keyword = RecruitmentRules.text(input, "keyword", 100)
        val page = JobRules.integer(input["page"] ?: 1, "页码", 1, 10000)
        return RecruitmentDb.query(getSysDb(), "select distinct u.id as value,u.name as label from zz_user u join zz_tenant_application_user m on m.user_id=u.id where u.status=1 and u.id>0 and m.tenant_id=? and m.application_id=? and u.name ilike ? order by u.name,u.id limit 50 offset ${(page - 1) * 50}", RecruitmentDb.scope + "%$keyword%")
    }
    private fun identities(config: Map<String, Any?>): List<Map<String, Any?>> {
        val ids = config["recipientIds"] as List<*>
        val people = selectedPeople(ids)
        if (people.size != ids.size) JobRules.fail("接收人已失效或不属于当前应用", 400)
        val app = wecom.application()
        return people.map { mapOf("employeeId" to it["value"].toString(), "name" to it["label"], "member" to wecom.member(app, JobRules.positiveId(it["value"])), "connectionId" to app.connectionId.toString(), "appId" to app.appId.toString()) }
    }
    fun save(input: Map<String, Any?>, actor: RecruitmentDb.Actor): Map<String, Any?> {
        JobRules.rejectUnknown(input, setOf("categories", "recipientIds", "expectedRevision"))
        val config = AiDigestRules.config(input)
        val recipients = config["recipientIds"] as List<*>
        if (selectedPeople(recipients).size != recipients.size) JobRules.fail("接收人已失效或不属于当前应用", 400)
        RecruitmentDb.tx { db ->
            RecruitmentDb.query(db, "select pg_advisory_xact_lock(hashtext(?))", listOf("ai-digest-settings:${RecruitmentDb.scope[0]}"))
            val old = RecruitmentDb.query(db, "select * from hr_ai_digest_settings where tenant_id=? and application_id=? for update", RecruitmentDb.scope).singleOrNull()
            val revision = old?.get("revision")?.toString()?.toInt() ?: 0
            if (input["expectedRevision"].toString() != revision.toString()) JobRules.fail("设置已更新，请重新打开设置", 409)
            val data = mapOf("categories" to RecruitmentDb.encode(config["categories"]), "recipientIds" to RecruitmentDb.encode(config["recipientIds"]), "revision" to revision + 1)
            val id = if (old == null) RecruitmentDb.insert(db, "hr_ai_digest_settings", data, actor) else JobRules.positiveId(old["id"]).also { RecruitmentDb.update(db, "hr_ai_digest_settings", it, data, actor) }
            RecruitmentDb.insert(db, "hr_audit", mapOf("entityType" to "ai_digest_settings", "entityId" to id, "operation" to "save", "metadata" to RecruitmentDb.encode(mapOf("before" to old?.let { configuration(it) }, "after" to config))), actor)
        }
        return settings()
    }
    fun collect(input: Map<String, Any?>, actor: RecruitmentDb.Actor): Map<String, Any?> {
        JobRules.rejectUnknown(input, setOf("categories", "recipientIds", "requestKey"))
        val config = AiDigestRules.config(input, requireRecipients = false)
        val key = RecruitmentRules.text(input, "requestKey", 100, true)
        return RecruitmentDb.tx { db ->
            RecruitmentDb.query(db, "select pg_advisory_xact_lock(hashtext(?))", listOf("ai-digest-manual:${actor.id}:$key"))
            val old = RecruitmentDb.query(db, "select id,state,input_hash from hr_ai_digest where tenant_id=? and application_id=? and requested_by=? and request_key=? and trigger_kind='manual'", RecruitmentDb.scope + listOf(actor.id, key)).singleOrNull()
            if (old != null) {
                if (old["inputHash"] != AiDigestRules.hash(config)) JobRules.fail("本次请求内容已变化，请重新发起", 409)
                return@tx old.filterKeys { it != "inputHash" }
            }
            if (!enabled()) JobRules.fail("AI前沿快递尚未启用", 503)
            if (!agents.ready("ai_digest")) JobRules.fail("请先配置并发布AI前沿快递智能体", 503)
            create(db, config + ("manualReview" to true), actor, "manual", key, LocalDateTime.now(ZoneOffset.UTC))
        }
    }
    fun send(input: Map<String, Any?>, actor: RecruitmentDb.Actor): Map<String, Any?> {
        JobRules.rejectUnknown(input, setOf("id", "recipientIds"))
        if (!enabled()) JobRules.fail("AI前沿快递尚未启用", 503)
        WecomEnvironment.requireEnabled()
        return RecruitmentDb.tx { db ->
            val record = row(JobRules.positiveId(input["id"]), db, true)
            if (record["triggerKind"] != "manual") JobRules.fail("仅手动采集的快递可以在此发送", 409)
            val snapshot = RecruitmentDb.jsonMap(record["configSnapshot"])
            val config = AiDigestRules.config(mapOf("categories" to snapshot["categories"], "recipientIds" to input["recipientIds"]))
            if (record["state"] == "published") {
                val recipients = RecruitmentDb.query(db, "select employee_id from hr_ai_digest_recipient where tenant_id=? and application_id=? and digest_id=? order by id", RecruitmentDb.scope + JobRules.positiveId(record["id"])).map { it["employeeId"].toString() }
                if ((config["recipientIds"] as List<*>).toSet() != recipients.toSet()) JobRules.fail("该快递已发送，接收人不能修改", 409)
                return@tx mapOf("id" to record["id"], "state" to "published")
            }
            if (record["state"] != "ready") JobRules.fail("请先完成采集和总结，再发送", 409)
            val items = RecruitmentDb.query(db, "select content_snapshot::text as content_snapshot from hr_ai_digest_item where tenant_id=? and application_id=? and digest_id=? order by position", RecruitmentDb.scope + JobRules.positiveId(record["id"])).map { RecruitmentDb.jsonMap(it["contentSnapshot"]) }
            if (items.isEmpty()) JobRules.fail("本期快递没有可发送的内容，请重新采集", 409)
            val identity = identities(config)
            dispatch(db, record, identity, items)
            RecruitmentDb.update(db, "hr_ai_digest", JobRules.positiveId(record["id"]), mapOf("state" to "published", "stage" to "published", "publishedAt" to RecruitmentDb.now()), actor)
            mapOf("id" to record["id"], "state" to "published")
        }
    }
    fun progress(id: Long, actor: RecruitmentDb.Actor): Map<String, Any?> {
        HrAccess.requireEmployee(actor)
        val record = row(id)
        val items = RecruitmentDb.query("select content_snapshot::text as content_snapshot from hr_ai_digest_item where tenant_id=? and application_id=? and digest_id=? order by position", RecruitmentDb.scope + id).map { RecruitmentDb.jsonMap(it["contentSnapshot"]) }
        val counts = RecruitmentDb.query("select source_id,count(*)::int as candidate_count from hr_ai_digest_candidate where tenant_id=? and application_id=? and published_at>=? and published_at<=? group by source_id", RecruitmentDb.scope + listOf(RecruitmentDb.instant(record["windowStart"]), RecruitmentDb.instant(record["windowEnd"]))).associate { it["sourceId"].toString() to it["candidateCount"] }
        val sources = RecruitmentDb.query("select code,id,state,error_message,last_success_at,lease_until from hr_ai_digest_source where tenant_id=? and application_id=? and enabled=true order by code", RecruitmentDb.scope).map { source ->
            source.filterKeys { it !in setOf("id", "leaseUntil") } + mapOf("candidateCount" to (counts[source["id"].toString()] ?: 0), "state" to if (source["leaseUntil"] != null && RecruitmentDb.instant(source["leaseUntil"]) > RecruitmentDb.now()) "collecting" else source["state"])
        }
        return record.filterKeys { it in setOf("id", "title", "state", "itemCount", "targetCount", "errorMessage", "degradation", "generatedAt") } + mapOf("items" to items, "sources" to sources, "categories" to RecruitmentDb.jsonMap(record["configSnapshot"])["categories"])
    }
    private fun create(db: AnylineService<*>, config: Map<String, Any?>, actor: RecruitmentDb.Actor, kind: String, key: String?, cutoff: LocalDateTime): Map<String, Any?> {
        val date = cutoff.atOffset(ZoneOffset.UTC).atZoneSameInstant(AiDigestRules.zone).toLocalDate()
        val quantity = (config["categories"] as List<*>).sumOf { RecruitmentDb.jsonMap(it)["count"].toString().toInt() }
        val recipientIds = config["recipientIds"] as List<*>
        val names = selectedPeople(recipientIds).associate { it["value"].toString() to it["label"] }
        val snapshot = config + ("recipientSnapshot" to recipientIds.map { mapOf("value" to it.toString(), "label" to names[it.toString()]) })
        val id = RecruitmentDb.insert(db, "hr_ai_digest", mapOf("businessDate" to java.sql.Date.valueOf(date), "triggerKind" to kind, "requestedBy" to actor.id, "requestKey" to key, "configSnapshot" to RecruitmentDb.encode(snapshot), "inputHash" to AiDigestRules.hash(config.filterKeys { it !in setOf("identities", "manualReview") }), "windowStart" to cutoff.minusHours(72), "windowEnd" to cutoff, "availableAt" to RecruitmentDb.now(), "title" to "AI前沿快递 · $date", "targetCount" to quantity), actor)
        return mapOf("id" to id.toString(), "state" to "queued")
    }
    fun schedule(now: LocalDateTime = RecruitmentDb.now()) {
        val local = now.atOffset(ZoneOffset.UTC).atZoneSameInstant(AiDigestRules.zone)
        if (local.toLocalTime() < LocalTime.of(8, 30)) return
        RecruitmentDb.tx { db ->
            RecruitmentDb.query(db, "select pg_advisory_xact_lock(hashtext(?))", listOf("ai-digest-daily:${RecruitmentDb.scope[0]}:${local.toLocalDate()}"))
            if (RecruitmentDb.query(db, "select id from hr_ai_digest where tenant_id=? and application_id=? and business_date=? and trigger_kind='daily'", RecruitmentDb.scope + java.sql.Date.valueOf(local.toLocalDate())).isNotEmpty()) return@tx
            val saved = RecruitmentDb.query(db, "select * from hr_ai_digest_settings where tenant_id=? and application_id=?", RecruitmentDb.scope).singleOrNull() ?: return@tx
            val config = configuration(saved)
            val identity = runCatching { identities(config) }
            val result = create(db, config + mapOf("revision" to saved["revision"], "identities" to identity.getOrDefault(emptyList())), RecruitmentDb.system, "daily", null, AiDigestRules.localTime(local.toLocalDate(), 8).plusMinutes(30))
            if (identity.isFailure) RecruitmentDb.update(db, "hr_ai_digest", JobRules.positiveId(result["id"]), mapOf("state" to "blocked", "errorMessage" to "自动接收人关联已失效，请检查设置并重新发送"), RecruitmentDb.system)
            if (local.hour >= 12) RecruitmentDb.update(db, "hr_ai_digest", JobRules.positiveId(result["id"]), mapOf("state" to "expired", "errorMessage" to "已错过当天12点补发窗口"), RecruitmentDb.system)
        }
    }
    fun detail(id: Long, actor: RecruitmentDb.Actor): Map<String, Any?> {
        if (!HrAccess.member(actor)) JobRules.fail("员工账号或应用关联已失效", 403)
        val record = row(id)
        val manager = HrAccess.hasButton(actor, "aiDigestList", "detail")
        if (!manager && (record["state"] != "published" || RecruitmentDb.query("select id from hr_ai_digest_recipient where tenant_id=? and application_id=? and digest_id=? and employee_id=?", RecruitmentDb.scope + listOf(id, actor.id)).isEmpty())) JobRules.fail("无权查看该快递", 403)
        val items = RecruitmentDb.query("select content_snapshot::text as content_snapshot from hr_ai_digest_item where tenant_id=? and application_id=? and digest_id=? order by position", RecruitmentDb.scope + id).map { RecruitmentDb.jsonMap(it["contentSnapshot"]) }
        val safe = record.filterKeys { it in setOf("id", "title", "businessDate", "state", "observation", "publishedAt", "generatedAt", "itemCount", "targetCount", "degradation", "errorMessage", "triggerKind", "foundTime") } + ("items" to items)
        if (!manager) return safe
        val snapshot = RecruitmentDb.jsonMap(record["configSnapshot"])
        val identities = (snapshot["identities"] as? List<*>).orEmpty().map { RecruitmentDb.jsonMap(it) }.associate { it["employeeId"].toString() to it["name"] }
        val recipients = (snapshot["recipientSnapshot"] as? List<*>) ?: (snapshot["recipientIds"] as? List<*>).orEmpty().map { mapOf("value" to it.toString(), "label" to identities[it.toString()]) }
        val settingsSnapshot = mapOf("categories" to (snapshot["categories"] as? List<*>).orEmpty(), "recipients" to recipients, "capturedAtCollection" to snapshot.containsKey("recipientSnapshot"))
        val deliveries = RecruitmentDb.query("select r.recipient_name,n.state,n.error_message,n.accepted_at from hr_ai_digest_recipient r left join hr_notification_task n on n.id=r.notification_task_id and n.tenant_id=r.tenant_id and n.application_id=r.application_id where r.tenant_id=? and r.application_id=? and r.digest_id=? order by r.id", RecruitmentDb.scope + id)
        return safe + mapOf("settingsSnapshot" to settingsSnapshot, "windowStart" to record["windowStart"], "windowEnd" to record["windowEnd"], "calls" to calls.source("ai_digest", id).asReversed(), "deliveries" to deliveries)
    }
    fun validateNotice(task: Map<String, Any?>): NotificationDelivery.Result? {
        if (!enabled()) return NotificationDelivery.Result("blocked", "DIGEST_PAUSED", "AI前沿快递已暂停")
        val payload = RecruitmentDb.jsonMap(task["payload"])
        val id = JobRules.positiveId(payload["digestId"])
        val record = row(id)
        if (record["state"] != "published") return NotificationDelivery.Result("cancelled", "DIGEST_UNPUBLISHED", "快递尚未发布")
        if (record["triggerKind"] == "daily" && RecruitmentDb.now() >= AiDigestRules.localTime(LocalDate.parse(record["businessDate"].toString()), 12)) return NotificationDelivery.Result("cancelled", "DIGEST_EXPIRED", "已超过当天补发窗口")
        val employee = JobRules.positiveId(task["recipientId"])
        val app = wecom.application()
        val person = RecruitmentDb.query("select id from hr_ai_digest_recipient where tenant_id=? and application_id=? and digest_id=? and employee_id=? and notification_task_id=?", RecruitmentDb.scope + listOf(id, employee, JobRules.positiveId(task["id"]))).singleOrNull()
        if (person == null || !HrAccess.member(RecruitmentDb.Actor(employee, "", "employee")) || payload["member"] != wecom.member(app, employee) || payload["connectionId"].toString() != app.connectionId.toString() || payload["appId"].toString() != app.appId.toString()) return NotificationDelivery.Result("blocked", "DIGEST_RECIPIENT_CHANGED", "快递接收人或企微关联已变化")
        return null
    }
    internal fun advance(record: Map<String, Any?>) {
        val id = JobRules.positiveId(record["id"])
        val token = record["leaseToken"].toString()
        val config = RecruitmentDb.jsonMap(record["configSnapshot"])
        val refs = RecruitmentDb.jsonMap(record["callRefs"]).toMutableMap()
        if (refs["candidateIds"] == null) {
            val version = agents.current("ai_digest") ?: JobRules.fail("请先发布AI前沿快递智能体", 503)
            val automatic = record["triggerKind"] == "daily"
            val candidates = RecruitmentDb.query("select c.id from hr_ai_digest_candidate c where c.tenant_id=? and c.application_id=? and c.published_at>=? and c.published_at<=?" + (if (automatic) " and not exists(select 1 from hr_ai_digest_item i join hr_ai_digest d on d.id=i.digest_id and d.tenant_id=i.tenant_id and d.application_id=i.application_id where i.tenant_id=c.tenant_id and i.application_id=c.application_id and i.candidate_id=c.id and d.trigger_kind='daily' and d.state='published')" else "") + " order by c.published_at desc,c.id desc limit 200", RecruitmentDb.scope + listOf(RecruitmentDb.instant(record["windowStart"]), RecruitmentDb.instant(record["windowEnd"])))
            refs.putAll(mapOf("candidateIds" to candidates.map { it["id"].toString() }, "offset" to 0, "versionId" to version["id"], "items" to emptyList<Any>()))
        }
        val previous = refs["callId"]?.let { JobRules.positiveId(it) }
        if (previous != null) {
            val call = RecruitmentDb.row(RecruitmentDb.db(), "hr_agent_step_execution", previous, "state,input::text as input,output::text as output,error_message")
            if (call["state"] in setOf("queued", "running")) { saveProgress(id, token, refs); return }
            if (call["state"] != "result_ready") JobRules.fail("资讯模型执行未完成，请从设置重新发起", 502)
            val input = RecruitmentDb.jsonMap(call["input"])
            val checked = AiDigestContract.validate(RecruitmentDb.jsonMap(call["output"]), input, skipInvalidItems = true)
            refs["items"] = (refs["items"] as? List<*>).orEmpty() + (checked["items"] as List<*>)
            refs["rejectedItems"] = (refs["rejectedItems"] as? List<*>).orEmpty() + (checked["rejectedItems"] as List<*>)
            refs["offset"] = refs["nextOffset"]
            refs.remove("callId")
        }
        val ids = (refs["candidateIds"] as List<*>).map { JobRules.positiveId(it) }
        val offset = refs["offset"].toString().toInt()
        if (offset >= ids.size) { publish(record, refs, previous); return }
        val batch = ids.drop(offset).take(5)
        val candidates = RecruitmentDb.query("select id,title,source_name,published_at,content from hr_ai_digest_candidate where tenant_id=? and application_id=? and id in (${batch.joinToString { "?" }}) order by published_at desc,id desc", RecruitmentDb.scope + batch)
            .map { it + ("content" to it["content"].toString().take(4000)) }
        val version = RecruitmentDb.row(RecruitmentDb.db(), "hr_agent_version", JobRules.positiveId(refs["versionId"]), "id,agent_id,prompt,model_snapshots::text as model_snapshots,model_snapshot::text as model_snapshot")
        val key = "ai-digest:$id:batch:$offset"
        val prompt = version["prompt"].toString() + "\n" + AiDigestContract.prompt
        RecruitmentDb.tx { db ->
            val current = row(id, db, true)
            if (current["leaseToken"] != token || current["state"] !in setOf("collecting", "generating")) return@tx
            val model = router.published(version, key, transactionDb = db) { candidate -> candidate["maxInputChars"].toString().toInt() >= prompt.length + RecruitmentDb.encode(config["categories"]).length + 2400 && candidate["maxOutputTokens"].toString().toInt() >= 1500 }
            val input = AiDigestContract.input(config["categories"], candidates, model, prompt)
            val body = LlmRules.request(model, prompt, input)
            val call = calls.start(JobRules.positiveId(version["agentId"]), JobRules.positiveId(version["id"]), "ai_digest", "ai_digest", id, 1, prompt = prompt, input = input, model = model, requestKey = key, transactionDb = db)
            refs.putAll(mapOf("callId" to call.toString(), "nextOffset" to offset + (input["candidates"] as List<*>).size))
            queue.enqueue(call, model, body, transactionDb = db)
            if (previous != null) calls.finish(previous, "succeeded", transactionDb = db)
            RecruitmentDb.update(db, "hr_ai_digest", id, mapOf("state" to "generating", "callRefs" to RecruitmentDb.encode(refs), "leaseToken" to null, "leaseUntil" to null, "availableAt" to RecruitmentDb.now().plusSeconds(15)), RecruitmentDb.system)
        }
    }
    private fun saveProgress(id: Long, token: String, refs: Map<String, Any?>) = RecruitmentDb.tx { db -> RecruitmentDb.updateWhere(db, "hr_ai_digest", mapOf("callRefs" to RecruitmentDb.encode(refs), "leaseToken" to null, "leaseUntil" to null, "availableAt" to RecruitmentDb.now().plusSeconds(15)), "id=? and lease_token=?", listOf(id, token), RecruitmentDb.system) }
    private fun publish(record: Map<String, Any?>, refs: Map<String, Any?>, completedCall: Long?) {
        val config = RecruitmentDb.jsonMap(record["configSnapshot"])
        val manualReview = config["manualReview"] == true
        val identity = if (manualReview) emptyList() else identities(config)
        val approved = RecruitmentDb.jsonList(RecruitmentDb.encode(config["identities"] ?: emptyList<Any>()))
        if (!manualReview && approved.isNotEmpty() && approved.sortedBy { it["employeeId"].toString() } != identity.sortedBy { it["employeeId"].toString() }) JobRules.fail("接收人企微关联已变化，请重新生成", 409)
        val previousEvents = if (record["triggerKind"] == "daily") RecruitmentDb.query("select i.event_key from hr_ai_digest_item i join hr_ai_digest d on d.id=i.digest_id and d.tenant_id=i.tenant_id and d.application_id=i.application_id where d.tenant_id=? and d.application_id=? and d.trigger_kind='daily' and d.state='published' and d.business_date>=?", RecruitmentDb.scope + java.sql.Date.valueOf(LocalDate.parse(record["businessDate"].toString()).minusDays(7))).map { AiDigestRules.eventKey(it["eventKey"]) }.toSet() else emptySet()
        val eligible = RecruitmentDb.jsonList(RecruitmentDb.encode(refs["items"])).filter { AiDigestRules.eventKey(it["eventKey"]) !in previousEvents }
        val publicationTimes = if (eligible.isEmpty()) emptyMap() else RecruitmentDb.query("select id,published_at from hr_ai_digest_candidate where tenant_id=? and application_id=? and id in (${eligible.joinToString { "?" }})", RecruitmentDb.scope + eligible.map { JobRules.positiveId(it["candidateId"]) }).associate { it["id"].toString() to RecruitmentDb.instant(it["publishedAt"]) }
        val prioritized = eligible.map { it + ("supplemental" to (publicationTimes.getValue(it["candidateId"].toString()) < RecruitmentDb.instant(record["windowEnd"]).minusHours(24))) }
        val items = AiDigestRules.select(prioritized, config)
        val rejectedCount = (refs["rejectedItems"] as? List<*>).orEmpty().size
        if (items.isEmpty()) JobRules.fail(if ((refs["items"] as? List<*>).isNullOrEmpty() && rejectedCount > 0) "已采集资讯的模型摘要均未通过内容校验，请检查智能体引文要求后重新采集" else "最近72小时没有符合要求的可核验资讯", 502)
        val sources = RecruitmentDb.query("select code,state from hr_ai_digest_source where tenant_id=? and application_id=? and enabled=true", RecruitmentDb.scope)
        val degradation = listOfNotNull(if (items.size < record["targetCount"].toString().toInt()) "合格资讯不足目标数量，实际精选${items.size}条" else null, if (rejectedCount > 0) "已跳过${rejectedCount}条未通过内容校验的资讯" else null, sources.filter { it["state"] != "ready" }.takeIf { it.isNotEmpty() }?.let { "部分来源暂不可用：" + it.joinToString("、") { source -> source["code"].toString() } }).joinToString("；")
        RecruitmentDb.tx { db ->
            val id = JobRules.positiveId(record["id"])
            val current = row(id, db, true)
            if (current["leaseToken"] != record["leaseToken"] || current["state"] !in setOf("collecting", "generating")) return@tx
            val date = LocalDate.parse(record["businessDate"].toString())
            if (record["triggerKind"] == "daily" && RecruitmentDb.now() >= AiDigestRules.localTime(date, 12)) { RecruitmentDb.update(db, "hr_ai_digest", id, mapOf("state" to "expired", "errorMessage" to "生成完成时已超过补发窗口", "leaseToken" to null, "leaseUntil" to null), RecruitmentDb.system); return@tx }
            for ((index, item) in items.withIndex()) {
                val candidate = RecruitmentDb.row(db, "hr_ai_digest_candidate", JobRules.positiveId(item["candidateId"]), "canonical_url,source_name,published_at")
                val snapshot = item + mapOf("sourceUrl" to candidate["canonicalUrl"], "sourceName" to candidate["sourceName"], "publishedAt" to candidate["publishedAt"], "supplemental" to (RecruitmentDb.instant(candidate["publishedAt"]) < RecruitmentDb.instant(record["windowEnd"]).minusHours(24)))
                RecruitmentDb.insert(db, "hr_ai_digest_item", mapOf("digestId" to id, "candidateId" to JobRules.positiveId(item["candidateId"]), "position" to index + 1, "category" to item["category"], "eventKey" to item["eventKey"], "contentSnapshot" to RecruitmentDb.encode(snapshot)), RecruitmentDb.system)
            }
            if (!manualReview) dispatch(db, record, identity, items)
            if (completedCall != null) calls.finish(completedCall, "succeeded", transactionDb = db)
            RecruitmentDb.update(db, "hr_ai_digest", id, mapOf("state" to if (manualReview) "ready" else "published", "stage" to if (manualReview) "ready" else "published", "itemCount" to items.size, "generatedAt" to RecruitmentDb.now(), "publishedAt" to if (manualReview) null else RecruitmentDb.now(), "degradation" to degradation, "callRefs" to RecruitmentDb.encode(refs), "leaseToken" to null, "leaseUntil" to null), RecruitmentDb.system)
        }
    }
    private fun dispatch(db: AnylineService<*>, record: Map<String, Any?>, identity: List<Map<String, Any?>>, items: List<Map<String, Any?>>) {
        val id = JobRules.positiveId(record["id"])
        val date = LocalDate.parse(record["businessDate"].toString())
        for (person in identity) {
            val employee = JobRules.positiveId(person["employeeId"])
            val payload = person + mapOf("digestId" to id.toString(), "title" to record["title"], "text" to "本期精选${items.size}条\n" + items.take(3).joinToString("\n") { it["title"].toString() })
            val notice = RecruitmentDb.insert(db, "hr_notification_task", mapOf("eventType" to AiDigestRules.EVENT, "recipientKind" to "employee", "recipientId" to employee, "channel" to "wecom", "state" to "pending", "dedupeKey" to "ai-digest:${RecruitmentDb.scope[0]}:$id:$employee", "payload" to RecruitmentDb.encode(payload), "availableAt" to if (record["triggerKind"] == "daily") maxOf(RecruitmentDb.now(), AiDigestRules.localTime(date, 9)) else RecruitmentDb.now()), RecruitmentDb.system)
            RecruitmentDb.insert(db, "hr_ai_digest_recipient", mapOf("digestId" to id, "employeeId" to employee, "recipientName" to person["name"], "identitySnapshot" to RecruitmentDb.encode(person), "notificationTaskId" to notice), RecruitmentDb.system)
        }
    }
}
