package com.zz.platform.sd.hr.interviewer

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Explain only resource type and time; never expose another applicant's identity. */
object AvailabilityDiagnostics {
    data class Busy(val interval:ScheduleMath.Interval,val participant:String)
    private val format=DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    fun stamp(time:LocalDateTime)=time.atOffset(ZoneOffset.UTC).atZoneSameInstant(ScheduleMath.zone).format(format)
    fun range(interval:ScheduleMath.Interval)="${stamp(interval.start)}—${stamp(interval.end)}"
    fun conflicts(selected:List<ScheduleMath.Interval>,busy:List<Busy>,employeeName:String):List<String> {
        val reasons=linkedSetOf<String>()
        for(slot in selected){
            for(kind in listOf("candidate","employee")){
                val conflict=busy.filter{it.participant==kind}.sortedBy{it.interval.start}.firstOrNull{
                    ScheduleMath.overlap(slot,it.interval)
                }?:continue
                val who=if(kind=="candidate")"候选人"else "面试官“$employeeName”"
                reasons+="所选时段 ${range(slot)}：$who 与已有面试 ${range(conflict.interval)} 时间冲突（北京时间），请调整时间"+(if(kind=="employee")"或更换面试官"else "")
            }
        }
        return reasons.toList()
    }
    fun reasons(selected:List<ScheduleMath.Interval>,busy:List<Busy>,employeeName:String,limit:Int,used:Map<LocalDate,Int>):List<String> {
        val reasons=conflicts(selected,busy,employeeName).toMutableSet()
        for(slot in selected){
            var week=ScheduleMath.week(slot.start)
            val last=ScheduleMath.week(slot.end.minusNanos(1))
            while(week<=last){
                val count=used[week]?:0
                if(count>=limit)reasons+="面试官“$employeeName”在 $week 至 ${week.plusDays(6)} 这一周已安排${count}次，每周上限${limit}次；请调整到其他周或更换面试官"
                week=week.plusDays(7)
            }
        }
        return reasons.toList()
    }
}
