package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.hr.job.JobRules
import java.time.Duration
import java.time.LocalDateTime

object SchedulingRules {
    fun canResendCandidateConfirmation(proposal:Map<String,Any?>,choices:List<Map<String,Any?>>,now:LocalDateTime):Boolean =
        proposal["mode"]=="human"&&proposal["state"] in setOf("awaiting_candidate","expired")&&
            proposal["staffConfirmedAt"]!=null&&proposal["candidateConfirmedAt"]==null&&
            com.zz.platform.sd.hr.recruitment.RecruitmentDb.instant(proposal["expiresAt"])<=now&&
            choices.any{it["staffState"]=="accepted"&&com.zz.platform.sd.hr.recruitment.RecruitmentDb.instant(it["endAt"])>now}

    fun candidateResendExpires(now:LocalDateTime,choices:List<Map<String,Any?>>):LocalDateTime {
        val latest=choices.filter{it["staffState"]=="accepted"}.maxOfOrNull{com.zz.platform.sd.hr.recruitment.RecruitmentDb.instant(it["endAt"])}
        if(latest==null||latest<=now)JobRules.fail("面试官确认的最后时段已结束，请重新安排面试",409)
        return minOf(now.plusHours(24),latest)
    }
    fun duration(value:Any?):Int = JobRules.integer(value?:30,"面试时长",1,30*24*60)
    fun range(from:LocalDateTime,to:LocalDateTime) {
        if(to<=from)JobRules.fail("结束时间须晚于开始时间",400)
        if(Duration.between(from,to)>Duration.ofDays(30))JobRules.fail("候选时间范围不能超过30天",400)
    }
    fun historicalRange(from:LocalDateTime,to:LocalDateTime,duration:Int,now:LocalDateTime):ScheduleMath.Interval? {
        range(from,to)
        if(to>now)return null
        var start=from.withSecond(0).withNano(0)
        if(start<from)start=start.plusMinutes(1)
        val end=to.withSecond(0).withNano(0)
        if(start.plusMinutes(duration.toLong())>end)JobRules.fail("历史时间范围不足所填面试时长，请调整范围或时长",400)
        return ScheduleMath.Interval(start,end)
    }
    fun manualSlots(raw:Any?,duration:Int):List<ScheduleMath.Interval> {
        val rows=raw as? List<*>?:JobRules.fail("请填写手动时段",400)
        if(rows.size !in 1..12)JobRules.fail("请填写1至12个手动时段",400)
        val slots=rows.map { entry ->
            val row=(entry as? Map<*,*>)?.entries?.associate{it.key.toString() to it.value}?:JobRules.fail("时段格式无效",400)
            ConfirmationRules.selection(row+mapOf("durationMinutes" to (row["durationMinutes"]?:duration)))
        }.sortedBy{it.start}
        if(slots.zipWithNext().any{(a,b)->a.end>b.start})JobRules.fail("手动时段重复或重叠",400)
        range(slots.first().start,slots.last().end)
        return slots
    }
    // A historical interview still needs a live window in which to register confirmation.
    fun expires(now:LocalDateTime,value:Any?=null,latest:LocalDateTime?=null):LocalDateTime {
        val deadline=if(value==null)latest?.let{minOf(now.plusHours(24),it)}?:now.plusHours(24)else com.zz.platform.sd.hr.recruitment.RecruitmentDb.instant(value)
        if(deadline<=now)JobRules.fail("确认截止时间须晚于当前时间",400)
        if(latest!=null&&deadline>latest)JobRules.fail("确认截止时间须至少早于首个面试时段2分钟",400)
        return deadline
    }
}
