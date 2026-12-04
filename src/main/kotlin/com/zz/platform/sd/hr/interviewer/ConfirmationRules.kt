package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.recruitment.RecruitmentRules
import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

/** Confirmation facts describe the consenting party; the actor is always the actual operator. */
object ConfirmationRules {
    fun selection(value:Any?):ScheduleMath.Interval {
        val item=objectMap(value,"请填写具体面试时间")
        JobRules.rejectUnknown(item,setOf("startAt","durationMinutes"))
        return ScheduleMath.interview(RecruitmentDb.instant(item["startAt"]),item["durationMinutes"])
    }
    fun selections(value:Any?):List<ScheduleMath.Interval> {
        val raw=value as? List<*>?:JobRules.fail("请确定面试开始时间和时长",400)
        if(raw.isEmpty()||raw.size>3000)JobRules.fail("面试时间数量无效",400)
        return raw.map(::selection).also{if(it.distinct().size!=it.size)JobRules.fail("请勿重复添加相同的面试时间",400)}
    }
    fun interval(value:Any?):ScheduleMath.Interval? {
        if(value==null)return null
        val item=RecruitmentDb.jsonMap(value)
        if(item["startAt"]==null||item["endAt"]==null)return null
        return ScheduleMath.Interval(RecruitmentDb.instant(item["startAt"]),RecruitmentDb.instant(item["endAt"]))
    }
    fun slot(value:ScheduleMath.Interval)=mapOf("startAt" to value.start.toString()+"Z","endAt" to value.end.toString()+"Z")
    fun additionalStaffSlots(offered:List<ScheduleMath.Interval>,selected:List<ScheduleMath.Interval>):List<ScheduleMath.Interval> {
        val ranges=ScheduleMath.merge(offered)
        return selected.filter{!ScheduleMath.contains(ranges,it)}
    }
    fun isStaffAddedSlot(facts:Map<String,Any?>,selected:ScheduleMath.Interval):Boolean =
        (facts["staffAddedSlots"] as? List<*>)?.any{interval(it)==selected}==true
    fun online(actor:RecruitmentDb.Actor,now:LocalDateTime):Map<String,Any?> {
        val stamp=now.truncatedTo(ChronoUnit.SECONDS).toString()+"Z"
        return mapOf("source" to "online","actorId" to actor.id.toString(),"actorName" to actor.name,"recordedAt" to stamp,"communicatedAt" to stamp)
    }
    fun communications(value:Any?,target:String,actor:RecruitmentDb.Actor,now:LocalDateTime):Map<String,Map<String,Any?>> {
        if(target !in setOf("staff","candidate","both"))JobRules.fail("请选择有效的确认对象",400)
        val sides=if(target=="both")setOf("staff","candidate")else setOf(target)
        val raw=objectMap(value,"请填写各方沟通信息")
        JobRules.rejectUnknown(raw,sides)
        return sides.associateWith{side->
            val entry=objectMap(raw[side],"请填写各方沟通方式和时间")
            JobRules.rejectUnknown(entry,setOf("channel","communicatedAt","note"))
            val channel=RecruitmentRules.text(entry,"channel",30,true)
            if(channel !in setOf("phone","wechat","in_person","other"))JobRules.fail("请选择有效的沟通方式",400)
            val time=RecruitmentDb.instant(entry["communicatedAt"])
            if(time>now)JobRules.fail("沟通时间不能晚于登记时间",400)
            val note=RecruitmentRules.text(entry,"note",1000,channel=="other")
            online(actor,now)+mapOf("source" to "hr_offline","channel" to channel,"communicatedAt" to time.truncatedTo(ChronoUnit.SECONDS).toString()+"Z","note" to note)
        }
    }
    fun publicCandidate(details:Map<String,Any?>):Map<String,Any?>? = interval(details["candidate"])?.let{slot(it)}
    fun signature(input:Map<String,Any?>):String {
        fun canonical(value:Any?):Any?=when(value){
            is Map<*,*>->value.entries.associate{it.key.toString() to canonical(it.value)}.toSortedMap()
            is List<*>->value.map{canonical(it)}
            null->null
            else->value.toString()
        }
        return MessageDigest.getInstance("SHA-256").digest(RecruitmentDb.encode(canonical(input)).toByteArray(Charsets.UTF_8)).joinToString(""){"%02x".format(it)}
    }
    private fun objectMap(value:Any?,message:String):Map<String,Any?> = (value as? Map<*,*>)?.entries?.associate{it.key.toString() to it.value}?:JobRules.fail(message,400)
}
