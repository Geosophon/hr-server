package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import java.time.LocalDateTime

/** Pure rules shared by HTTP, jobs and tests. No client-selected room or identity. */
object RtcRules {
    val liveStates=setOf("prepared","open","active")
    fun readyAppointment(a:Map<String,Any?>) {
        if(a["mode"]!="human" || a["state"]!="confirmed" || a["meetingProvider"]!="livekit")JobRules.fail("本场系统视频面试不可用",409)
    }
    fun enforceScheduleWindow(environment:String?,configured:Boolean=true)=configured || environment !in setOf("dev","test")
    fun joinWindow(start:LocalDateTime,end:LocalDateTime,now:LocalDateTime,enforce:Boolean=true) {
        if(enforce && (now<start.minusMinutes(15) || now>end.plusMinutes(30)))JobRules.fail("尚未到入会时间或会议已过期",409)
    }
    fun session(s:Map<String,Any?>) { if(s["state"] !in liveStates)JobRules.fail("本场视频会议已关闭",409) }
    fun revision(s:Map<String,Any?>,input:Map<String,Any?>) { if(s["revision"].toString()!=input["expectedRevision"].toString())JobRules.fail("会议状态已变化，请刷新",409) }
    fun captureAllowed(candidate:Long,owner:Any?,state:Any?,used:Int,limit:Int) {
        if(owner.toString()!=candidate.toString())JobRules.fail("无权采集本场照片",403)
        if(state!="active")JobRules.fail("面试尚未开始或已结束",409)
        if(used>=limit)JobRules.fail("本场照片已达上限",409)
    }
    fun segmentRevision(previous:Int?,next:Int,previousText:String?,text:String) {
        if(next<1 || next>100000 || text.length>8000)JobRules.fail("转写片段无效",400)
        if(previous!=null && next<previous)JobRules.fail("转写版本已过期",409)
        if(previous==next && previousText!=text)JobRules.fail("同版本转写内容不一致",409)
    }
}
