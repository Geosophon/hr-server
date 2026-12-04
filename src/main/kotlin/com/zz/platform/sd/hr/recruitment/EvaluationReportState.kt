package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.anyline.service.AnylineService

object EvaluationReportState {
    fun matches(call:Map<String,Any?>,appointment:Map<String,Any?>,app:Map<String,Any?>,evaluation:Map<String,Any?>?):Boolean {
        val revision=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(call["input"])["_context"])
        return appointment["mode"]=="human"&&appointment["state"] in setOf("confirmed","completed")&&
            call["sourceRevision"].toString()==appointment["revision"].toString()&&app["archived"]!=true&&
            app["state"] !in RecruitmentRules.terminal&&app["state"]!="offer_accepted"&&evaluation?.get("state")!="submitted"&&
            revision["applicationRevision"]?.toString()==app["revision"]?.toString()&&
            revision["evaluationId"]?.toString()==evaluation?.get("id")?.toString()&&
            revision["evaluationRevision"]?.toString()==evaluation?.get("revision")?.toString()
    }
    fun current(db:AnylineService<*>,call:Map<String,Any?>):Boolean {
        val id=JobRules.positiveId(call["sourceId"])
        val appointment=RecruitmentDb.query(db,"select id,application_record_id,mode,state,revision from hr_appointment where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+id).singleOrNull()?:return false
        val app=RecruitmentDb.row(db,"hr_application",JobRules.positiveId(appointment["applicationRecordId"]),"id,state,revision,archived")
        val evaluation=RecruitmentDb.query(db,"select id,state,revision from hr_evaluation where tenant_id=? and application_id=? and appointment_id=? and employee_id=?",RecruitmentDb.scope+listOf(id,JobRules.positiveId(call["founder"]))).singleOrNull()
        val assigned=RecruitmentDb.query(db,"select id from hr_appointment_participant where tenant_id=? and application_id=? and appointment_id=? and kind='employee' and assignment_state='active' and participant_id=?",RecruitmentDb.scope+listOf(id,JobRules.positiveId(call["founder"]))).isNotEmpty()
        return assigned&&matches(call,appointment,app,evaluation)
    }
}
