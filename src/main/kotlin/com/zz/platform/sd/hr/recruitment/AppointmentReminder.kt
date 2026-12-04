package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import java.security.MessageDigest
import java.time.LocalDateTime

@Dataset(type = DatasetType.BEAN, applicationId = "hr", modelId = "appointmentReminder", datasetIds = ["preview", "send"])
@Component
class AppointmentReminderDataset : BeanDataset() {
    private fun actor(context: Context): RecruitmentDb.Actor {
        if (context.zzUrl.menuId != "appointmentList" || context.zzUrl.buttonId != "remind") {
            JobRules.fail("面试催办入口无效", 403)
        }
        return RecruitmentAccess.admin(context)
    }

    fun preview(context: Context): Any =
        mapOf("data" to AppointmentReminder.preview(context.getParam("appointmentReminder", "preview").orEmpty(), actor(context)))

    fun send(context: Context): Any =
        mapOf("data" to AppointmentReminder.send(context.getParam("appointmentReminder", "send").orEmpty(), actor(context)))
}

internal object AppointmentReminder {
    const val EVENT = "appointment_reminder"
    const val MAX_TEXT = 240
    private const val TITLE = "面试安排催办"
    private val requestFormat = Regex("[A-Za-z0-9-]{16,64}")

    data class Recipient(val id: Long, val name: String)
    data class Step(val code: String, val label: String, val text: String, val recipients: List<Recipient>)
    private data class Schedule(val kind: String, val row: Map<String, Any?>, val application: Map<String, Any?>) {
        val id = JobRules.positiveId(row["id"])
        val revision = row["revision"].toString()
        val applicationId = JobRules.positiveId(application["id"])

        fun token(step: Step): String {
            val material = "$kind:$id:$revision:${application["revision"]}:${step.code}:" +
                step.recipients.map { it.id }.sorted().joinToString(",")
            return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(material.toByteArray()))
        }
    }

    private fun numeric(value: Any?): Long? = value?.toString()?.toLongOrNull()?.takeIf { it > 0 }
    private fun name(value: Any?, fallback: String) = value?.toString()?.trim()?.takeIf(String::isNotEmpty) ?: fallback

    private fun load(db: AnylineService<*>, kind: String, id: Long, lock: Boolean = false): Schedule {
        val (table, columns) = when (kind) {
            "proposal" -> "hr_schedule_proposal" to "id,application_record_id,state,revision,source_revision,interviewer_id,expires_at"
            "appointment" -> "hr_appointment" to "id,application_record_id,state,revision,round_no,mode,end_at,expires_at"
            else -> JobRules.fail("面试记录类型无效", 400)
        }
        val initial = RecruitmentDb.row(db, table, id, columns)
        val app = RecruitmentDb.row(db, "hr_application", JobRules.positiveId(initial["applicationRecordId"]),
            "id,state,revision,archived,current_appointment_id,current_round_no,snapshot::text as snapshot", lock)
        if (app["archived"] == true) JobRules.fail("投递记录不存在", 404)
        val row = if (lock) RecruitmentDb.row(db, table, id, columns, true) else initial
        if (row["applicationRecordId"].toString() != app["id"].toString()) JobRules.fail("面试安排已变化，请刷新", 409)
        return Schedule(kind, row, app)
    }

    private fun employee(row: Map<String, Any?>, menu: String, button: String, idField: String = "employeeId"): Recipient? {
        val id = numeric(row[idField]) ?: return null
        val employeeName = name(row["employeeName"], "面试官")
        return if (HrAccess.hasButton(RecruitmentDb.Actor(id, employeeName, "employee"), menu, button)) {
            Recipient(id, employeeName)
        } else null
    }

    private fun proposalStep(db: AnylineService<*>, schedule: Schedule, now: LocalDateTime): Step? {
        val row = schedule.row
        if (row["state"] != "awaiting_interviewer" || row["sourceRevision"].toString() != schedule.application["revision"].toString() ||
            RecruitmentDb.instant(row["expiresAt"]) <= now) return null
        val id = numeric(row["interviewerId"]) ?: return null
        val person = RecruitmentDb.row(db, "hr_interviewer", id, "id,employee_id,employee_name")
        return Step("staff_time", "待面试官确认时间", "请确认本次面试可用时间。",
            listOfNotNull(employee(person, "interviewTaskList", "confirmSlots")))
    }

    private fun appointmentStep(db: AnylineService<*>, schedule: Schedule, now: LocalDateTime): Step? {
        val row = schedule.row
        val state = row["state"]
        if (row["mode"] != "human" || state !in setOf("proposed", "confirmed", "completed")) return null
        if (schedule.application["currentAppointmentId"]?.toString()?.let { it != schedule.id.toString() } == true) return null
        if (schedule.application["currentRoundNo"]?.toString()?.let { it != row["roundNo"].toString() } == true) return null
        if (state == "proposed") {
            if (RecruitmentDb.instant(row["expiresAt"]) <= now) return null
            val pending = RecruitmentDb.query(db, """
                select p.participant_id,i.employee_name from hr_appointment_participant p
                left join hr_interviewer i on i.tenant_id=p.tenant_id and i.application_id=p.application_id and i.employee_id=p.participant_id
                where p.tenant_id=? and p.application_id=? and p.appointment_id=? and p.confirmed=false
                  and p.kind='employee' and p.assignment_state='active'
            """.trimIndent(), RecruitmentDb.scope + schedule.id)
            return Step("appointment_confirm", "待面试官确认安排", "请确认本次面试安排。",
                pending.mapNotNull { employee(it, "interviewTaskList", "detail", "participantId") })
        }
        if (state == "confirmed" && RecruitmentDb.instant(row["endAt"]) > now) return null
        val summary = InterviewEvaluationSummary.detail(db, schedule.id)
        if (summary["state"] != "collecting") return null
        val pending = (summary["progress"] as? List<*>).orEmpty().mapNotNull { item ->
            (item as? Map<*, *>)?.takeIf { it["submitted"] == false }?.get("employeeId")?.toString()
        }.toSet()
        val people = com.zz.platform.sd.hr.interviewer.InterviewParticipantService.people(db, schedule.id)
        return Step("evaluation", "待面试官提交评价", "请填写并提交本场面试评价。", people.filter {
            it["assignmentState"] == "active" && it["participantId"].toString() in pending
        }.mapNotNull { employee(it, "interviewTaskList", "submit", "participantId") })
    }

    private fun pending(db: AnylineService<*>, schedule: Schedule): Step? {
        if (schedule.application["state"] in RecruitmentRules.terminal || schedule.application["state"] == "offer_accepted") return null
        val now = RecruitmentDb.now()
        val step = if (schedule.kind == "proposal") proposalStep(db, schedule, now) else appointmentStep(db, schedule, now)
        return step?.copy(recipients = step.recipients.distinctBy { it.id })?.takeIf { it.recipients.isNotEmpty() }
    }

    fun preview(input: Map<String, Any?>, actor: RecruitmentDb.Actor): Map<String, Any?> {
        HrAccess.requireEmployee(actor)
        JobRules.rejectUnknown(input, setOf("id", "kind"))
        val db = RecruitmentDb.db()
        val schedule = load(db, input["kind"].toString(), JobRules.positiveId(input["id"]))
        val step = pending(db, schedule) ?: JobRules.fail("当前环节没有可催办的办理人，请刷新面试安排", 409)
        val snapshot = RecruitmentDb.jsonMap(schedule.application["snapshot"])
        val subject = listOf(
            name(RecruitmentDb.jsonMap(snapshot["profile"])["name"], "").take(40),
            name(RecruitmentDb.jsonMap(snapshot["job"])["title"], "").take(40),
        ).filter(String::isNotEmpty).joinToString(" · ")
        val text = if (subject.isEmpty()) step.text else "$subject\n${step.text}"
        return mapOf("stage" to step.label, "text" to text, "token" to schedule.token(step),
            "recipients" to step.recipients.map { mapOf("name" to it.name) })
    }

    fun send(input: Map<String, Any?>, actor: RecruitmentDb.Actor): Map<String, Any?> {
        HrAccess.requireEmployee(actor)
        JobRules.rejectUnknown(input, setOf("id", "kind", "token", "requestKey", "text"))
        val text = RecruitmentRules.text(input, "text", MAX_TEXT, true)
        val request = RecruitmentRules.text(input, "requestKey", 64, true)
        if (!requestFormat.matches(request)) JobRules.fail("催办请求标识无效", 400)
        val token = RecruitmentRules.text(input, "token", 64, true)
        return RecruitmentDb.tx { db ->
            val schedule = load(db, input["kind"].toString(), JobRules.positiveId(input["id"]), true)
            val batch = "$EVENT:${schedule.kind}:${schedule.id}:${actor.id}:$request"
            val prior = RecruitmentDb.query(db, """
                select distinct recipient_id,payload->>'text' as reminder_text from hr_notification_task
                where tenant_id=? and application_id=? and application_record_id=? and event_type=? and dedupe_key like ?
            """.trimIndent(), RecruitmentDb.scope + listOf(schedule.applicationId, EVENT, "$batch:%"))
            if (prior.isNotEmpty()) {
                if (prior.any { it["reminderText"] != text }) JobRules.fail("本次催办已提交，请重新打开催办后再发送", 409)
                return@tx mapOf("recipientCount" to prior.size)
            }
            val step = pending(db, schedule)
            if (step == null || token != schedule.token(step)) JobRules.fail("催办环节或办理人已变化，请重新打开催办", 409)
            val payload = RecruitmentDb.encode(mapOf("title" to TITLE, "text" to text,
                "stage" to step.code, "stageLabel" to step.label, "kind" to schedule.kind, "recordId" to schedule.id.toString()))
            val binding = if (schedule.kind == "proposal")
                mapOf("proposalId" to schedule.id, "proposalRevision" to schedule.revision.toInt())
                else mapOf("appointmentId" to schedule.id, "appointmentRevision" to schedule.revision.toInt())
            for (recipient in step.recipients) for (channel in listOf("in_app", "wecom")) {
                RecruitmentDb.insert(db, "hr_notification_task", mapOf(
                    "applicationRecordId" to schedule.applicationId, "eventType" to EVENT,
                    "recipientKind" to "employee", "recipientId" to recipient.id, "channel" to channel,
                    "state" to "pending", "dedupeKey" to "$batch:${recipient.id}:$channel",
                    "payload" to payload, "availableAt" to RecruitmentDb.now(),
                ) + binding, actor)
            }
            mapOf("recipientCount" to step.recipients.size)
        }
    }

    /** Recheck the queued recipient immediately before making the reminder visible or sending it. */
    fun validate(db: AnylineService<*>, task: Map<String, Any?>): NotificationDelivery.Result? {
        val payload = RecruitmentDb.jsonMap(task["payload"])
        val kind = payload["kind"].toString()
        val recordId = if (kind == "proposal") task["proposalId"] else task["appointmentId"]
        val revision = if (kind == "proposal") task["proposalRevision"] else task["appointmentRevision"]
        val valid = try {
            val schedule = load(db, kind, JobRules.positiveId(recordId))
            val step = pending(db, schedule)
            recordId.toString() == payload["recordId"] && schedule.revision == revision.toString() &&
                schedule.applicationId.toString() == task["applicationRecordId"].toString() &&
                step != null && step.code == payload["stage"] && step.recipients.any {
                    task["recipientKind"] == "employee" && it.id.toString() == task["recipientId"].toString()
                }
        } catch (error: ZZException) {
            if (error.code !in setOf(400, 404, 409)) throw error
            false
        }
        return if (valid) null else NotificationDelivery.Result("cancelled", "STALE_APPOINTMENT_REMINDER", "催办环节或办理人已变化")
    }
}
