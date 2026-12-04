package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.anyline.service.AnylineService

/** Retire provider receipts too: CREATE can succeed before GET has populated the appointment. */
internal object RescheduleCleanup {
    fun cancelMeetings(db:AnylineService<*>,appointment:Map<String,Any?>,actor:RecruitmentDb.Actor) {
        val id=JobRules.positiveId(appointment["id"])
        MeetingArrangementDispatch.cancelCopies(db,id,actor)
        if(appointment["meetingProvider"]=="livekit"||org.noear.solon.Solon.cfg().getBool("hr.livekit.enabled",false))RtcMeetingService.cancel(db,id)
        val receipts=RecruitmentDb.query(db,"select appointment_revision,external_meeting_id from hr_meeting_task where tenant_id=? and application_id=? and appointment_id=? and operation='create' and external_meeting_id is not null order by found_time,id",RecruitmentDb.scope+id)
        val known=receipts.associate{it["externalMeetingId"].toString() to it["appointmentRevision"].toString().toInt()}.toMutableMap()
        appointment["externalMeetingId"]?.toString()?.takeIf{it.isNotBlank()}?.let{known.putIfAbsent(it,appointment["revision"].toString().toInt())}
        known.forEach{(external,revision)->TencentMeetings.enqueueCancel(db,id,revision,external,actor)}
        RecruitmentDb.updateWhere(db,"hr_meeting_task",mapOf("sendState" to "cancelled"),"appointment_id=? and operation='create'",listOf(id),actor)
        RecruitmentDb.updateWhere(db,"hr_meeting_task",mapOf("state" to "cancelled"),"appointment_id=? and operation='create' and state in ('pending','blocked','failed')",listOf(id),actor)
    }

    /** Management-only summary, after the current appointment has passed its normal access check. */
    fun previous(db:AnylineService<*>,appointment:Map<String,Any?>):Map<String,Any?>? {
        val parent=appointment["parentAppointmentId"]?.let{JobRules.positiveId(it)}?:return null
        val old=RecruitmentDb.query(db,"select id,state,meeting_mode,meeting_url from hr_appointment where tenant_id=? and application_id=? and id=? and application_record_id=? and round_no=?",RecruitmentDb.scope+listOf(parent,JobRules.positiveId(appointment["applicationRecordId"]),appointment["roundNo"])).singleOrNull()?:return null
        if(old["state"] !in setOf("replaced","cancelled"))return null
        val tasks=RecruitmentDb.query(db,"select operation,state,external_meeting_id from hr_meeting_task where tenant_id=? and application_id=? and appointment_id=?",RecruitmentDb.scope+parent)
        val cancellations=tasks.filter{it["operation"]=="cancel"}
        val unresolved=tasks.any{it["operation"]=="create"&&it["state"] in setOf("running","unknown")&&it["externalMeetingId"]==null}
        val calendar=CalendarSync.info(db,parent)
        val manual=old["meetingMode"]=="manual"&&old["meetingUrl"]!=null
        return mapOf("appointmentId" to parent.toString(),"state" to old["state"],"meetingState" to when {
            manual->"manual"
            unresolved||cancellations.any{it["state"]=="unknown"}->"unknown"
            cancellations.any{it["state"] in setOf("blocked","failed")}->"needs_attention"
            cancellations.any{it["state"] in setOf("pending","running")}->"pending"
            cancellations.isNotEmpty()&&cancellations.all{it["state"]=="ready"}->"cancelled"
            cancellations.isNotEmpty()||tasks.any{it["externalMeetingId"]!=null}->"needs_attention"
            else->"not_created"
        },"calendarState" to when {
            calendar==null->"not_created"
            calendar["action"]!="cancel"->"needs_attention"
            else->calendar["state"]
        })
    }
}
