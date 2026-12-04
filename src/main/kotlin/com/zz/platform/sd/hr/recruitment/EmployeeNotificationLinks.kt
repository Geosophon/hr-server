package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import java.net.URI

/** Public HR deployment and identity-provider callbacks are distinct addresses. */
internal object EmployeeNotificationLinks {
    fun entry(configuredBase:String,callback:String):String {
        val configured=configuredBase.trim()
        val value=if(configured.isNotEmpty())configured else callback
        val uri=try{URI(value)}catch(_:Exception){JobRules.fail("HR通知入口无效",503)}
        if(uri.scheme!="https"||uri.host==null||uri.userInfo!=null||uri.query!=null||uri.rawPath.orEmpty().split('/').any{it.startsWith("sso",ignoreCase=true)}||
            (if(configured.isNotEmpty())uri.rawFragment!=null else uri.rawFragment!="/login/wecom"))
            JobRules.fail("请配置本环境HR管理端的hr.notify.employee-base-url，不能使用平台SSO登录地址",503)
        return value.substringBefore('#').trimEnd('/')+"/#/login/wecom"
    }
    fun taskList(loginEntry:String)=entry("",loginEntry).substringBefore('#')+"#/my-interview/tasks"
    fun appointments(loginEntry:String)=entry("",loginEntry).substringBefore('#')+"#/recruitment/appointments"
    fun link(task:Map<String,Any?>,loginEntry:String):String {
        if(task["eventType"]==ResumeShareRules.EVENT) {
            val value=RecruitmentDb.jsonMap(task["payload"])["resumeShareUrl"]?.toString().orEmpty()
            val prefix=ResumeShareRules.base(org.noear.solon.Solon.cfg().get("hr.resume-share.public-base-url").orEmpty())+"/resume-shares/"
            if(!value.startsWith(prefix)||!ResumeShareRules.validToken(value.removePrefix(prefix)))JobRules.fail("简历分享地址无效",503)
            return value
        }
        val base=entry("",loginEntry).substringBefore('#')
        if(task["eventType"]==AppointmentReminder.EVENT)return base+"#/my-interview/tasks"
        if(task["eventType"]==com.zz.platform.sd.hr.digest.AiDigestRules.EVENT)return base+"#/ai-digests/${JobRules.positiveId(RecruitmentDb.jsonMap(task["payload"])["digestId"])}"
        if(task["eventType"]==MeetingArrangementDispatch.EVENT&&RecruitmentDb.jsonMap(task["payload"])["arrangementRole"]=="cc")return base+"#/meeting-copies/${JobRules.positiveId(RecruitmentDb.jsonMap(task["payload"])["arrangementSendId"])}"
        if(task["eventType"]==MeetingArrangementDispatch.EVENT&&RecruitmentDb.jsonMap(task["payload"])["arrangementRole"]=="hr_reminder")return base+"#/recruitment/appointments?recordId=${JobRules.positiveId(task["appointmentId"])}"
        if(task["eventType"].toString().startsWith(ParticipantNotifications.PREFIX)) {
            val payload=RecruitmentDb.jsonMap(task["payload"])
            return if(task["eventType"]==ParticipantNotifications.PREFIX+"changed")base+"#/recruitment/appointments?recordId=${JobRules.positiveId(payload["appointmentId"])}"else base+"#/my-interview/tasks?invitationId=${JobRules.positiveId(payload["invitationId"])}"
        }
        return base+when(task["eventType"]) {
            EvaluationCopies.EVENT->"#/evaluation-copies/${JobRules.positiveId(RecruitmentDb.jsonMap(task["payload"])["copyId"])}"
            InterviewNotifications.STAFF_CONFIRMED,InterviewNotifications.FEEDBACK,InterviewNotifications.BOOKED->"#/recruitment/appointments"
            InterviewNotifications.EVALUATED,InterviewInterestNotifications.EVENT->"#/recruitment/applications?recordId=${JobRules.positiveId(task["applicationRecordId"])}"
            MeetingArrangementDispatch.EVENT,"proposal_staff","invitation","confirmed","meeting_ready","reminder_1440","reminder_60","reminder_10"->"#/my-interview/tasks"
            else->"#/dashboard"
        }
    }
}
