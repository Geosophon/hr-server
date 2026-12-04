package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService

/** Notify the operators of this screening cycle, rather than every recruiter. */
internal object InterviewInterestNotifications {
    const val EVENT="interview_interest_expressed"

    fun recipients(events:List<Map<String,Any?>>,cycle:Long):List<Long> {
        val current=events.singleOrNull{it["id"].toString()==cycle.toString()}?:return emptyList()
        if(current["eventType"]!="human_screen"||RecruitmentDb.jsonMap(current["payload"])["decision"]!="pass")return emptyList()
        val start=events.filter{it["eventType"] in InterviewInterestRules.resetEvents&&JobRules.positiveId(it["id"])<cycle}
            .maxByOrNull{JobRules.positiveId(it["id"])}
        return listOfNotNull(current,start?.takeIf{it["eventType"] in setOf("screen_requested","recommended_job_selected")})
            .filter{it["actorType"]=="employee"}.mapNotNull{it["founder"]?.toString()?.toLongOrNull()?.takeIf{id->id>0}}.distinct()
    }

    private fun recipients(db:AnylineService<*>,appId:Long,cycle:Long):List<Long> = recipients(RecruitmentDb.query(db,
        "select id,event_type,founder,actor_type,payload::text as payload from hr_application_event where tenant_id=? and application_id=? and application_record_id=? and id<=? and (id=? or event_type in ('screen_requested','recommended_job_selected','offline_withdrawn')) order by id desc limit 2",
        RecruitmentDb.scope+listOf(appId,cycle,cycle)),cycle)

    private fun authorized(id:Long):Boolean {
        val actor=RecruitmentDb.Actor(id,"","employee")
        return HrAccess.member(actor)&&HrAccess.hasButton(actor,"applicationList","detail")
    }

    fun payload(snapshot:Map<String,Any?>,employeeName:String):Map<String,Any?> {
        fun name(value:Any?,fallback:String)=value?.toString()?.trim()?.replace(Regex("\\s+")," ")?.takeIf{it.isNotEmpty()}?:fallback
        val candidate=name(RecruitmentDb.jsonMap(snapshot["profile"])["name"],"该候选人")
        val employee=name(employeeName,"该面试官")
        val description="面试官${employee}希望面试候选人${candidate}，请跟进面试安排。"
        val details=mapOf("job" to name(RecruitmentDb.jsonMap(snapshot["job"])["title"],""))
        return mapOf("title" to "收到新的面试意愿","noticeDescription" to description,"noticeDetails" to details,"text" to NotificationContent.text(description,details))
    }

    fun enqueue(db:AnylineService<*>,app:Map<String,Any?>,cycle:Long,interestId:Long,revision:Int,actor:RecruitmentDb.Actor) {
        val appId=JobRules.positiveId(app["id"])
        val content=payload(RecruitmentDb.jsonMap(app["snapshot"]),actor.name)+mapOf("interestId" to interestId.toString(),"interestRevision" to revision,"screeningEventId" to cycle.toString())
        for(person in recipients(db,appId,cycle).filter(::authorized))RecruitmentDb.insert(db,"hr_notification_task",mapOf(
            "applicationRecordId" to appId,"eventType" to EVENT,"recipientKind" to "employee","recipientId" to person,"channel" to "wecom","state" to "pending",
            "dedupeKey" to "$EVENT:$interestId:$revision:$person:wecom","availableAt" to RecruitmentDb.now(),"payload" to RecruitmentDb.encode(content)),actor)
    }

    fun validate(db:AnylineService<*>,task:Map<String,Any?>):NotificationDelivery.Result? {
        val appId=JobRules.positiveId(task["applicationRecordId"])
        val app=InterviewInterests.app(appId,db)
        val payload=RecruitmentDb.jsonMap(task["payload"])
        val cycle=JobRules.positiveId(payload["screeningEventId"])
        if(InterviewInterests.cycle(app,db)!=cycle)return NotificationDelivery.Result("cancelled","STALE_INTERVIEW_INTEREST","投递或初筛批次已变化")
        val interest=RecruitmentDb.query(db,"select employee_id from hr_interview_interest where tenant_id=? and application_id=? and id=? and application_record_id=? and screening_event_id=? and revision=? and interested=true",
            RecruitmentDb.scope+listOf(JobRules.positiveId(payload["interestId"]),appId,cycle,JobRules.positiveId(payload["interestRevision"]))).singleOrNull()
        if(interest==null||!HrAccess.platformRole(RecruitmentDb.Actor(JobRules.positiveId(interest["employeeId"]),"","employee"),HrAccess.INTERVIEWER))
            return NotificationDelivery.Result("cancelled","STALE_INTERVIEW_INTEREST","面试意愿已取消、更新或面试官已失效")
        val person=JobRules.positiveId(task["recipientId"])
        if(task["channel"]!="wecom"||task["recipientKind"]!="employee"||person !in recipients(db,appId,cycle)||!authorized(person))
            return NotificationDelivery.Result("blocked","INTEREST_RECIPIENT_UNAUTHORIZED","初筛操作人或当前接收权限无效")
        return null
    }
}
