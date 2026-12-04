package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import java.time.*

@Component
class AvailableSlotService(private val interviewers:InterviewerService,private val jobScopes:InterviewerJobService){
    fun quota(db:AnylineService<*>,employeeId:Long,from:LocalDateTime,to:LocalDateTime,exclude:Long?=null):Map<LocalDate,Int> {
        val rows=RecruitmentDb.query(db,"select a.start_at from hr_appointment a join hr_appointment_participant p on p.appointment_id=a.id and p.tenant_id=a.tenant_id and p.application_id=a.application_id where a.tenant_id=? and a.application_id=? and p.kind='employee' and p.assignment_state='active' and p.participant_id=? and a.start_at>=? and a.start_at<? and a.mode='human' and (a.state in ('confirmed','completed','no_show') or a.state='proposed' and a.expires_at>?) and a.id<>?",RecruitmentDb.scope+listOf(employeeId,from,to,RecruitmentDb.now(),exclude?:0L))
        return rows.groupingBy{ScheduleMath.week(RecruitmentDb.instant(it["startAt"]))}.eachCount()
    }
    private fun busyDetails(db:AnylineService<*>,candidateId:Long,employeeId:Long,from:LocalDateTime,to:LocalDateTime,exclude:Long?=null):List<AvailabilityDiagnostics.Busy> =
        RecruitmentDb.query(db,"select distinct a.id,a.start_at,a.end_at,p.kind from hr_appointment a join hr_appointment_participant p on p.appointment_id=a.id and p.tenant_id=a.tenant_id and p.application_id=a.application_id where a.tenant_id=? and a.application_id=? and ((p.kind='employee' and p.assignment_state='active' and p.participant_id=?) or (p.kind='candidate' and p.participant_id=?)) and a.start_at<? and a.end_at>? and (a.state in ('confirmed','completed') or a.state='proposed' and a.expires_at>?) and a.id<>?",RecruitmentDb.scope+listOf(employeeId,candidateId,to,from,RecruitmentDb.now(),exclude?:0L)).map{AvailabilityDiagnostics.Busy(ScheduleMath.Interval(RecruitmentDb.instant(it["startAt"]),RecruitmentDb.instant(it["endAt"])),it["kind"].toString())}
    fun busy(db:AnylineService<*>,candidateId:Long,employeeId:Long,from:LocalDateTime,to:LocalDateTime,exclude:Long?=null):List<ScheduleMath.Interval> =
        busyDetails(db,candidateId,employeeId,from,to,exclude).map{it.interval}.distinct()
    /** Issued tasks keep their offered times; only actual appointments can conflict. */
    fun requireNoConflicts(db:AnylineService<*>,app:Map<String,Any?>,profile:Map<String,Any?>,selected:List<ScheduleMath.Interval>,exclude:Long?=null) {
        val busy=busyDetails(db,JobRules.positiveId(app["candidateId"]),JobRules.positiveId(profile["employeeId"]),selected.minOf{it.start},selected.maxOf{it.end},exclude)
        val reasons=AvailabilityDiagnostics.conflicts(selected,busy,profile["employeeName"].toString())
        if(reasons.isNotEmpty())JobRules.fail(reasons.take(5).joinToString("；"),409)
    }
    fun failUnavailable(db:AnylineService<*>,app:Map<String,Any?>,profileId:Long,selected:List<ScheduleMath.Interval>,exclude:Long?=null,manual:Boolean=false):Nothing {
        val profile=interviewers.detail(profileId,db)
        val name=profile["employeeName"].toString()
        if(profile["enabled"]!=true)JobRules.fail("面试官“$name”的配置已停用，请重新选择面试官",409)
        if(!InterviewerRules.allowsRound(profile,InterviewFlow.nextRound(app)))JobRules.fail("面试官“$name”不参加${InterviewFlow.name(InterviewFlow.nextRound(app))}，请更换面试官",409)
        val from=selected.minOf{it.start};val to=selected.maxOf{it.end}
        val uid=JobRules.positiveId(profile["employeeId"])
        val used=quota(db,uid,ScheduleMath.midnight(ScheduleMath.week(from)),ScheduleMath.midnight(ScheduleMath.week(to).plusDays(7)),exclude)
        val reasons=AvailabilityDiagnostics.reasons(selected,busyDetails(db,JobRules.positiveId(app["candidateId"]),uid,from,to,exclude),name,profile["weeklyLimit"].toString().toInt(),used)
        if(reasons.isNotEmpty())JobRules.fail(reasons.take(5).joinToString("；")+(if(reasons.size>5)"；另有${reasons.size-5}项限制，请调整后重试"else ""),409)
        if(!manual){
            val windows=profile["windows"] as List<Map<String,Any?>>
            val exceptions=profile["exceptions"] as List<Map<String,Any?>>
            val regular=ScheduleMath.freeRanges(windows,emptyList(),from,to,emptyList(),1,emptyMap(),1)
            val configured=ScheduleMath.freeRanges(windows,exceptions,from,to,emptyList(),1,emptyMap(),1)
            val outside=selected.firstOrNull{!ScheduleMath.contains(configured,it)}
            if(outside!=null){
                val cause=if(ScheduleMath.contains(regular,outside))"被日期例外设置为不可用"else"不在一般可用时间内"
                JobRules.fail("所选时段 ${AvailabilityDiagnostics.range(outside)}（北京时间）$cause，请调整时间或更换面试官",409)
            }
        }
        JobRules.fail("所选时段的可用配置已变化，请重新匹配后提交",409)
    }
    fun job(app:Map<String,Any?>):Long = JobRules.positiveId(app["jobId"],"投递职位")
    fun matched(db:AnylineService<*>,profileId:Long,jobId:Long):Boolean = jobScopes.matched(db,profileId,jobId)
    fun matchedIds(db:AnylineService<*>,jobId:Long):Set<Long> = jobScopes.matchedIds(db,jobId)
    fun calculate(db:AnylineService<*>,app:Map<String,Any?>,profileId:Long,from:LocalDateTime,to:LocalDateTime,exclude:Long?=null,durationMinutes:Int=30,manual:Boolean=false):List<ScheduleMath.Interval> {
        val profile=interviewers.detail(profileId,db)
        if(profile["enabled"]!=true||!InterviewerRules.allowsRound(profile,InterviewFlow.nextRound(app)))return emptyList()
        val uid=JobRules.positiveId(profile["employeeId"])
        val quotaFrom=ScheduleMath.midnight(ScheduleMath.week(from));val quotaTo=ScheduleMath.midnight(ScheduleMath.week(to).plusDays(7))
        val windows=if(manual)(1..7).map{mapOf<String,Any?>("weekday" to it,"start" to "00:00","end" to "24:00")}else profile["windows"] as List<Map<String,Any?>>
        val exceptions=if(manual)emptyList()else profile["exceptions"] as List<Map<String,Any?>>
        return ScheduleMath.freeRanges(windows,exceptions,from,to,busy(db,JobRules.positiveId(app["candidateId"]),uid,from,to,exclude),profile["weeklyLimit"].toString().toInt(),quota(db,uid,quotaFrom,quotaTo,exclude),durationMinutes)
    }
    fun preview(input:Map<String,Any?>,actor:RecruitmentDb.Actor,applications:ApplicationService):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("applicationId","from","to","interviewerId","page","pageSize","parentAppointmentId","durationMinutes","ignoreInterests"))
        if(input["ignoreInterests"]!=null&&input["ignoreInterests"] !is Boolean)JobRules.fail("忽略面试意愿选项无效",400)
        val app=applications.managed(RecruitmentDb.db(),JobRules.positiveId(input["applicationId"]),actor)
        if(app["state"] !in (InterviewFlow.waiting+InterviewFlow.scheduled))JobRules.fail("当前阶段不能生成面试时段",409)
        val duration=SchedulingRules.duration(input["durationMinutes"])
        val from=input["from"]?.let{RecruitmentDb.instant(it)}?:RecruitmentDb.now().withSecond(0).withNano(0)
        val to=input["to"]?.let{RecruitmentDb.instant(it)}?:from.plusDays(7)
        SchedulingRules.range(from,to)
        val matched=matchedIds(RecruitmentDb.db(),job(app))
        if(matched.isEmpty())JobRules.fail("该职位尚未配置面试官，请先在职位管理中配置面试官",409)
        val profileId=input["interviewerId"]?.let{JobRules.positiveId(it)}
        val parent=input["parentAppointmentId"]?.let{JobRules.positiveId(it)}
        if(parent!=null){val old=RecruitmentDb.row(RecruitmentDb.db(),"hr_appointment",parent,"id,application_record_id,state");if(old["applicationRecordId"].toString()!=app["id"].toString()||old["state"]!="confirmed")JobRules.fail("原安排不属于当前投递或已变化",409)}
        val eligible=interviewers.eligibleEmployeeIds()
        val interestPeople=if(InterviewInterests.ready())InterviewInterests.people(mapOf("id" to app["id"]),actor,interviewers,this)else emptyList()
        val interestedEmployees=interestPeople.map{it["employeeId"].toString()}.toSet()
        val profiles=RecruitmentDb.query("select id,employee_id,employee_name,revision,included_rounds::text as included_rounds,excluded_rounds::text as excluded_rounds from hr_interviewer where tenant_id=? and application_id=? and enabled=true order by id",RecruitmentDb.scope).filter{JobRules.positiveId(it["employeeId"]) in eligible&&InterviewerRules.allowsRound(it,InterviewFlow.nextRound(app))&&JobRules.positiveId(it["id"]) in matched}
        if(profiles.size>200)JobRules.fail("匹配人员过多，请先选择具体面试官",413)
        val summaries=mutableListOf<Map<String,Any?>>()
        val slotsByProfile=mutableMapOf<String,List<ScheduleMath.Interval>>()
        for(profile in profiles){
            val slots=calculate(RecruitmentDb.db(),app,JobRules.positiveId(profile["id"]),from,to,parent,duration)
            slotsByProfile[profile["id"].toString()]=slots
            summaries+=profile.filterKeys{it !in setOf("includedRounds","excludedRounds")}+mapOf("interested" to (profile["employeeId"].toString() in interestedEmployees),"availableCount" to slots.size,"firstAvailableAt" to slots.firstOrNull()?.start?.toString()?.plus("Z"))
        }
        val ranked=summaries.sortedByDescending{it["interested"]==true}
        val chosen=ScheduleRecommendation.choose(summaries,interestPeople.isNotEmpty()&&input["ignoreInterests"]!=true,profileId)
        val chosenSlots=slotsByProfile[chosen?.get("id")?.toString()].orEmpty()
        if(profileId!=null&&chosen==null)JobRules.fail("所选面试官资格已变化，请更换面试官或重新匹配",409)
        val page=JobRules.integer(input["page"]?:1,"页码",1,100000);val size=JobRules.integer(input["pageSize"]?:100,"每页数量",1,200)
        val displayed=chosenSlots.drop((page-1)*size).take(size).map{slot->mapOf("interviewerId" to chosen?.get("id"),"employeeName" to chosen?.get("employeeName"),"interviewerRevision" to chosen?.get("revision"),"startAt" to slot.start.toString()+"Z","endAt" to slot.end.toString()+"Z")}
        return mapOf("applicationRevision" to app["revision"],"durationMinutes" to duration,"minimumDurationMinutes" to 1,"from" to from.toString()+"Z","to" to to.toString()+"Z","total" to chosenSlots.size,"page" to page,"pageSize" to size,"slots" to displayed,"profiles" to ranked,"interestPeople" to interestPeople,"interviewerAvailability" to chosen?.let{interviewers.timeSettings(JobRules.positiveId(it["id"]),RecruitmentDb.db())},"recommendedInterviewerId" to chosen?.get("id"))
    }
}
