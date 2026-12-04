package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.interviewer.InterviewParticipantService
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService

/** Employee-only invitation tasks and historical receipts. No candidate channel is ever enqueued. */
object ParticipantNotifications {
    const val PREFIX="interview_participant_"
    fun enqueue(db:AnylineService<*>,v:Map<String,Any?>,event:String,recipients:List<Long>,actor:RecruitmentDb.Actor,blocked:Boolean=false) {
        val a=RecruitmentDb.row(db,"hr_appointment",JobRules.positiveId(v["appointmentId"]),"id,application_record_id,start_at,end_at,round_no")
        val snapshot=RecruitmentDb.jsonMap(RecruitmentDb.row(db,"hr_application",JobRules.positiveId(a["applicationRecordId"]),"id,snapshot::text as snapshot")["snapshot"])
        val subject=if(v["kind"]=="transfer")"面试转交"else"添加面试官"
        val title=subject+when(event){"invited"->"待确认";"accepted"->"已接受";"changed"->"已确认生效";"declined"->"已拒绝";"withdrawn"->"已撤回";else->"已失效"}
        val text="${RecruitmentDb.jsonMap(snapshot["profile"])["name"].orEmpty()} · ${RecruitmentDb.jsonMap(snapshot["job"])["title"].orEmpty()} · ${InterviewFlow.name(a["roundNo"].toString().toInt())}；请登录查看确定时间及处理记录。"
        for(person in recipients.distinct())for(channel in listOf("in_app","wecom")) {
            val key="$PREFIX${v["id"]}:$event:$person:$channel"
            if(RecruitmentDb.query(db,"select id from hr_notification_task where tenant_id=? and application_id=? and dedupe_key=?",RecruitmentDb.scope+key).isNotEmpty())continue
            RecruitmentDb.insert(db,"hr_notification_task",mapOf("applicationRecordId" to JobRules.positiveId(v["applicationRecordId"]),"eventType" to PREFIX+event,"recipientKind" to "employee","recipientId" to person,"channel" to channel,"state" to if(blocked)"blocked"else"pending","errorCode" to if(blocked)"ARRANGER_UNAVAILABLE"else null,"errorMessage" to if(blocked)"原安排HR无法定位或权限失效，请核实后补发，未扩大通知范围"else null,"dedupeKey" to key,"availableAt" to RecruitmentDb.now(),"payload" to RecruitmentDb.encode(mapOf("title" to title,"text" to text,"invitationId" to v["id"],"appointmentId" to a["id"],"kind" to v["kind"],"senderId" to v["senderId"],"recipientId" to v["recipientId"]))),actor)
        }
    }
    fun changed(db:AnylineService<*>,appointment:Map<String,Any?>,v:Map<String,Any?>,actor:RecruitmentDb.Actor) {
        val organizer=appointment["organizerEmployeeId"]?.toString()?.toLongOrNull()
            ?:appointment["proposalId"]?.let{RecruitmentDb.row(db,"hr_schedule_proposal",JobRules.positiveId(it),"id,founder")["founder"]?.toString()?.toLongOrNull()}
        val owner=organizer?.takeIf{it>0}
        val permitted=owner!=null&&HrAccess.hasButton(RecruitmentDb.Actor(owner,"原安排HR","employee"),"appointmentList","detail")
        enqueue(db,v,"changed",listOf(owner?:0L),actor,!permitted)
    }
    fun validate(db:AnylineService<*>,task:Map<String,Any?>):NotificationDelivery.Result? {
        if(task["recipientKind"]!="employee"||task["channel"] !in setOf("in_app","wecom"))return NotificationDelivery.Result("blocked","INVALID_PARTICIPANT_RECIPIENT","面试人员通知仅供内部员工")
        val id=task["recipientId"].toString().toLongOrNull()?:0L
        if(id<=0)return NotificationDelivery.Result("blocked","ARRANGER_UNAVAILABLE","原安排HR待核实")
        val isHr=task["eventType"]==PREFIX+"changed"
        if(!HrAccess.hasButton(RecruitmentDb.Actor(id,"通知接收人","employee"),if(isHr)"appointmentList"else"interviewTaskList","detail"))return NotificationDelivery.Result("blocked","PARTICIPANT_RECIPIENT_UNAUTHORIZED","接收人权限或账号已失效")
        if(task["eventType"]==PREFIX+"invited") {
            val v=RecruitmentDb.row(db,InterviewParticipantService.TABLE,JobRules.positiveId(RecruitmentDb.jsonMap(task["payload"])["invitationId"]),InterviewParticipantService.COLS)
            val a=RecruitmentDb.row(db,"hr_appointment",JobRules.positiveId(v["appointmentId"]),"id,state,mode,start_at,evaluation_frozen_at")
            if(v["state"]!="pending"||v["recipientId"].toString()!=id.toString()||!com.zz.platform.sd.hr.interviewer.InterviewParticipantRules.mutable(a)||!InterviewParticipantService.active(db,JobRules.positiveId(a["id"]),JobRules.positiveId(v["senderId"])))return NotificationDelivery.Result("cancelled","STALE_PARTICIPANT_INVITATION","邀请已处理或失效")
        }
        return null
    }
    private fun Any?.orEmpty():String=this?.toString() ?: ""
}
