package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules

/** An interrupted extraction requires an explicit HR choice, never an automatic replay. */
object OfflineParseRecovery {
    fun validate(parse:Map<String,Any?>,input:Map<String,Any?>,active:Boolean) {
        if(input["resolution"] !in setOf("retry","manual") || input["confirmed"]!=true)JobRules.fail("请明确选择重新解析或转人工核对，并确认处理",400)
        RecruitmentRules.checkRevision(parse,mapOf("expectedRevision" to input["parseRevision"]),"解析记录")
        if(parse["state"]!="unknown")JobRules.fail("解析状态已变化，请刷新后处理",409)
        if(active)JobRules.fail("原解析任务仍在排队或执行，请稍后刷新，暂不能重复启动或转人工",409)
    }
}
