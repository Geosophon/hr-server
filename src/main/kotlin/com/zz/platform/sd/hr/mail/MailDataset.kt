package com.zz.platform.sd.hr.mail

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.*
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import com.zz.platform.sd.hr.settings.SettingsAccess
import org.noear.solon.annotation.Component
import org.anyline.entity.Compare
import java.math.BigDecimal
import java.time.LocalDateTime
import java.time.ZoneOffset

@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="mailConnection",datasetIds=["list"])
@Component
class MailConnectionListDataset:SqlDataset(){
    override fun execute(context:Context):Any? {SettingsAccess.actor(context);val input=context.getParam("mailConnection","list").orEmpty();JobRules.rejectUnknown(input,setOf("page","pageSize","requireConfig","name"));context.param["mailConnection.list"]=input+mapOf("page" to JobRules.integer(input["page"]?:1,"页码",1,10000),"pageSize" to JobRules.integer(input["pageSize"]?:20,"每页数量",1,100));return super.execute(context)}
    override fun getConditions()=ConditionConfig(items=super.getConditions()?.items.orEmpty()+listOf(ConditionItem(var_="t1.tenant_id",values=listOf(JobAccess.TENANT)),ConditionItem(var_="t1.application_id",values=listOf("hr"))))
}
@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="mailCapture",datasetIds=["list"])
@Component
class MailCaptureListDataset:SqlDataset(){
    private val actor=ThreadLocal<RecruitmentDb.Actor>()
    private val filters=ThreadLocal<Map<String,Any?>>()
    // The generic condition JSON serializes timestamp values as numbers. Compare UTC
    // epoch seconds explicitly so both operands retain their type across that boundary.
    private fun epoch(value:Any):BigDecimal {
        val time=value as LocalDateTime
        return BigDecimal.valueOf(time.toEpochSecond(ZoneOffset.UTC)).add(BigDecimal.valueOf(time.nano.toLong(),9))
    }
    override fun execute(context:Context):Any? {
        val employee=RecruitmentAccess.admin(context);HrAccess.requireEmployee(employee)
        val input=context.getParam("mailCapture","list").orEmpty()
        JobRules.rejectUnknown(input,setOf("page","pageSize","requireConfig","subject","state","connectionId","fromAt","toAt"))
        val from=input["fromAt"]?.toString()?.takeIf{it.isNotBlank()}?.let{RecruitmentDb.instant(it)}
        val to=input["toAt"]?.toString()?.takeIf{it.isNotBlank()}?.let{RecruitmentDb.instant(it)}
        if(from!=null&&to!=null&&from>to)JobRules.fail("采集起止时间顺序无效",400)
        // These filters are validated above and bound by getConditions, not by the generic input mapper.
        context.param["mailCapture.list"]=(input-setOf("fromAt","toAt","connectionId"))+mapOf("page" to JobRules.integer(input["page"]?:1,"页码",1,10000),"pageSize" to JobRules.integer(input["pageSize"]?:20,"每页数量",1,100))
        actor.set(employee);filters.set(mapOf("from" to from,"to" to to,"connection" to input["connectionId"]?.toString()?.takeIf{it.isNotBlank()}?.let{JobRules.positiveId(it)}))
        return try{super.execute(context)}finally{actor.remove();filters.remove()}
    }
    override fun getConditions():ConditionConfig {
        val employee=actor.get()?:JobRules.fail("采集查询缺少可信身份",403)
        val range=filters.get().orEmpty()
        val items=super.getConditions()?.items.orEmpty()+listOfNotNull(
            ConditionItem(var_="t1.tenant_id",values=listOf(JobAccess.TENANT)),
            ConditionItem(var_="t1.application_id",values=listOf("hr")),
            range["connection"]?.let{ConditionItem(var_="t1.connection_id",values=listOf(it))},
            range["from"]?.let{ConditionItem(var_="extract(epoch from t1.found_time)",compare=Compare.GREAT_EQUAL.code,values=listOf(epoch(it)))},
            range["to"]?.let{ConditionItem(var_="extract(epoch from t1.found_time)",compare=Compare.LESS_EQUAL.code,values=listOf(epoch(it)))})
        return ConditionConfig(items=items+if(HrAccess.root(employee))emptyList()else listOf(ConditionItem(var_="c.owner_id",values=listOf(employee.id))))
    }
}
@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="mailConnection",datasetIds=["detail","save","test","folders","enable","disable","sync","resync","owners"])
@Component
class MailConnectionDataset(private val service:MailConnectionService):BeanDataset(){
    private fun input(c:Context,id:String)=c.getParam("mailConnection",id).orEmpty()
    fun detail(c:Context):Any {SettingsAccess.actor(c);return mapOf("data" to service.detail(JobRules.positiveId(input(c,"detail")["id"])))}
    fun save(c:Context):Any=mapOf("data" to service.save(input(c,"save"),SettingsAccess.actor(c)))
    fun test(c:Context):Any=mapOf("data" to service.test(input(c,"test"),SettingsAccess.actor(c)))
    fun folders(c:Context):Any=mapOf("data" to service.test(input(c,"folders"),SettingsAccess.actor(c),true))
    fun owners(c:Context):Any {SettingsAccess.actor(c);return mapOf("data" to mapOf("employees" to service.owners(),"defaults" to mapOf("name" to "招聘邮箱","email" to "","host" to "imap.exmail.qq.com","port" to 993,"folder" to "INBOX","ownerId" to "","captureMode" to "new_only","intervalSeconds" to 300,"rulesConfig" to MailTitleRules.defaults),"captureEnabled" to org.noear.solon.Solon.cfg().getBool("hr.mail-capture.enabled",false)))}
    private fun action(c:Context,id:String)=mapOf("data" to service.action(id,input(c,id),SettingsAccess.actor(c)))
    fun enable(c:Context):Any=action(c,"enable")
    fun disable(c:Context):Any=action(c,"disable")
    fun sync(c:Context):Any=action(c,"sync")
    fun resync(c:Context):Any=action(c,"resync")
}
@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="mailCapture",datasetIds=["detail","retry","judge","transfer","download","jobs","connections"])
@Component
class MailCaptureDataset(private val service:MailCaptureService,private val bridge:MailIntakeBridge):BeanDataset(){
    private fun input(c:Context,id:String)=c.getParam("mailCapture",id).orEmpty()
    fun detail(c:Context):Any=mapOf("data" to service.detail(JobRules.positiveId(input(c,"detail")["id"]),RecruitmentAccess.admin(c)))
    fun retry(c:Context):Any=mapOf("data" to service.action("retry",input(c,"retry"),RecruitmentAccess.admin(c)))
    fun judge(c:Context):Any=mapOf("data" to service.action("judge",input(c,"judge"),RecruitmentAccess.admin(c)))
    fun transfer(c:Context):Any=mapOf("data" to bridge.transfer(input(c,"transfer"),RecruitmentAccess.admin(c)))
    fun download(c:Context):Any=mapOf("data" to service.download(input(c,"download"),RecruitmentAccess.admin(c),org.noear.solon.core.handle.Context.current().header("sessionId").orEmpty()))
    fun jobs(c:Context):Any=mapOf("data" to service.jobs(RecruitmentAccess.admin(c)))
    fun connections(c:Context):Any=mapOf("data" to service.connections(RecruitmentAccess.admin(c)))
}
