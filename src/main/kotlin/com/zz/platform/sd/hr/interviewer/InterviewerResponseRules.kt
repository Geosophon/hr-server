package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentRules

object InterviewerResponseRules {
    data class Response(val type:String,val reason:String,val recommendedIds:List<Long>)
    fun validate(input:Map<String,Any?>):Response {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","response","reason","recommendedInterviewerIds"))
        val type=input["response"]?.toString()
        if(type !in setOf("reject","recommend"))JobRules.fail("请选择拒绝或建议他人面试",400)
        val reason=RecruitmentRules.text(input,"reason",1000,true)
        val raw=input["recommendedInterviewerIds"]?:emptyList<Any>()
        if(raw !is List<*>||raw.size>30)JobRules.fail("推荐面试官最多选择30位",400)
        val ids=raw.map{JobRules.positiveId(it)}
        if(ids.distinct().size!=ids.size)JobRules.fail("推荐面试官不能重复",400)
        if(type=="reject"&&ids.isNotEmpty())JobRules.fail("拒绝时不能填写推荐面试官",400)
        return Response(type!!,reason,ids)
    }
}
