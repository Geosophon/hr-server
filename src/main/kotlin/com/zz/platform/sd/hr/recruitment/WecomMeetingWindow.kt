package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import java.time.LocalDateTime
import java.time.ZoneOffset

internal class MeetingTimeUnavailable(message:String):RuntimeException(message)

/** Provider reservation time is distinct from the confirmed interview/calendar time. */
internal data class WecomMeetingWindow(val start:Long,val duration:Long) {
    val end get()=start+duration
    fun snapshot(appointment:Map<String,Any?>)=mapOf(
        "start" to start,"duration" to duration,
        "appointmentStart" to RecruitmentDb.instant(appointment["startAt"]).toEpochSecond(ZoneOffset.UTC),
        "appointmentEnd" to RecruitmentDb.instant(appointment["endAt"]).toEpochSecond(ZoneOffset.UTC))
    fun preview(appointment:Map<String,Any?>):Map<String,Any?> = mapOf(
        "adjusted" to (start!=RecruitmentDb.instant(appointment["startAt"]).toEpochSecond(ZoneOffset.UTC)),
        "startAt" to java.time.Instant.ofEpochSecond(start).toString(),"endAt" to java.time.Instant.ofEpochSecond(end).toString())
}

internal object WecomMeetingWindows {
    fun planned(appointment:Map<String,Any?>):WecomMeetingWindow {
        val start=RecruitmentDb.instant(appointment["startAt"]).toEpochSecond(ZoneOffset.UTC)
        val end=RecruitmentDb.instant(appointment["endAt"]).toEpochSecond(ZoneOffset.UTC)
        if(end<=start)throw MeetingTimeUnavailable("面试起止时间无效，不能生成会议")
        return WecomMeetingWindow(start,end-start)
    }
    const val HISTORICAL="历史会议只能手动粘贴会议链接"
    fun create(appointment:Map<String,Any?>,now:LocalDateTime=RecruitmentDb.now()):WecomMeetingWindow {
        val planned=planned(appointment)
        if(now>RecruitmentDb.instant(appointment["endAt"]))throw MeetingTimeUnavailable(HISTORICAL)
        if(now<RecruitmentDb.instant(appointment["startAt"]))return planned
        val start=now.toEpochSecond(ZoneOffset.UTC)+300
        val end=if(start>=planned.end)start+planned.duration else planned.end
        return WecomMeetingWindow(start,end-start)
    }
    fun expected(appointment:Map<String,Any?>,task:Map<String,Any?>):WecomMeetingWindow {
        val planned=planned(appointment)
        val context=RecruitmentDb.jsonMap(task["providerContext"])
        if(!context.containsKey("meetingWindow"))return planned // Existing tasks predate the snapshot.
        val saved=RecruitmentDb.jsonMap(context["meetingWindow"])
        val start=saved["start"]?.toString()?.toLongOrNull()
        val duration=saved["duration"]?.toString()?.toLongOrNull()
        if(saved["appointmentStart"]?.toString()!=planned.start.toString()||saved["appointmentEnd"]?.toString()!=planned.end.toString()||
            start==null||duration==null||start<planned.start||start>planned.end+300||duration<=0||
            duration!=(if(start>=planned.end)planned.duration else planned.end-start))
            JobRules.fail("已保存的企微会议时段与确认预约不匹配，请核查原会议",409)
        return WecomMeetingWindow(start,duration)
    }
}
