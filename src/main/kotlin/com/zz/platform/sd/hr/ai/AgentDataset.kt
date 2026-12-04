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

@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="agent",datasetIds=["list"])
@Component
class AgentListDataset:SqlDataset(){
    override fun execute(context:Context):Any? {SettingsAccess.actor(context);val p=context.getParam("agent","list").orEmpty();JobRules.rejectUnknown(p,setOf("page","pageSize","requireConfig","name","kind"))
        if(p["name"]?.toString().orEmpty().length>120||p["kind"]?.toString().orEmpty().let{it.isNotBlank()&&it !in AgentContracts.names})JobRules.fail("智能体筛选无效",400)
        context.param["agent.list"]=p+mapOf("page" to JobRules.integer(p["page"]?:1,"页码",1,100000),"pageSize" to JobRules.integer(p["pageSize"]?:20,"每页数量",1,100));return super.execute(context)}
    override fun getConditions()=ConditionConfig(items=super.getConditions()?.items.orEmpty()+listOf(ConditionItem(var_="t1.tenant_id",values=listOf(JobAccess.TENANT)),ConditionItem(var_="t1.application_id",values=listOf("hr"))))
}
@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="agent",datasetIds=["detail","save","test","preview","publish","disable","enable","history","defaults","capacitySave","queue","taskCancel","taskRetry","taskReconcile"])
@Component
class AgentDataset(private val service:AgentService,private val previewService:AgentPreviewService,private val queueService:AgentQueueService,private val operations:AgentOperationService):BeanDataset(){
    private fun input(c:Context,id:String)=c.getParam("agent",id).orEmpty()
    fun detail(c:Context):Any{SettingsAccess.actor(c);val p=input(c,"detail");JobRules.rejectUnknown(p,setOf("id","callPage"));return mapOf("data" to service.detail(JobRules.positiveId(p["id"]),JobRules.integer(p["callPage"]?:1,"调用记录页码",1,100000))+("operations" to operations.list(JobRules.positiveId(p["id"]))))}
    fun save(c:Context):Any=mapOf("data" to service.save(input(c,"save"),SettingsAccess.actor(c)))
    fun test(c:Context):Any=mapOf("data" to operations.submit("test",input(c,"test"),SettingsAccess.actor(c)))
    fun preview(c:Context):Any {val actor=SettingsAccess.actor(c);return mapOf("data" to previewService.submit(input(c,"preview"),actor))}
    fun publish(c:Context):Any=mapOf("data" to operations.submit("publish",input(c,"publish"),SettingsAccess.actor(c)))
    fun disable(c:Context):Any=mapOf("data" to service.disable(input(c,"disable"),SettingsAccess.actor(c)))
    fun enable(c:Context):Any=mapOf("data" to service.enable(input(c,"enable"),SettingsAccess.actor(c)))
    fun history(c:Context):Any{SettingsAccess.actor(c);val p=input(c,"history");JobRules.rejectUnknown(p,setOf("id"));return mapOf("data" to service.history(JobRules.positiveId(p["id"])))}
    fun capacitySave(c:Context):Any=mapOf("data" to service.capacitySave(input(c,"capacitySave"),SettingsAccess.actor(c)))
    fun queue(c:Context):Any {SettingsAccess.actor(c);val p=input(c,"queue");JobRules.rejectUnknown(p,setOf("id","page","state"));val id=JobRules.positiveId(p["id"]);service.row(id);val state=p["state"]?.toString()?.takeIf{it.isNotBlank()};if(state!=null&&state !in setOf("queued","running","completed"))JobRules.fail("队列状态无效",400);return mapOf("data" to queueService.list(id,JobRules.integer(p["page"]?:1,"页码",1,100000),state)+("operations" to operations.list(id)))}
    fun taskCancel(c:Context):Any {SettingsAccess.actor(c);val p=input(c,"taskCancel");JobRules.rejectUnknown(p,setOf("id","revision"));queueService.cancel(JobRules.positiveId(p["id"]),JobRules.integer(p["revision"],"修订号",1,Int.MAX_VALUE));return mapOf("data" to mapOf("saved" to true))}
    fun taskRetry(c:Context):Any {val actor=SettingsAccess.actor(c);val p=input(c,"taskRetry");JobRules.rejectUnknown(p,setOf("id","revision","requestKey"));return mapOf("data" to queueService.retry(p,actor))}
    fun taskReconcile(c:Context):Any {val actor=SettingsAccess.actor(c);val p=input(c,"taskReconcile");JobRules.rejectUnknown(p,setOf("id","revision","note","safeToRetry"));queueService.reconcile(p,actor);return mapOf("data" to mapOf("saved" to true))}
    fun defaults(c:Context):Any{SettingsAccess.actor(c);return mapOf("data" to service.defaults)}
}
