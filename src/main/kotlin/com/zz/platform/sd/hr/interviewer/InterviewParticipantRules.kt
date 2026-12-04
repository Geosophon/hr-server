package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDateTime

object InterviewParticipantRules {
    fun mutable(appointment:Map<String,Any?>,now:LocalDateTime=RecruitmentDb.now()):Boolean =
        appointment["mode"]=="human" && appointment["state"]=="confirmed" && appointment["evaluationFrozenAt"]==null && now<RecruitmentDb.instant(appointment["startAt"])
    fun targets(raw:Any?,transfer:Boolean):List<Long> {
        val values=(raw as? List<*>)?.map{JobRules.positiveId(it)}?:JobRules.fail("请选择面试官",400)
        if(values.size !in 1..20 || transfer&&values.size!=1 || values.distinct().size!=values.size)JobRules.fail("每次请选择1至20位不同面试官，转交只能选择一位",400)
        return values.sorted()
    }
    /** Inputs and output use the existing 100-point storage unit; display rounds to one decimal out of ten. */
    fun average(scores:List<BigDecimal?>):BigDecimal {
        if(scores.isEmpty()||scores.any{it==null||it<BigDecimal.ZERO||it>BigDecimal(100)})JobRules.fail("多人评价必须全部填写有效评分",400)
        return scores.filterNotNull().fold(BigDecimal.ZERO,BigDecimal::add).divide(BigDecimal(scores.size),0,RoundingMode.HALF_UP)
    }
}
