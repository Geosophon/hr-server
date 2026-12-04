package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules

object ApplicationReferralFilter {
    fun fields(input:Map<String,Any?>):Map<String,Any?> {
        val raw=input["isReferral"]
        val value=when(raw){null->"";is Boolean->raw.toString();is String->raw.trim();else->JobRules.fail("是否内推筛选无效",400)}
        if(value !in setOf("","true","false"))JobRules.fail("是否内推筛选无效",400)
        val fields=mutableMapOf<String,Any?>("referrerName" to RecruitmentRules.text(input,"referrerName",80))
        if(value.isNotEmpty())fields["isReferral"]=value
        return fields
    }
}
