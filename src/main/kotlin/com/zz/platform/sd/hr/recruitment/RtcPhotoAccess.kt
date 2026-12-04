package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.security.HrAccess
import com.zz.platform.sd.hr.job.JobRules
import org.anyline.service.AnylineService

object RtcPhotoAccess {
    fun read(asset:Map<String,Any?>,actor:RecruitmentDb.Actor) {
        if(actor.type!="employee"||!HrAccess.member(actor))JobRules.fail("无权读取面试照片",403)
        val sid=RecruitmentDb.jsonMap(asset["uploadContext"])["rtcSessionId"]?:JobRules.fail("照片归属无效",403)
        val db=RecruitmentDb.db();val s=RecruitmentDb.row(db,"hr_rtc_session",JobRules.positiveId(sid),"id,appointment_id,host_id,expires_at")
        if(RecruitmentDb.instant(s["expiresAt"])<RecruitmentDb.now())JobRules.fail("照片已过保留期限",410)
        if(RecruitmentDb.query(db,"select id from hr_appointment_participant where tenant_id=? and application_id=? and appointment_id=? and kind='employee' and participant_id=? and assignment_state='transferred'",RecruitmentDb.scope+listOf(JobRules.positiveId(s["appointmentId"]),actor.id)).isNotEmpty())JobRules.fail("面试已转交，无权读取照片",403)
        if(!HrAccess.root(actor)){
            val roles=RecruitmentDb.query(com.zz.platform.sd.core.db.getSysDb(),"select role_id from zz_user_role where user_id=? and tenant_id=? and application_id=?",listOf(actor.id)+RecruitmentDb.scope).map{it["roleId"].toString()}
            val auth=org.noear.solon.Solon.context().getBean(com.zz.platform.sd.auth.repo.AuthRepo::class.java)
            if(listOf("meetingList","appointmentList","interviewTaskList").none{auth.verify(RecruitmentDb.scope[0].toString(),"hr",roles,actor.id,it,"rtcPhotoTicket")})JobRules.fail("照片查看授权已失效",403)
            if(s["hostId"].toString()!=actor.id.toString()&&RecruitmentDb.query(db,"select p.id from hr_appointment_participant p join hr_interviewer i on i.employee_id=p.participant_id and i.tenant_id=p.tenant_id and i.application_id=p.application_id where p.tenant_id=? and p.application_id=? and p.appointment_id=? and p.kind='employee' and p.assignment_state='active' and p.participant_id=?",RecruitmentDb.scope+listOf(JobRules.positiveId(s["appointmentId"]),actor.id)).isEmpty())JobRules.fail("无权读取本场面试照片",403)
        }
    }
    fun upload(db:AnylineService<*>,permit:Map<String,Any?>,info:Map<String,Any?>) {
        val s=RecruitmentDb.row(db,"hr_rtc_session",JobRules.positiveId(info["rtcSessionId"]),RtcMeetingService.SESSION,true)
        val a=RecruitmentDb.row(db,"hr_appointment",JobRules.positiveId(s["appointmentId"]),"id,candidate_id,state,mode,meeting_provider")
        RtcRules.readyAppointment(a)
        if(!org.noear.solon.Solon.cfg().getBool("hr.livekit.capture-enabled",true))JobRules.fail("本场采集已暂停",409)
        val count=RecruitmentDb.query(db,"select count(*) as n from hr_rtc_capture_task where session_id=? and state='saved'",listOf(JobRules.positiveId(s["id"]))).first()["n"].toString().toInt()
        RtcRules.captureAllowed(JobRules.positiveId(permit["candidateId"]),a["candidateId"],s["state"],count,3)
        val p=RecruitmentDb.query(db,"select state,device_generation,accepted_policy_id from hr_rtc_participant where session_id=? and participant_kind='candidate' and participant_id=?",listOf(JobRules.positiveId(s["id"]),JobRules.positiveId(permit["candidateId"]))).singleOrNull()?:JobRules.fail("采集参与者无效",403)
        if(p["state"]!="admitted"||p["deviceGeneration"]!=info["deviceGeneration"]||p["acceptedPolicyId"]!=s["policyId"])JobRules.fail("采集授权已撤销",403)
        val task=RecruitmentDb.row(db,"hr_rtc_capture_task",JobRules.positiveId(info["captureTaskId"]),"id,session_id,state,due_at,expires_at,device_generation",true)
        if(task["sessionId"]!=s["id"]||task["state"]!="pending"||task["deviceGeneration"]!=p["deviceGeneration"]||RecruitmentDb.instant(task["expiresAt"])<RecruitmentDb.now()||RecruitmentDb.instant(task["dueAt"])>RecruitmentDb.now())JobRules.fail("采集任务已失效或已保存",409)
    }
}
