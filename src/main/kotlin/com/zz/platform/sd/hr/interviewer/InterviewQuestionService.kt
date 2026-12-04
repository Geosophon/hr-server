package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import java.time.Duration

/** Personal editable baskets and shared immutable confirmations have separate revisions. */
@Component
class InterviewQuestionService(private val proposals: ProposalService, private val applications: ApplicationService,
    private val agents: AgentService, private val router: AgentModelRouter, private val calls: AgentCallService, private val queue: AgentQueueService) {
    private val workspaceColumns = "id,source_kind,source_id,application_record_id,appointment_id,job_id,job_title,job_version_id,questions::text as questions,revision"
    private val draftColumns = "id,workspace_id,employee_id,current_call_id,draft_data::text as draft_data,revision"
    private fun insert(db: AnylineService<*>, table: String, data: Map<String, Any?>, actor: RecruitmentDb.Actor): Long =
        RecruitmentDb.insert(db, table, data.mapValues { (field, value) -> if (field.endsWith("Id") && value != null) JobRules.positiveId(value) else value }, actor)
    private data class Task(val kind: String, val id: Long, val record: Map<String, Any?>, val app: Map<String, Any?>,
        val job: Map<String, Any?>, val duration: Int, val editable: Boolean, val hash: String)
    private fun task(input: Map<String, Any?>, actor: RecruitmentDb.Actor, db: AnylineService<*>, lock: Boolean): Task {
        var kind = input["kind"].toString(); var id = JobRules.positiveId(input["id"])
        var record = proposals.staffDetail(mapOf("kind" to kind, "id" to id), actor)
        if(record["historicalAssignment"]==true)JobRules.fail("面试已转交，不能继续读取备题资料",403)
        if (kind == "proposal" && record["staffResponse"] != null && record["state"] in setOf("declined", "cancelled")) JobRules.fail("当前任务已结束资料访问，不能读取备题", 403)
        val app = applications.owned(db, JobRules.positiveId(record["applicationRecordId"]), actor, lock)
        // Always lock the application before its task, matching scheduling's lock order.
        if (lock) RecruitmentDb.row(db, if (kind == "proposal") "hr_schedule_proposal" else "hr_appointment", id, "id", true)
        record = proposals.staffDetail(mapOf("kind" to kind, "id" to id), actor)
        if (kind == "proposal" && record["state"] == "booked" && record["finalAppointmentId"] != null) {
            kind = "appointment"; id = JobRules.positiveId(record["finalAppointmentId"])
            record = proposals.staffDetail(mapOf("kind" to kind, "id" to id), actor)
            if (lock) RecruitmentDb.row(db, "hr_appointment", id, "id", true)
        }
        val snapshot = RecruitmentDb.jsonMap(app["snapshot"])
        val job = mapOf("id" to app["jobId"].toString(), "title" to RecruitmentDb.jsonMap(snapshot["job"])["title"], "versionId" to app["jobVersionId"])
        JobRules.positiveId(job["id"])
        val duration = if (kind == "appointment") Duration.between(RecruitmentDb.instant(record["startAt"]), RecruitmentDb.instant(record["endAt"])).toMinutes().toInt().coerceAtLeast(1)
            else SchedulingRules.duration(record["durationMinutes"])
        val submitted = if (kind == "appointment") RecruitmentDb.query(db, "select id from hr_evaluation where tenant_id=? and application_id=? and appointment_id=? and state='submitted'", RecruitmentDb.scope + id).isNotEmpty() else false
        val editable = record["mode"] == "human" && app["state"] !in RecruitmentRules.terminal && app["state"] != "offer_accepted" && !submitted &&
            (if (kind == "appointment") record["state"] in setOf("confirmed", "completed") else record["phase"] in setOf("awaiting_interviewer", "awaiting_candidate"))
        val fingerprint = InterviewQuestionRules.hash(listOf(app["jobId"], app["jobVersionId"], snapshot["job"], snapshot["resumeData"], snapshot["resumeText"], snapshot["profile"], snapshot["policy"], record["roundNo"], duration))
        return Task(kind, id, record, app, job, duration, editable, fingerprint)
    }
    private fun requireEditable(task: Task) { if (!task.editable) JobRules.fail("当前任务只可查看历史题目，不能继续备题或确认", 409) }
    private fun list(raw: Any?) = if (raw == null) emptyList() else InterviewQuestionRules.rows(if (raw !is List<*>) RecruitmentDb.json.readValue(raw.toString(), List::class.java) else raw)
    private fun workspace(db: AnylineService<*>, task: Task, actor: RecruitmentDb.Actor): Map<String, Any?> {
        val proposal = if (task.kind == "appointment") RecruitmentDb.row(db, "hr_appointment", task.id, "proposal_id")["proposalId"] else task.id
        val kind = if (proposal == null) "appointment" else "proposal"
        val source = JobRules.positiveId(proposal ?: task.id)
        RecruitmentDb.query(db, "select pg_advisory_xact_lock(hashtext(?))", listOf("question-workspace:$kind:$source"))
        var row = RecruitmentDb.query(db, "select $workspaceColumns from hr_interview_question_workspace where tenant_id=? and application_id=? and source_kind=? and source_id=? for update", RecruitmentDb.scope + listOf(kind, source)).singleOrNull()
        if (row == null) {
            val id = insert(db, "hr_interview_question_workspace", mapOf("sourceKind" to kind, "sourceId" to source,
                "applicationRecordId" to task.app["id"], "appointmentId" to if (task.kind == "appointment") task.id else null,
                "jobId" to task.job["id"], "jobTitle" to task.job["title"], "jobVersionId" to task.job["versionId"]), actor)
            row = RecruitmentDb.row(db, "hr_interview_question_workspace", id, workspaceColumns)
        }
        if (task.kind == "appointment" && row["appointmentId"] == null) RecruitmentDb.update(db, "hr_interview_question_workspace", JobRules.positiveId(row["id"]), mapOf("appointmentId" to task.id), actor)
        return row + ("questions" to list(row["questions"]))
    }
    private fun draft(db: AnylineService<*>, work: Map<String, Any?>, actor: RecruitmentDb.Actor): Map<String, Any?> {
        var row = RecruitmentDb.query(db, "select $draftColumns from hr_interview_question_draft where tenant_id=? and application_id=? and workspace_id=? and employee_id=? for update", RecruitmentDb.scope + listOf(JobRules.positiveId(work["id"]), actor.id)).singleOrNull()
        if (row == null) {
            val initial = mapOf("config" to mapOf("count" to 8, "difficulty" to "medium", "requirements" to ""), "candidates" to emptyList<Any>(), "basket" to work["questions"])
            val id = insert(db, "hr_interview_question_draft", mapOf("workspaceId" to work["id"], "employeeId" to actor.id, "draftData" to RecruitmentDb.encode(initial)), actor)
            row = RecruitmentDb.row(db, "hr_interview_question_draft", id, draftColumns)
        }
        return row + ("draftData" to RecruitmentDb.jsonMap(row["draftData"]))
    }
    private fun checkRevision(row: Map<String, Any?>, expected: Any?, label: String) { if (row["revision"].toString() != expected?.toString()) JobRules.fail("${label}已变化，请重新加载后再操作", 409) }
    fun execute(action: String, input: Map<String, Any?>, actor: RecruitmentDb.Actor): Map<String, Any?> {
        JobRules.rejectUnknown(input, setOf("kind", "id") + when (action) {
            "workspace" -> emptySet(); "saveDraft" -> setOf("expectedDraftRevision", "data")
            "generate" -> setOf("expectedDraftRevision", "requestKey", "config")
            "status" -> setOf("callId"); "confirm" -> setOf("requestKey", "expectedRevision", "expectedDraftRevision", "selectedIds")
            else -> JobRules.fail("备题操作无效", 400)
        })
        return RecruitmentDb.tx { db ->
            if (!ready(db)) JobRules.fail("面试题目功能尚未完成数据库升级，请联系管理员", 503)
            var task = task(input, actor, db, true)
            val work = workspace(db, task, actor)
            // A changed application must not relabel its old task's questions. Keep accessible history read-only.
            if (work["jobId"].toString() != task.job["id"].toString() || work["jobVersionId"]?.toString() != task.job["versionId"]?.toString())
                task = task.copy(editable = false, job = mapOf("id" to work["jobId"], "title" to work["jobTitle"], "versionId" to work["jobVersionId"]))
            var draft = draft(db, work, actor)
            when (action) {
                "saveDraft" -> { requireEditable(task); checkRevision(draft, input["expectedDraftRevision"], "个人备题")
                    val old = RecruitmentDb.jsonMap(draft["draftData"]); val data = RecruitmentDb.jsonMap(input["data"])
                    JobRules.rejectUnknown(data, setOf("config", "candidates", "basket"))
                    val allowed = (list(old["candidates"]) + list(old["basket"]) + list(work["questions"])).associateBy { it["id"].toString() }
                    fun normalize(raw: Any?, max: Int): List<Map<String, Any?>> {
                        val rows = list(raw); if (rows.size > max || rows.map { it["id"].toString() }.distinct().size != rows.size) JobRules.fail("题目数量超限或题目编号重复", 400)
                        return rows.map { q -> val id = q["id"].toString(); val source = allowed[id] ?: JobRules.fail("题目不属于当前备题，请刷新", 409)
                            InterviewQuestionRules.question(q, task.job, source["difficulty"], id) + mapOf("sourceCallId" to source["sourceCallId"], "bankQuestionId" to source["bankQuestionId"]).filterValues { it != null } }
                    }
                    val next = mapOf("config" to InterviewQuestionRules.config(data["config"], task.duration), "candidates" to normalize(data["candidates"], 30), "basket" to normalize(data["basket"], 100))
                    RecruitmentDb.update(db, "hr_interview_question_draft", JobRules.positiveId(draft["id"]), mapOf("draftData" to RecruitmentDb.encode(next), "revision" to draft["revision"].toString().toInt() + 1), actor)
                    draft = draft(db, work, actor)
                }
                "generate" -> { requireEditable(task); val config = InterviewQuestionRules.config(input["config"], task.duration)
                    val key = RecruitmentRules.text(input, "requestKey", 100, true); val digest = InterviewQuestionRules.hash(config)
                    val existing = RecruitmentDb.query(db, "select call_id,input_hash from hr_interview_question_batch where tenant_id=? and application_id=? and draft_id=? and request_key=?", RecruitmentDb.scope + listOf(JobRules.positiveId(draft["id"]), key)).singleOrNull()
                    if (existing != null) { if (existing["inputHash"] != digest) JobRules.fail("请求标识已用于其他出题要求", 409)
                        return@tx status(db, JobRules.positiveId(existing["callId"]), task, draft, actor) }
                    checkRevision(draft, input["expectedDraftRevision"], "个人备题")
                    draft["currentCallId"]?.let { val previous = status(db, JobRules.positiveId(it), task, draft, actor); if (previous["state"] in active) JobRules.fail("已有出题任务正在执行，请先读取结果", 409) }
                    draft = draft(db, work, actor)
                    val data = RecruitmentDb.jsonMap(draft["draftData"])
                    val previous = RecruitmentDb.query(db, "select output::text as output from hr_interview_question_batch where tenant_id=? and application_id=? and draft_id=? order by found_time desc limit 5", RecruitmentDb.scope + JobRules.positiveId(draft["id"]))
                        .flatMap { list(RecruitmentDb.jsonMap(it["output"])["questions"]) }.map { mapOf("text" to it["text"].toString().take(500)) }
                    val snapshot = AgentJobContext.application(db,task.app)
                    val prepared = mapOf("resultContract" to "human-questions-v1", "job" to snapshot["job"], "resume" to snapshot["resumeData"], "resumeText" to snapshot["resumeText"],
                        "profile" to snapshot["profile"], "policy" to snapshot["policy"], "roundNo" to task.record["roundNo"], "durationMinutes" to task.duration,
                        "selectedQuestions" to list(data["basket"]).map { mapOf("text" to it["text"]) }, "previousQuestions" to previous) + config
                    val version = agents.current("questions", db) ?: JobRules.fail("请先配置并发布“面试出题”智能体", 503)
                    val requestKey = "interview-questions:${draft["id"]}:$key"
                    val prompt = AgentContracts.instructions("questions", version["prompt"].toString() + "\n" + InterviewQuestionRules.prompt)
                    val model = router.published(version, requestKey, transactionDb = db)
                    val body = LlmRules.request(model, prompt, prepared)
                    val batch = insert(db, "hr_interview_question_batch", mapOf("draftId" to draft["id"], "requestKey" to key, "inputHash" to digest, "contextHash" to task.hash, "input" to RecruitmentDb.encode(config)), actor)
                    val call = calls.start(JobRules.positiveId(version["agentId"]), JobRules.positiveId(version["id"]), "questions", "interview_questions", JobRules.positiveId(draft["id"]), 1,
                        prompt = prompt, input = prepared + ("_context" to mapOf("hash" to task.hash, "kind" to task.kind, "id" to task.id.toString())), model = model, actor = actor, requestKey = requestKey, transactionDb = db)
                    RecruitmentDb.update(db, "hr_interview_question_batch", batch, mapOf("callId" to call), actor)
                    RecruitmentDb.update(db, "hr_interview_question_draft", JobRules.positiveId(draft["id"]), mapOf("currentCallId" to call, "draftData" to RecruitmentDb.encode(data + ("config" to config)), "revision" to draft["revision"].toString().toInt() + 1), actor)
                    queue.enqueue(call, model, body, transactionDb = db)
                    draft = draft(db, work, actor)
                    return@tx status(db, call, task, draft, actor)
                }
                "status" -> return@tx status(db, JobRules.positiveId(input["callId"]), task, draft, actor)
                "confirm" -> {
                    val key = RecruitmentRules.text(input, "requestKey", 100, true)
                    val digest = InterviewQuestionRules.hash(listOf(input["expectedDraftRevision"], input["selectedIds"]))
                    val old = RecruitmentDb.query(db, "select revision,input_hash,questions::text as questions from hr_interview_question_revision where tenant_id=? and application_id=? and workspace_id=? and founder=? and request_key=?", RecruitmentDb.scope + listOf(JobRules.positiveId(work["id"]), actor.id, key)).singleOrNull()
                    if (old != null) { if (old["inputHash"] != digest) JobRules.fail("确认请求标识已用于其他题单", 409); return@tx mapOf("confirmed" to true, "revision" to old["revision"], "questions" to list(old["questions"])) }
                    requireEditable(task); checkRevision(work, input["expectedRevision"], "正式题单"); checkRevision(draft, input["expectedDraftRevision"], "个人备题")
                    val selected = InterviewQuestionRules.selected(list(RecruitmentDb.jsonMap(draft["draftData"])["basket"]), input["selectedIds"], task.duration)
                    selected.map(InterviewQuestionRules::fingerprint).sorted().forEach { hash -> RecruitmentDb.query(db, "select pg_advisory_xact_lock(hashtext(?))", listOf("question-bank:$hash")) }
                    val questions = selected.map { q ->
                        val clean = InterviewQuestionRules.question(q, task.job, q["difficulty"], q["id"].toString())
                        val hash = InterviewQuestionRules.fingerprint(clean)
                        val found = RecruitmentDb.query(db, "select id from hr_interview_question_bank where tenant_id=? and application_id=? and job_id=? and fingerprint=?", RecruitmentDb.scope + listOf(JobRules.positiveId(task.job["id"]), hash)).singleOrNull()
                        val bankId = found?.get("id") ?: insert(db, "hr_interview_question_bank", clean.filterKeys { it in setOf("text", "reference", "dimension", "difficulty", "seconds") } +
                            mapOf("jobId" to task.job["id"], "jobTitle" to task.job["title"], "jobVersionId" to task.job["versionId"], "fingerprint" to hash), actor).toString()
                        clean + mapOf("bankQuestionId" to bankId.toString(), "sourceCallId" to q["sourceCallId"])
                    }
                    val revision = work["revision"].toString().toInt() + 1
                    insert(db, "hr_interview_question_revision", mapOf("workspaceId" to work["id"], "revision" to revision, "requestKey" to key, "inputHash" to digest, "questions" to RecruitmentDb.encode(questions)), actor)
                    RecruitmentDb.update(db, "hr_interview_question_workspace", JobRules.positiveId(work["id"]), mapOf("revision" to revision, "questions" to RecruitmentDb.encode(questions)), actor)
                    return@tx mapOf("confirmed" to true, "revision" to revision, "questions" to questions)
                }
            }
            val progress = draft["currentCallId"]?.let { status(db, JobRules.positiveId(it), task, draft, actor) } ?: mapOf("state" to "idle")
            draft = draft(db, work, actor)
            mapOf("workspaceId" to work["id"], "draftId" to draft["id"], "revision" to work["revision"], "draftRevision" to draft["revision"], "data" to draft["draftData"],
                "questions" to work["questions"], "job" to task.job, "profile" to task.record["profile"], "durationMinutes" to task.duration, "roundNo" to task.record["roundNo"], "editable" to task.editable, "progress" to progress)
        }
    }
    private fun status(db: AnylineService<*>, id: Long, task: Task, draft: Map<String, Any?>, actor: RecruitmentDb.Actor): Map<String, Any?> {
        var call = RecruitmentDb.row(db, "hr_agent_step_execution", id, "id,source_type,source_id,founder,state,output::text as output,error_message")
        if (call["sourceType"] != "interview_questions" || call["sourceId"].toString() != draft["id"].toString() || call["founder"].toString() != actor.id.toString()) JobRules.fail("无权读取本次出题结果", 403)
        val batch = RecruitmentDb.query(db, "select id,context_hash,input::text as input,output::text as output from hr_interview_question_batch where tenant_id=? and application_id=? and draft_id=? and call_id=?", RecruitmentDb.scope + listOf(JobRules.positiveId(draft["id"]), id)).singleOrNull() ?: JobRules.fail("出题批次不存在", 404)
        var output = RecruitmentDb.jsonMap(batch["output"])
        var error = call["errorMessage"]
        if (call["state"] in active && (!task.editable || batch["contextHash"] != task.hash)) {
            calls.finish(id, "stale_result", message = "面试或职位资料已变化，请重新出题", transactionDb = db)
            call = call + ("state" to "stale_result"); error = "面试或职位资料已变化，请重新出题"
        } else if (call["state"] == "result_ready") {
            try {
                val questions = InterviewQuestionRules.generated(RecruitmentDb.jsonMap(call["output"]), RecruitmentDb.jsonMap(batch["input"]), task.job, task.duration, batch["id"].toString())
                    .map { it + ("sourceCallId" to id.toString()) }
                output = mapOf("questions" to questions)
                RecruitmentDb.update(db, "hr_interview_question_batch", JobRules.positiveId(batch["id"]), mapOf("output" to RecruitmentDb.encode(output)), actor)
                // Materialize exactly once; later status polls must not overwrite human edits.
                val current = RecruitmentDb.row(db, "hr_interview_question_draft", JobRules.positiveId(draft["id"]), "current_call_id,draft_data::text as draft_data,revision")
                if (current["currentCallId"].toString() == id.toString()) RecruitmentDb.update(db, "hr_interview_question_draft", JobRules.positiveId(draft["id"]), mapOf("draftData" to RecruitmentDb.encode(RecruitmentDb.jsonMap(current["draftData"]) + ("candidates" to questions)), "revision" to current["revision"].toString().toInt() + 1), actor)
                calls.finish(id, "succeeded", output = output, transactionDb = db); call = call + ("state" to "succeeded")
            } catch (e: ZZException) { calls.failure(id, e, transactionDb = db); call = call + ("state" to "failed"); error = e.message }
        }
        return mapOf("callId" to id.toString(), "draftId" to draft["id"], "state" to call["state"], "errorMessage" to error, "questions" to output["questions"])
    }
    /** The stream is read-only and rechecks task access at every snapshot. */
    fun feed(draftId: Long, actor: RecruitmentDb.Actor): Map<String, Any?> {
        val db = RecruitmentDb.db()
        val draft = RecruitmentDb.row(db, "hr_interview_question_draft", draftId, "id,workspace_id,employee_id,current_call_id")
        if (draft["employeeId"].toString() != actor.id.toString()) JobRules.fail("无权读取他人的备题过程", 403)
        val work = RecruitmentDb.row(db, "hr_interview_question_workspace", JobRules.positiveId(draft["workspaceId"]), "source_kind,source_id,appointment_id")
        task(mapOf("kind" to if (work["appointmentId"] != null) "appointment" else work["sourceKind"], "id" to (work["appointmentId"] ?: work["sourceId"])), actor, db, false)
        val rows = draft["currentCallId"]?.let { RecruitmentDb.query(db, "select s.id,s.state,s.kind,s.source_type,s.source_revision,s.output_text,s.stream_events::text as stream_events,s.output::text as output,s.error_message,s.model_name,s.founder_name,s.found_time,s.finished_at,v.version_no from hr_agent_step_execution s left join hr_agent_version v on v.id=s.agent_version_id and v.tenant_id=s.tenant_id and v.application_id=s.application_id where s.tenant_id=? and s.application_id=? and s.id=? and s.source_type='interview_questions' and s.source_id=? and s.founder=?", RecruitmentDb.scope + listOf(JobRules.positiveId(it), draftId, actor.id)) }.orEmpty()
            .map { it + mapOf("streamEvents" to list(it["streamEvents"]), "output" to RecruitmentDb.jsonMap(it["output"])) }
        return mapOf("calls" to rows, "statusText" to "面试出题", "emptyMessage" to "等待出题智能体输出")
    }
    companion object {
        val active = setOf("queued", "running", "result_ready")
        fun ready(db: AnylineService<*>) = RecruitmentDb.query(db, "select to_regclass('hr_interview_question_workspace') is not null as ready").single()["ready"] == true
        /** Queue workers cannot use an employee session; resolve ownership and immutable inputs from the source. */
        fun sourceCurrent(db: AnylineService<*>, call: Map<String, Any?>): Boolean {
            val draft = RecruitmentDb.row(db, "hr_interview_question_draft", JobRules.positiveId(call["sourceId"]), "workspace_id,employee_id,current_call_id")
            if (draft["employeeId"].toString() != call["founder"].toString() || draft["currentCallId"].toString() != call["id"].toString()) return false
            val work = RecruitmentDb.row(db, "hr_interview_question_workspace", JobRules.positiveId(draft["workspaceId"]), "source_kind,source_id,application_record_id")
            val app = RecruitmentDb.row(db, "hr_application", JobRules.positiveId(work["applicationRecordId"]), ApplicationService.APP_COLUMNS)
            if (app["archived"] == true || app["state"] in RecruitmentRules.terminal || app["state"] == "offer_accepted") return false
            var appointment = if (work["sourceKind"] == "appointment") work["sourceId"] else null
            val proposal = if (work["sourceKind"] == "proposal") RecruitmentDb.row(db, "hr_schedule_proposal", JobRules.positiveId(work["sourceId"]), "id,mode,state,round_no,duration_minutes,expires_at,interviewer_id,final_appointment_id") else null
            if (proposal?.get("state") == "booked") appointment = proposal["finalAppointmentId"]
            val record: Map<String, Any?>
            val duration: Int
            if (appointment != null) {
                val id = JobRules.positiveId(appointment)
                record = RecruitmentDb.row(db, "hr_appointment", id, "mode,state,round_no,start_at,end_at")
                if (record["mode"] != "human" || record["state"] !in setOf("confirmed", "completed")) return false
                if (RecruitmentDb.query(db, "select id from hr_appointment_participant where tenant_id=? and application_id=? and appointment_id=? and kind='employee' and assignment_state='active' and participant_id=?", RecruitmentDb.scope + listOf(id, JobRules.positiveId(draft["employeeId"]))).isEmpty()) return false
                if (RecruitmentDb.query(db, "select id from hr_evaluation where tenant_id=? and application_id=? and appointment_id=? and state='submitted'", RecruitmentDb.scope + id).isNotEmpty()) return false
                duration = Duration.between(RecruitmentDb.instant(record["startAt"]), RecruitmentDb.instant(record["endAt"])).toMinutes().toInt().coerceAtLeast(1)
            } else {
                record = proposal ?: return false
                if (record["mode"] != "human" || record["state"] !in setOf("awaiting_interviewer", "awaiting_candidate") || RecruitmentDb.instant(record["expiresAt"]) <= RecruitmentDb.now()) return false
                val interviewer = RecruitmentDb.row(db, "hr_interviewer", JobRules.positiveId(record["interviewerId"]), "employee_id")
                if (interviewer["employeeId"].toString() != draft["employeeId"].toString()) return false
                duration = SchedulingRules.duration(record["durationMinutes"])
            }
            val snapshot = RecruitmentDb.jsonMap(app["snapshot"])
            val hash = InterviewQuestionRules.hash(listOf(app["jobId"], app["jobVersionId"], snapshot["job"], snapshot["resumeData"], snapshot["resumeText"], snapshot["profile"], snapshot["policy"], record["roundNo"], duration))
            return hash == RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(call["input"])["_context"])["hash"]
        }
        /** Server-only input for evaluation. Never exposed through candidate question APIs. */
        fun confirmed(db: AnylineService<*>, appointmentId: Long): List<Map<String, Any?>>? {
            if (!ready(db)) return null
            val row = RecruitmentDb.query(db, "select w.questions::text as questions from hr_interview_question_workspace w join hr_appointment a on a.tenant_id=w.tenant_id and a.application_id=w.application_id and (w.appointment_id=a.id or w.source_kind='proposal' and w.source_id=a.proposal_id) where w.tenant_id=? and w.application_id=? and a.id=? and w.revision>0", RecruitmentDb.scope + appointmentId).singleOrNull() ?: return null
            return RecruitmentDb.jsonList(row["questions"])
        }
    }
}
