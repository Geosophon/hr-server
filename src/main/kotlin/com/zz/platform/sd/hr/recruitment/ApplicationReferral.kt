package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules

/** Candidate supplied referral details, stored with the submission snapshot. */
object ApplicationReferral {
    fun fields(input:Map<String,Any?>):Map<String,Any?> {
        val raw=input["isReferral"]
        if(raw!=null && raw !is Boolean)JobRules.fail("是否内推格式错误",400)
        val enabled=raw==true
        val name=RecruitmentRules.text(input,"referrerName",80)
        if(enabled && name.isBlank())JobRules.fail("请填写推荐人姓名",400)
        return mapOf("isReferral" to enabled,"referrerName" to if(enabled)name else "")
    }
}
