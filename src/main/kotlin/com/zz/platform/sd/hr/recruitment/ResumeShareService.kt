package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.core.util.AesGcmUtil
import com.zz.platform.sd.hr.interviewer.ProposalService
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import java.util.Base64

@Component
class ResumeShareService(private val applications: ApplicationService, private val proposals: ProposalService,
                         private val assets: AssetService, private val directory: ResumeShareDirectory) {
    companion object {
        const val COLUMNS = "id,application_record_id,source_kind,source_id,snapshot_html,snapshot_hash,token_cipher,key_id,expires_at,revoked_at,founder,found_time,request_hash"
    }
    fun enabled() = Solon.cfg().getBool("hr.resume-share.enabled", true)
    fun ready(db: AnylineService<*> = RecruitmentDb.db()): Boolean = RecruitmentDb.query(db, "select to_regclass('hr_resume_share') is not null as ready").single()["ready"] == true
    private fun requireReady() { if (!enabled()) JobRules.fail("简历分享暂未启用", 503); if (!ready()) JobRules.fail("简历分享尚未完成升级", 503) }
    private fun member(actor: RecruitmentDb.Actor) { if (!HrAccess.member(actor)) JobRules.fail("当前员工不属于本租户 HR 应用或已停用", 403) }
    private fun keyId() = Solon.cfg().get("zz.platform.sd.auth.ext-login.credential-key-id", "env-v1").ifBlank { "env-v1" }
    private fun key(): String {
        val value = Solon.cfg().get("zz.platform.sd.auth.ext-login.credential-key").orEmpty()
        val valid = try { Base64.getDecoder().decode(value).size == 32 } catch (_: IllegalArgumentException) { false }
        if (!valid) JobRules.fail("简历分享凭据加密配置无效", 503)
        return value
    }
    fun publicBase() = ResumeShareRules.base(Solon.cfg().get("hr.resume-share.public-base-url").orEmpty())
    private fun token(row: Map<String, Any?>): String {
        if (row["keyId"] != keyId()) JobRules.fail("简历分享密钥版本不匹配", 503)
        val data = try { RecruitmentDb.jsonMap(AesGcmUtil.decrypt(row["tokenCipher"].toString(), key())) } catch (_: Exception) { JobRules.fail("简历分享凭据不可用", 503) }
        if (data["scope"] != RecruitmentDb.scope || data["id"].toString() != row["id"].toString() || !ResumeShareRules.validToken(data["token"].toString())) JobRules.fail("简历分享凭据无效", 503)
        return data["token"].toString()
    }
    fun link(row: Map<String, Any?>) = publicBase() + "/resume-shares/" + token(row)
    private data class Source(val app: Map<String, Any?>, val snapshot: Map<String, Any?>, val kind: String, val id: Long)
    private fun source(menu: String, input: Map<String, Any?>, actor: RecruitmentDb.Actor, db: AnylineService<*>, lock: Boolean): Source {
        member(actor)
        if (menu !in ResumeShareRules.menus || !HrAccess.hasButton(actor, menu, "shareResume") || !HrAccess.hasButton(actor, menu, "detail")) JobRules.fail("无权分享当前简历", 403)
        val id = JobRules.positiveId(input["sourceId"], "分享来源ID")
        if (menu == "interviewTaskList") {
            val kind = input["taskKind"]?.toString()?.takeIf { it in setOf("proposal", "appointment") } ?: JobRules.fail("面试任务类型无效", 400)
            var record = proposals.staffDetail(mapOf("kind" to kind, "id" to id), actor)
            if (record["readOnly"] == true || record["historicalAssignment"] == true) JobRules.fail("已转交任务仅可查看，不能分享简历", 403)
            if (record["resumeData"] == null && record["resumeText"] == null) JobRules.fail("此任务已无简历访问权限", 403)
            val app = applications.managed(db, JobRules.positiveId(record["applicationRecordId"], "投递ID"), actor, lock)
            if (lock) { RecruitmentDb.row(db, if (kind == "proposal") "hr_schedule_proposal" else "hr_appointment", id, "id", true); record = proposals.staffDetail(mapOf("kind" to kind, "id" to id), actor) }
            if (record["readOnly"] == true || record["historicalAssignment"] == true) JobRules.fail("已转交任务仅可查看，不能分享简历", 403)
            if (record["resumeData"] == null && record["resumeText"] == null) JobRules.fail("此任务已无简历访问权限", 403)
            val candidate = RecruitmentDb.row(db, "hr_candidate", JobRules.positiveId(app["candidateId"], "候选人ID"), "id,status")
            EvaluationCopies.available(app, candidate["status"])
            return Source(app, record, kind, id)
        }
        if (input["taskKind"] != null) JobRules.fail("此来源不支持面试任务类型", 400)
        val app = applications.managed(db, id, actor, lock)
        val snapshot = if (menu == "resumePool") RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(InterviewInterests.detail(mapOf("id" to id), actor, assets))["snapshot"]) else RecruitmentDb.jsonMap(app["snapshot"])
        val candidate = RecruitmentDb.row(db, "hr_candidate", JobRules.positiveId(app["candidateId"], "候选人ID"), "id,status")
        EvaluationCopies.available(app, candidate["status"])
        return Source(app, snapshot, menu, id)
    }
    private fun fingerprint(source: Source): String = ResumeShareRules.hash(RecruitmentDb.encode(listOf(source.app["id"], source.app["revision"], source.snapshot.filterKeys { it in setOf("resumeData", "resumeText", "profile", "job") })))
    fun preview(menu: String, input: Map<String, Any?>, actor: RecruitmentDb.Actor): Map<String, Any?> {
        JobRules.rejectUnknown(input, setOf("sourceId", "taskKind")); requireReady()
        val source = source(menu, input, actor, RecruitmentDb.db(), false)
        val html = ResumeShareHtml.body(ResumeShareMasking.snapshot(source.snapshot))
        if (html.toByteArray().size > 262144) JobRules.fail("简历分享内容超出大小限制", 400)
        val now = RecruitmentDb.now()
        return mapOf("html" to ResumeShareHtml.document(html, now.toString() + "Z", now.plusDays(7).toString() + "Z", "preview"), "snapshotHash" to fingerprint(source))
    }
    fun recipients(input: Map<String, Any?>, actor: RecruitmentDb.Actor): Map<String, Any?> {
        JobRules.rejectUnknown(input, setOf("search", "page")); member(actor); requireReady()
        val search = input["search"]?.toString().orEmpty().trim(); if (search.length > 100) JobRules.fail("员工搜索文字过长", 400)
        val page = JobRules.integer(input["page"] ?: 1, "页码", 1, 10000)
        val condition = " from zz_user u join zz_tenant_application_user m on m.user_id=u.id where u.status=1 and u.id>0 and m.tenant_id=? and m.application_id=? and (u.name ilike ? or u.code ilike ?)"
        val params = RecruitmentDb.scope + listOf("%$search%", "%$search%")
        val total = RecruitmentDb.query(getSysDb(), "select count(distinct u.id) as total" + condition, params).single()["total"].toString().toInt()
        val rows = RecruitmentDb.query(getSysDb(), "select distinct u.id,u.name,u.code" + condition + " order by u.name,u.id limit 20 offset ?", params + (page - 1) * 20).map { row ->
            val available = directory.available(JobRules.positiveId(row["id"], "员工ID"))
            mapOf("value" to row["id"].toString(), "label" to "${row["name"]}（${row["code"]}）" + if (available) "" else " · 未关联有效企微成员", "disabled" to !available)
        }
        return mapOf("rows" to rows, "total" to total, "page" to page)
    }
    fun create(menu: String, input: Map<String, Any?>, actor: RecruitmentDb.Actor): Map<String, Any?> {
        JobRules.rejectUnknown(input, setOf("sourceId", "taskKind", "expectedSnapshotHash", "recipientIds", "requestKey")); requireReady(); member(actor); publicBase(); key()
        val ids = ResumeShareRules.ids(input["recipientIds"])
        val requestKey = input["requestKey"]?.toString().orEmpty(); if (!Regex("[A-Za-z0-9_-]{16,100}").matches(requestKey)) JobRules.fail("分享请求标识无效", 400)
        val requestHash = ResumeShareRules.hash(RecruitmentDb.encode(listOf(menu, input["sourceId"].toString(), input["taskKind"], input["expectedSnapshotHash"], ids)))
        return RecruitmentDb.tx { db ->
            RecruitmentDb.query(db, "select pg_advisory_xact_lock(hashtext(?))", listOf("resume-share:${actor.id}:$requestKey"))
            val old = RecruitmentDb.query(db, "select $COLUMNS from hr_resume_share where tenant_id=? and application_id=? and founder=? and request_key=?", RecruitmentDb.scope + listOf(actor.id, requestKey)).singleOrNull()
            if (old != null) { source(menu, input, actor, db, false); if (old["requestHash"] != requestHash) JobRules.fail("同一分享请求的内容已变化", 409); return@tx summary(old, db) }
            val source = source(menu, input, actor, db, true)
            val hash = fingerprint(source); if (input["expectedSnapshotHash"] != hash) JobRules.fail("简历已变化，请重新预览后分享", 409)
            val html = ResumeShareHtml.body(ResumeShareMasking.snapshot(source.snapshot)); if (html.toByteArray().size > 262144) JobRules.fail("简历分享内容超出大小限制", 400)
            val names = RecruitmentDb.query(getSysDb(), "select distinct u.id,u.name from zz_user u join zz_tenant_application_user m on m.user_id=u.id where u.status=1 and m.tenant_id=? and m.application_id=? and u.id in (${ids.joinToString { "?" }})", RecruitmentDb.scope + ids).associate { JobRules.positiveId(it["id"], "员工ID") to it["name"].toString() }
            if (names.size != ids.size) JobRules.fail("接收人已停用或不属于本租户 HR 应用", 400)
            directory.validate(ids)
            val id = RecruitmentDb.id(); val raw = ResumeShareRules.token()
            val cipher = AesGcmUtil.encrypt(RecruitmentDb.encode(mapOf("scope" to RecruitmentDb.scope, "id" to id.toString(), "token" to raw)), key())
            RecruitmentDb.insert(db, "hr_resume_share", mapOf("applicationRecordId" to JobRules.positiveId(source.app["id"], "投递ID"), "sourceKind" to source.kind, "sourceId" to source.id,
                "snapshotHtml" to html, "snapshotHash" to hash, "maskVersion" to ResumeShareMasking.VERSION, "tokenHash" to ResumeShareRules.hash(raw), "tokenCipher" to cipher, "keyId" to keyId(), "requestKey" to requestKey, "requestHash" to requestHash, "expiresAt" to RecruitmentDb.now().plusDays(7)), actor, id)
            ids.forEach { person -> RecruitmentDb.insert(db, "hr_notification_task", mapOf("applicationRecordId" to JobRules.positiveId(source.app["id"], "投递ID"), "eventType" to ResumeShareRules.EVENT, "recipientKind" to "employee", "recipientId" to person, "channel" to "wecom", "state" to "pending", "availableAt" to RecruitmentDb.now(), "dedupeKey" to "resume_share:$id:$person", "payload" to RecruitmentDb.encode(mapOf("shareId" to id.toString(), "recipientName" to names.getValue(person), "title" to "简历快照分享", "text" to "您收到一份联系方式已脱敏的简历快照，链接7天有效。"))), actor) }
            audit(db, id, "create", actor)
            summary(RecruitmentDb.row(db, "hr_resume_share", id, COLUMNS), db)
        }
    }
    private fun summary(row: Map<String, Any?>, db: AnylineService<*>): Map<String, Any?> = row.filterKeys { it in setOf("id", "foundTime", "expiresAt", "revokedAt") } + mapOf("active" to ResumeShareRules.active(row), "link" to if (ResumeShareRules.active(row)) link(row) else null,
        "notifications" to RecruitmentDb.query(db, "select id,recipient_id,payload->>'recipientName' as recipient_name,state,error_message from hr_notification_task where tenant_id=? and application_id=? and event_type=? and payload->>'shareId'=? order by id", RecruitmentDb.scope + listOf(ResumeShareRules.EVENT, row["id"].toString())))

    fun mine(input: Map<String, Any?>, actor: RecruitmentDb.Actor): Map<String, Any?> {
        JobRules.rejectUnknown(input, setOf("sourceId", "sourceKind", "page")); member(actor); requireReady()
        val kind = input["sourceKind"]?.toString(); if (kind !in setOf("applicationList", "resumePool", "proposal", "appointment")) JobRules.fail("分享来源无效", 400)
        val id = JobRules.positiveId(input["sourceId"], "分享来源ID"); val page = JobRules.integer(input["page"] ?: 1, "页码", 1, 10000)
        val params = RecruitmentDb.scope + listOf(actor.id, kind, id)
        val where = " where tenant_id=? and application_id=? and founder=? and source_kind=? and source_id=?"
        val total = RecruitmentDb.query("select count(*) as total from hr_resume_share$where", params).single()["total"].toString().toInt()
        return mapOf("total" to total, "rows" to RecruitmentDb.query("select $COLUMNS from hr_resume_share$where order by id desc limit 10 offset ?", params + (page - 1) * 10).map { summary(it, RecruitmentDb.db()) })
    }
    fun resend(menu: String, input: Map<String, Any?>, actor: RecruitmentDb.Actor): Map<String, Any?> {
        JobRules.rejectUnknown(input, setOf("sourceId", "taskKind", "id", "noticeId", "requestKey")); requireReady(); member(actor)
        val requestKey = input["requestKey"]?.toString().orEmpty()
        if (!Regex("[A-Za-z0-9_-]{16,100}").matches(requestKey)) JobRules.fail("重发请求标识无效", 400)
        return RecruitmentDb.tx { db ->
            val source = source(menu, input, actor, db, true)
            val id = JobRules.positiveId(input["id"], "分享ID")
            val row = RecruitmentDb.row(db, "hr_resume_share", id, COLUMNS, true)
            if (row["founder"].toString() != actor.id.toString()) JobRules.fail("仅分享创建人可重发", 403)
            if (row["sourceKind"] != source.kind || row["sourceId"].toString() != source.id.toString() || row["applicationRecordId"].toString() != source.app["id"].toString()) JobRules.fail("分享来源不匹配", 403)
            if (!ResumeShareRules.active(row)) JobRules.fail("分享已撤销或过期，请重新分享", 409)
            val noticeId = JobRules.positiveId(input["noticeId"], "发送记录ID")
            val notice = RecruitmentDb.row(db, "hr_notification_task", noticeId, "id,event_type,recipient_kind,recipient_id,channel,state,payload", true)
            val payload = RecruitmentDb.jsonMap(notice["payload"])
            if (notice["eventType"] != ResumeShareRules.EVENT || payload["shareId"].toString() != id.toString() || notice["recipientKind"] != "employee" || notice["channel"] != "wecom") JobRules.fail("发送记录不属于此分享", 403)
            val dedupe = "resume_share_resend:$id:$noticeId:$requestKey"
            if (RecruitmentDb.query(db, "select id from hr_notification_task where tenant_id=? and application_id=? and dedupe_key=?", RecruitmentDb.scope + dedupe).isNotEmpty()) return@tx summary(row, db)
            if (notice["state"] !in setOf("accepted", "delivered", "failed", "blocked", "unknown")) JobRules.fail("当前发送记录不可重发，请刷新记录", 409)
            val recipient = JobRules.positiveId(notice["recipientId"], "接收人ID")
            if (RecruitmentDb.query(db, "select id from hr_notification_task where tenant_id=? and application_id=? and event_type=? and payload->>'shareId'=? and recipient_id=? and state in ('pending','running','retry_wait')", RecruitmentDb.scope + listOf(ResumeShareRules.EVENT, id.toString(), recipient)).isNotEmpty()) JobRules.fail("该接收人已有待发送或发送中的任务", 409)
            member(RecruitmentDb.Actor(recipient, "", "employee")); directory.validate(listOf(recipient)); link(row)
            val taskId = RecruitmentDb.id()
            RecruitmentDb.insert(db, "hr_notification_task", mapOf("applicationRecordId" to source.app["id"].toString().toLong(), "eventType" to ResumeShareRules.EVENT, "recipientKind" to "employee", "recipientId" to recipient, "channel" to "wecom", "state" to "pending", "availableAt" to RecruitmentDb.now(), "dedupeKey" to dedupe,
                "payload" to RecruitmentDb.encode(payload + mapOf("resendOf" to noticeId.toString(), "text" to "您收到一份联系方式已脱敏的简历快照，请在原有效期内查看。重发编号：$taskId"))), actor, taskId)
            audit(db, id, "resend", actor)
            summary(row, db)
        }
    }
    fun revoke(input: Map<String, Any?>, actor: RecruitmentDb.Actor): Map<String, Any?> {
        JobRules.rejectUnknown(input, setOf("id")); member(actor); requireReady()
        return RecruitmentDb.tx { db ->
            val id = JobRules.positiveId(input["id"], "分享ID"); val row = RecruitmentDb.row(db, "hr_resume_share", id, COLUMNS, true)
            if (row["founder"].toString() != actor.id.toString()) JobRules.fail("仅分享创建人可撤销", 403)
            if (row["revokedAt"] == null) {
                RecruitmentDb.update(db, "hr_resume_share", id, mapOf("revokedAt" to RecruitmentDb.now()), actor)
                RecruitmentDb.updateWhere(db, "hr_notification_task", mapOf("state" to "cancelled", "leaseUntil" to null), "event_type=? and payload->>'shareId'=? and state in ('pending','retry_wait','blocked','failed','running')", listOf(ResumeShareRules.EVENT, id.toString()), actor)
                audit(db, id, "revoke", actor)
            }
            summary(RecruitmentDb.row(db, "hr_resume_share", id, COLUMNS), db)
        }
    }
    private fun audit(db: AnylineService<*>, id: Long, operation: String, actor: RecruitmentDb.Actor) { RecruitmentDb.insert(db, "hr_audit", mapOf("entityType" to "resume_share", "entityId" to id, "operation" to operation, "reason" to "", "metadata" to "{}"), actor) }
    fun read(raw: String): Map<String, Any?>? {
        if (!enabled() || !ResumeShareRules.validToken(raw) || !ready()) return null
        return RecruitmentDb.query("select id,snapshot_html,found_time,expires_at,revoked_at from hr_resume_share where tenant_id=? and application_id=? and token_hash=?", RecruitmentDb.scope + ResumeShareRules.hash(raw)).singleOrNull()?.takeIf { ResumeShareRules.active(it) }
    }
    fun delivery(task: Map<String, Any?>): Map<String, Any?> {
        requireReady()
        if (task["channel"] != "wecom" || task["recipientKind"] != "employee") JobRules.fail("分享发送渠道无效", 403)
        val id = JobRules.positiveId(RecruitmentDb.jsonMap(task["payload"])["shareId"], "分享ID")
        val row = RecruitmentDb.row(RecruitmentDb.db(), "hr_resume_share", id, COLUMNS)
        if (!ResumeShareRules.active(row) || row["applicationRecordId"].toString() != task["applicationRecordId"].toString()) JobRules.fail("分享已失效", 403)
        val founder = RecruitmentDb.Actor(JobRules.positiveId(row["founder"], "分享创建人ID"), "", "employee")
        member(founder); member(RecruitmentDb.Actor(JobRules.positiveId(task["recipientId"], "接收人ID"), "", "employee"))
        val menu = if (row["sourceKind"] in setOf("proposal", "appointment")) "interviewTaskList" else row["sourceKind"].toString()
        if (!HrAccess.hasButton(founder, menu, "shareResume")) JobRules.fail("创建人分享权限已失效", 403)
        return task + ("payload" to RecruitmentDb.encode(RecruitmentDb.jsonMap(task["payload"]) + ("resumeShareUrl" to link(row))))
    }
}

/** Testable validation seam; production only resolves the platform's internal member links. */
interface ResumeShareDirectory {
    fun available(employee: Long): Boolean
    fun validate(employees: List<Long>)
}

@Component
class PlatformResumeShareDirectory(private val wecom: PlatformWecom) : ResumeShareDirectory {
    override fun available(employee: Long): Boolean {
        val app = wecom.requireApi("")
        return try { wecom.member(app, employee); true }
            catch (e: ZZException) { if (e.code != 503) throw e; false }
    }
    override fun validate(employees: List<Long>) { val app = wecom.requireApi(""); employees.forEach { wecom.member(app, it) } }
}
