package com.zz.platform.sd.hr.settings

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.dataset.ConditionConfig
import com.zz.platform.sd.core.dataset.ConditionItem
import com.zz.platform.sd.core.dataset.SqlDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component

@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="jobCategory",datasetIds=["list"])
@Component
class CategoryListDataset:SqlDataset(){
    override fun execute(context:Context):Any? {
        SettingsAccess.actor(context)
        val p=context.getParam("jobCategory","list").orEmpty()
        JobRules.rejectUnknown(p,setOf("page","pageSize","requireConfig","name","status"))
        if(p["name"].toString().length>100)JobRules.fail("搜索内容过长",400)
        if(p["status"]?.toString().orEmpty() !in setOf("","enabled","disabled"))JobRules.fail("分类状态无效",400)
        context.param["jobCategory.list"]=p+mapOf("page" to JobRules.integer(p["page"]?:1,"页码",1,100000),"pageSize" to JobRules.integer(p["pageSize"]?:20,"每页数量",1,100))
        return super.execute(context)
    }
    override fun getConditions()=ConditionConfig(items=super.getConditions()?.items.orEmpty()+listOf(ConditionItem(var_="t1.tenant_id",values=listOf(JobAccess.TENANT)),ConditionItem(var_="t1.application_id",values=listOf("hr")),ConditionItem(var_="t1.archived",values=listOf(false))))
}
@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="jobCategory",datasetIds=["detail","save","delete","options"])
@Component
class CategoryDataset(private val service:CategoryService):BeanDataset(){
    fun detail(context:Context):Any {SettingsAccess.actor(context);val p=context.getParam("jobCategory","detail").orEmpty();JobRules.rejectUnknown(p,setOf("id"));return mapOf("data" to service.detail(JobRules.positiveId(p["id"])))}
    fun save(context:Context):Any=mapOf("data" to service.save(context.getParam("jobCategory","save").orEmpty(),SettingsAccess.actor(context)))
    fun delete(context:Context):Any=mapOf("data" to service.delete(context.getParam("jobCategory","delete").orEmpty(),SettingsAccess.actor(context)))
    fun options(context:Context):Any {SettingsAccess.actor(context);return mapOf("data" to service.options())}
}
