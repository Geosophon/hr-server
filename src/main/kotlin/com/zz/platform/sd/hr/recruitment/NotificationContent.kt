package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.interviewer.InterviewParticipantService
import org.anyline.service.AnylineService
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Shared notification layout. Resolve only the event's own records, never a later interview. */
internal object NotificationContent {
    private fun value(value:Any?):String = value?.toString()?.trim()?.takeUnless{it.isEmpty()||it=="null"}.orEmpty()
    private fun line(value:Any?):String = value(value).replace(Regex("\\s+")," ")
    private fun id(value:Any?):Long? = value?.toString()?.toLongOrNull()?.takeIf{it>0}
    private fun time(value:Any?):String = if(value(value).isEmpty())"" else
        RecruitmentDb.instant(value).atOffset(ZoneOffset.UTC).atZoneSameInstant(ZoneId.of("Asia/Shanghai"))
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))

    fun details(candidate:Any?,employees:List<Any?> = emptyList(),appointment:Map<String,Any?> = emptyMap(),
                options:List<Map<String,Any?>> = emptyList(),meetingUrl:Any? = null,recommendation:Any? = null):Map<String,Any?> {
        val people=(listOf(line(candidate))+employees.map{line(it)}).filter{it.isNotEmpty()}.distinct()
        val ranges=(if(value(appointment["startAt"]).isNotEmpty()||value(appointment["endAt"]).isNotEmpty())listOf(appointment)else options)
            .map{listOf(time(it["startAt"]),time(it["endAt"])).filter{it.isNotEmpty()}.joinToString(" - ")}.filter{it.isNotEmpty()}.distinct()
        val mode=when(appointment["meetingMode"]){"offline"->"线下";"manual","auto","online"->"线上";else->if(appointment["mode"]=="digital"||value(meetingUrl).isNotEmpty())"线上" else ""}
        val place=if(mode=="线下")line(appointment["meetingAddress"])else line(meetingUrl)
        val conclusion=when(recommendation) {
            "hire","pass"->"通过"
            "reject"->"拒绝"
            "reserve"->"储备"
            "next_round"->"下一轮面试"
            else->""
        }
        return mapOf("conclusion" to conclusion,"people" to people.joinToString("、"),"time" to ranges.joinToString("；"),"mode" to mode,"place" to place)
    }

    fun text(description:Any?,details:Map<String,Any?>):String = buildList {
        line(description).takeIf{it.isNotEmpty()}?.let{add(it)}
        for((key,label) in listOf("job" to "投递职位","conclusion" to "结论","people" to "人员","time" to "时间","mode" to "方式","place" to "地点"))
            line(details[key]).takeIf{it.isNotEmpty()}?.let{add("$label：$it")}
    }.joinToString("\n")

    fun text(payload:Map<String,Any?>,description:Any?=payload["noticeDescription"]?:payload["text"]):String =
        if(payload.containsKey("noticeDetails"))text(description,RecruitmentDb.jsonMap(payload["noticeDetails"]))else value(description)

    fun enrich(db:AnylineService<*>,task:Map<String,Any?>):Map<String,Any?> {
        val payload=RecruitmentDb.jsonMap(task["payload"])
        val event=task["eventType"]
        if(payload.containsKey("noticeDetails")&&(event!=InterviewNotifications.EVALUATED||RecruitmentDb.jsonMap(payload["noticeDetails"]).containsKey("conclusion")))return task
        val appId=id(task["applicationRecordId"])?:return task
        val app=RecruitmentDb.row(db,"hr_application",appId,"id,snapshot::text as snapshot")
        val snapshot=RecruitmentDb.jsonMap(app["snapshot"])
        var appointmentId=id(task["appointmentId"])?:id(payload["appointmentId"])
        var proposalId=id(task["proposalId"])
        var recommendation:Any?=null
        if(event in InterviewNotifications.events) {
            if(event==InterviewNotifications.EVALUATED){
                val evaluation=RecruitmentDb.row(db,"hr_evaluation",requireNotNull(id(payload["sourceId"])),"id,application_record_id,appointment_id,recommendation")
                check(evaluation["applicationRecordId"].toString()==appId.toString())
                appointmentId=id(evaluation["appointmentId"])
                recommendation=evaluation["recommendation"]
            }
            else proposalId=id(payload["sourceId"])
        }
        if(event==EvaluationCopies.EVENT)appointmentId=RecruitmentDb.query(db,
            "select e.appointment_id from hr_evaluation_copy c join hr_evaluation e on e.id=c.evaluation_id and e.tenant_id=c.tenant_id and e.application_id=c.application_id where c.tenant_id=? and c.application_id=? and c.id=?",
            RecruitmentDb.scope+requireNotNull(id(payload["copyId"]))).singleOrNull()?.get("appointmentId").let{ id(it) }
        val proposal=proposalId?.let{RecruitmentDb.row(db,"hr_schedule_proposal",it,"id,application_record_id,mode,final_appointment_id,chosen_option_id,interviewer_id")}.orEmpty()
        if(appointmentId==null)appointmentId=id(proposal["finalAppointmentId"])
        val appointment=appointmentId?.let{RecruitmentDb.row(db,"hr_appointment",it,"id,application_record_id,start_at,end_at,mode,meeting_mode,meeting_address")}.orEmpty()
        // A malformed cross-application reference must not expose another candidate's arrangement.
        check(listOf(proposal,appointment).all{it.isEmpty()||it["applicationRecordId"].toString()==appId.toString()})
        val options=if(appointment.isEmpty()&&proposalId!=null)RecruitmentDb.query(db,
            "select start_at,end_at from hr_schedule_option where tenant_id=? and application_id=? and proposal_id=? and staff_state in ('offered','accepted')"+
                (if(proposal["chosenOptionId"]!=null)" and id=?"else"")+" order by start_at,id",
            RecruitmentDb.scope+listOfNotNull(proposalId,proposal["chosenOptionId"]))else emptyList()
        val employees=if(task["recipientKind"]!="employee"||payload["meetingTaskId"]!=null)emptyList()else if(appointmentId!=null)
            InterviewParticipantService.people(db,appointmentId).filter{it["assignmentState"]=="active"}.map{it["employeeName"]}
        else id(proposal["interviewerId"])?.let{listOf(RecruitmentDb.row(db,"hr_interviewer",it,"id,employee_name")["employeeName"])}.orEmpty()
        // Only use a meeting entry already released by the existing dispatch/recipient rules.
        val details=details(RecruitmentDb.jsonMap(snapshot["profile"])["name"],employees,appointment.ifEmpty{proposal},options,payload["meetingUrl"],recommendation)
        val description=if(payload["meetingTaskId"]!=null)payload["message"]?.toString()?.lineSequence()?.firstOrNull()
            ?:"面试会议已准备，请按时参加。"else payload["noticeDescription"]?:payload["text"]
        return task+("payload" to RecruitmentDb.encode(payload+mapOf("noticeDescription" to line(description),"noticeDetails" to details,"text" to text(description,details))))
    }
}
