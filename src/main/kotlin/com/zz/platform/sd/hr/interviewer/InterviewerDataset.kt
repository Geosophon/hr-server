package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.*
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component

@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="interviewer",datasetIds=["list"])
@Component
class InterviewerListDataset(private val service:InterviewerService,private val scopes:InterviewerJobService):SqlDataset(){
    override fun execute(context:Context):Any? {
        val actor=InterviewerAccess.actor(context,true);val p=context.getParam("interviewer","list").orEmpty()
        JobRules.rejectUnknown(p,setOf("page","pageSize","requireConfig","employeeName","enabled"))
        if(p["employeeName"]?.toString().orEmpty().length>200 || p["enabled"]!=null&&p["enabled"] !is Boolean)JobRules.fail("面试官筛选条件无效",400)
        context.param["interviewer.list"]=p+mapOf("page" to JobRules.integer(p["page"]?:1,"页码",1,100000),"pageSize" to JobRules.integer(p["pageSize"]?:20,"每页数量",1,100))
        scopes.requireReady();service.synchronizeRoster(actor)
        return super.execute(context)
    }
    override fun getConditions()=ConditionConfig(items=super.getConditions()?.items.orEmpty()+listOf(ConditionItem(var_="t1.tenant_id",values=listOf(JobAccess.TENANT)),ConditionItem(var_="t1.application_id",values=listOf("hr"))))
}
@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="interviewer",datasetIds=["detail","save","remove","options","mine","saveMine"])
@Component
class InterviewerDataset(private val service:InterviewerService,private val scopes:InterviewerJobService):BeanDataset(){
    fun detail(context:Context):Any{InterviewerAccess.actor(context,true);val p=context.getParam("interviewer","detail").orEmpty();JobRules.rejectUnknown(p,setOf("id"));return mapOf("data" to service.detail(JobRules.positiveId(p["id"])))}
    fun save(context:Context):Any=mapOf("data" to service.save(context.getParam("interviewer","save").orEmpty(),InterviewerAccess.actor(context,true)))
    fun remove(context:Context):Any=mapOf("data" to service.remove(context.getParam("interviewer","remove").orEmpty(),InterviewerAccess.actor(context,true)))
    fun options(context:Context):Any{InterviewerAccess.actor(context,true);return mapOf("data" to mapOf("employees" to service.employees(),"jobs" to scopes.jobOptions(),"defaults" to service.defaults,"eligibleEmployeeIds" to service.eligibleEmployeeIds().map{it.toString()}))}
    fun mine(context:Context):Any{JobRules.rejectUnknown(context.getParam("interviewer","mine").orEmpty(),emptySet());return mapOf("data" to (service.myAvailability(InterviewerAccess.actor(context,false))+mapOf("jobs" to scopes.jobOptions())))}
    fun saveMine(context:Context):Any=mapOf("data" to service.saveMine(context.getParam("interviewer","saveMine").orEmpty(),InterviewerAccess.actor(context,false)))
}
