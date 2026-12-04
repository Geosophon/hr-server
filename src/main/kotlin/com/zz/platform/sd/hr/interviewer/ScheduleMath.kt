package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.hr.job.JobRules
import java.time.*
import java.time.temporal.TemporalAdjusters

/** Deterministic availability arithmetic; agents cannot invent times or override capacity. */
object ScheduleMath {
    val zone:ZoneId=ZoneId.of("Asia/Shanghai")
    data class Interval(val start:LocalDateTime,val end:LocalDateTime)
    fun localDate(utc:LocalDateTime)=utc.atZone(ZoneOffset.UTC).withZoneSameInstant(zone).toLocalDate()
    fun week(utc:LocalDateTime)=localDate(utc).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    fun midnight(day:LocalDate)=day.atStartOfDay(zone).withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime()
    fun overlap(a:Interval,b:Interval)=a.start<b.end&&a.end>b.start
    fun contains(ranges:List<Interval>,item:Interval)=ranges.any{item.start>=it.start&&item.end<=it.end}
    fun interview(start:LocalDateTime,duration:Any?):Interval {
        val minutes=SchedulingRules.duration(duration)
        if(start.second!=0||start.nano!=0)JobRules.fail("面试开始时间须精确到分钟",400)
        return Interval(start,start.plusMinutes(minutes.toLong()))
    }
    fun merge(input:List<Interval>):List<Interval>{
        val out=mutableListOf<Interval>()
        for(item in input.filter{it.end>it.start}.sortedBy{it.start}){
            val last=out.lastOrNull()
            if(last!=null&&item.start<=last.end)out[out.lastIndex]=Interval(last.start,maxOf(last.end,item.end))else out+=item
        };return out
    }
    fun subtract(input:List<Interval>,unavailable:List<Interval>):List<Interval>{
        var result=merge(input)
        for(block in merge(unavailable))result=result.flatMap{item->
            if(!overlap(item,block))listOf(item)else listOfNotNull(
                if(item.start<block.start)Interval(item.start,minOf(item.end,block.start))else null,
                if(item.end>block.end)Interval(maxOf(item.start,block.end),item.end)else null)}
        return result
    }
    fun freeRanges(windows:List<Map<String,Any?>>,exceptions:List<Map<String,Any?>>,from:LocalDateTime,to:LocalDateTime,busy:List<Interval>,weeklyLimit:Int,used:Map<LocalDate,Int>,durationMinutes:Int=30):List<Interval>{
        if(to<=from||Duration.between(from,to)>Duration.ofDays(30))JobRules.fail("排期范围无效",400)
        val weekly=InterviewerRules.windows(windows);val special=InterviewerRules.exceptions(exceptions)
        val available=mutableListOf<Interval>();val blocked=mutableListOf<Interval>()
        var day=localDate(from);val last=localDate(to)
        while(day<=last){
            val start=midnight(day)
            weekly.filter{it["weekday"]==day.dayOfWeek.value}.forEach{available+=Interval(start.plusMinutes(it["startMinute"].toString().toLong()),start.plusMinutes(it["endMinute"].toString().toLong()))}
            special.filter{it["dateLocal"]==day}.forEach{row->val item=Interval(start.plusMinutes(row["startMinute"].toString().toLong()),start.plusMinutes(row["endMinute"].toString().toLong()));if(row["available"]==true)available+=item else blocked+=item}
            day=day.plusDays(1)
        }
        blocked+=busy
        used.filterValues{it>=weeklyLimit}.keys.forEach{blocked+=Interval(midnight(it),midnight(it.plusDays(7)))}
        return subtract(available,blocked).mapNotNull{window->
            val lower=maxOf(from,window.start)
            var start=lower.withSecond(0).withNano(0)
            if(start<lower)start=start.plusMinutes(1)
            val end=minOf(to,window.end).withSecond(0).withNano(0)
            if(start.plusMinutes(durationMinutes.toLong())<=end)Interval(start,end)else null
        }
    }
}
