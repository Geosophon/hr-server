package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess

/** The upload context keeps the recruiter's candidate set with the original resume. */
internal object OfflineRecommendationScope {
    fun ids(value:Any?):List<String> {
        if(value==null)return emptyList()
        val values=value as? List<*>?:JobRules.fail("备选职位须为多选列表",400)
        if(values.size>1000)JobRules.fail("备选职位过多",400)
        val ids=values.map{JobRules.positiveId(it).toString()}.distinct().sorted()
        if(ids.size>3)JobRules.fail("推荐职位最多选择3个",400)
        return ids
    }
    fun validate(value:Any?,recommend:Boolean,actor:RecruitmentDb.Actor):List<String> {
        val ids=ids(value)
        if(!recommend){if(ids.isNotEmpty())JobRules.fail("请先勾选推荐合适职位",400);return ids}
        if(ids.isEmpty())JobRules.fail("请选择至少一个备选职位",400)
        HrAccess.requireEmployee(actor)
        val found=RecruitmentDb.query("select id from hr_job where tenant_id=? and application_id=? and archived=false and status='published' and id in (${ids.joinToString{"?"}})",RecruitmentDb.scope+ids.map{it.toLong()})
        if(found.size!=ids.size)JobRules.fail("备选职位已变化，请选择正在招聘的职位",409)
        return ids
    }
    fun checkRetry(context:Map<String,Any?>,ids:List<String>) {
        if(ids(context["recommendJobIds"])!=ids)JobRules.fail("重试请求的备选职位与原收录不一致",409)
    }
}
