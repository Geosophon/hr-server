package com.zz.platform.sd.hr.job

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.ConditionConfig
import com.zz.platform.sd.core.dataset.ConditionItem
import com.zz.platform.sd.core.dataset.SqlDataset
import com.zz.platform.sd.core.model.Context
import org.noear.solon.annotation.Component

@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="job",datasetIds=["list"])
@Component
class JobListDataset(private val scopes:com.zz.platform.sd.hr.interviewer.InterviewerJobService) : SqlDataset() {
    private val currentActor=ThreadLocal<com.zz.platform.sd.hr.recruitment.RecruitmentDb.Actor>()
    override fun execute(context: Context): Any? {
        JobAccess.admin(context)
        scopes.requireReady()
        val param=context.getParam("job","list").orEmpty()
        JobRules.rejectUnknown(param,setOf("page","pageSize","requireConfig","title","jobCode","status","targetType","categoryId"))
        val page=JobRules.integer(param["page"]?:1,"页码",1,100000)
        val size=JobRules.integer(param["pageSize"]?:20,"每页数量",1,100)
        for (key in listOf("title","jobCode")) if(param[key]?.toString().orEmpty().length>120) JobRules.fail("搜索内容过长",400)
        param["categoryId"]?.toString()?.takeIf{it.isNotBlank()}?.let{JobRules.positiveId(it,"职位分类")}
        if (!param["status"].toString().let { it in setOf("null","","draft","published","closed") } ||
            !param["targetType"].toString().let { it in JobRules.targets + setOf("null","") }) JobRules.fail("筛选条件不合法",400)
        context.param["job.list"]=param+mapOf("page" to page,"pageSize" to size)
        currentActor.set(com.zz.platform.sd.hr.security.HrAccess.actor(context))
        try{return super.execute(context)}finally{currentActor.remove()}
    }
    override fun getConditions(): ConditionConfig = ConditionConfig(items=super.getConditions().orEmptyItems()+ listOf(
        ConditionItem(var_="t1.tenant_id",values=listOf(JobAccess.TENANT)),
        ConditionItem(var_="t1.application_id",values=listOf(JobAccess.APPLICATION)),
        ConditionItem(var_="t1.archived",values=listOf(false)))+(currentActor.get()?.let{com.zz.platform.sd.hr.security.HrAccess.conditions("t1.id",it,setOf(com.zz.platform.sd.hr.security.HrAccess.RECRUITER))}?:listOf(ConditionItem(var_="t1.id",values=listOf(-1L)))))
    private fun ConditionConfig?.orEmptyItems() = this?.items.orEmpty()
}
