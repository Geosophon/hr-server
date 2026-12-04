package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.dataset.ConditionConfig
import com.zz.platform.sd.core.dataset.ConditionItem
import com.zz.platform.sd.core.dataset.SqlDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.settings.SettingsAccess
import org.noear.solon.annotation.Component

@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="llmModel",datasetIds=["list"])
@Component
class ModelListDataset:SqlDataset(){
    override fun execute(context:Context):Any? {
        SettingsAccess.actor(context);val p=context.getParam("llmModel","list").orEmpty()
        JobRules.rejectUnknown(p,setOf("page","pageSize","requireConfig","name","status"))
        if(p["name"]?.toString().orEmpty().length>120 || p["status"]?.toString().orEmpty() !in setOf("","enabled","disabled"))JobRules.fail("模型筛选条件无效",400)
        context.param["llmModel.list"]=p+mapOf("page" to JobRules.integer(p["page"]?:1,"页码",1,100000),"pageSize" to JobRules.integer(p["pageSize"]?:20,"每页数量",1,100))
        return super.execute(context)
    }
    override fun getConditions()=ConditionConfig(items=super.getConditions()?.items.orEmpty()+listOf(ConditionItem(var_="t1.tenant_id",values=listOf(JobAccess.TENANT)),ConditionItem(var_="t1.application_id",values=listOf("hr"))))
}
@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="llmModel",datasetIds=["detail","save","test","options","defaults"])
@Component
class ModelDataset(private val service:ModelService):BeanDataset(){
    fun detail(context:Context):Any{SettingsAccess.actor(context);val p=context.getParam("llmModel","detail").orEmpty();JobRules.rejectUnknown(p,setOf("id"));return mapOf("data" to service.detail(JobRules.positiveId(p["id"])))}
    fun save(context:Context):Any=mapOf("data" to service.save(context.getParam("llmModel","save").orEmpty(),SettingsAccess.actor(context)))
    fun test(context:Context):Any=mapOf("data" to service.test(context.getParam("llmModel","test").orEmpty(),SettingsAccess.actor(context)))
    fun options(context:Context):Any{SettingsAccess.actor(context);return mapOf("data" to service.options())}
    fun defaults(context:Context):Any{SettingsAccess.actor(context);return mapOf("data" to service.defaults)}
}
