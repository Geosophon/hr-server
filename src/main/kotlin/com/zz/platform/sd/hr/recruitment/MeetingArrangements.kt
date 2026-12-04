package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules

/** The preparation mode also distinguishes a confirmed physical interview from online channels. */
internal object MeetingArrangements {
    fun offline(appointment:Map<String,Any?>)=appointment["meetingMode"]=="offline"
    fun ready(appointment:Map<String,Any?>):Boolean = appointment["meetingState"] in setOf("manual_ready","auto_ready") &&
        (if(offline(appointment))!appointment["meetingAddress"]?.toString().isNullOrBlank() else !appointment["meetingUrl"]?.toString().isNullOrBlank())
    fun address(input:Map<String,Any?>):String {
        if(input["meetingMode"]!="offline"||input.containsKey("meetingUrl"))JobRules.fail("线下安排参数无效",400)
        return RecruitmentRules.text(input,"meetingAddress",1000,true)
    }
    fun description(appointment:Map<String,Any?>):String = if(offline(appointment))"面试方式：线下\n面试地址：${appointment["meetingAddress"]}" else "会议链接：${appointment["meetingUrl"]?:"待HR准备"}"
}
