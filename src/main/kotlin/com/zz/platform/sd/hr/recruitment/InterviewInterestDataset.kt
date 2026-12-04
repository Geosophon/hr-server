package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.annotation.*
import com.zz.platform.sd.core.dataset.*
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.interviewer.AvailableSlotService
import com.zz.platform.sd.hr.interviewer.InterviewerService
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.noear.solon.annotation.Component

@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="interviewInterest",datasetIds=["list"])
@Component
class ResumePoolList:SqlDataset(){
    override fun execute(context:Context):Any? {
        val actor=HrAccess.actor(context);InterviewInterests.requireInterviewer(actor);InterviewInterests.requireReady()
        val p=context.getParam("interviewInterest","list").orEmpty()
        JobRules.rejectUnknown(p,setOf("page","pageSize","requireConfig","keyword","location","education","school","major","screenedTimeRange"))
        RecruitmentRules.text(p,"keyword",120)
        context.param["interviewInterest.list"]=(p-"screenedTimeRange")+ResumePoolFields.filters(p)+mapOf("location" to RecruitmentRules.text(p,"location",120),"page" to JobRules.integer(p["page"]?:1,"页码",1,10000),"pageSize" to JobRules.integer(p["pageSize"]?:20,"每页条数",1,100))
        @Suppress("UNCHECKED_CAST")
        val result=super.execute(context) as Map<String,Any?>
        @Suppress("UNCHECKED_CAST")
        val rows=result["data"] as? List<Map<String,Any?>>?:emptyList()
        val decorated=result+("data" to InterviewInterests.decorate(rows,actor,true).map(ResumePoolFields::display))
        context.setResult(modelId,datasetId,decorated)
        return decorated
    }
    override fun getConditions()=ConditionConfig(items=super.getConditions()?.items.orEmpty()+listOf(
        ConditionItem(var_="t1.tenant_id",values=listOf(RecruitmentDb.scope[0])),
        ConditionItem(var_="t1.application_id",values=listOf("hr")),
        ConditionItem(var_="(case when ${InterviewInterests.poolSql("t1")} then 1 else 0 end)",values=listOf(1))))
}

@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="interviewInterest",datasetIds=["detail","download","express","withdraw","people","prepare"])
@Component
class InterviewInterestDataset(private val assets:AssetService,private val interviewers:InterviewerService,private val slots:AvailableSlotService):BeanDataset(){
    private fun p(c:Context,id:String)=c.getParam("interviewInterest",id).orEmpty()
    fun detail(c:Context):Any=mapOf("data" to InterviewInterests.detail(p(c,"detail"),HrAccess.actor(c),assets))
    fun download(c:Context):Any{
        val input=p(c,"download");JobRules.rejectUnknown(input,setOf("id","assetId"))
        return mapOf("data" to assets.downloadTicket(JobRules.positiveId(input["assetId"]),HrAccess.actor(c),resumePoolId=JobRules.positiveId(input["id"])))
    }
    fun express(c:Context):Any=mapOf("data" to InterviewInterests.change(p(c,"express"),HrAccess.actor(c),true))
    fun withdraw(c:Context):Any=mapOf("data" to InterviewInterests.change(p(c,"withdraw"),HrAccess.actor(c),false))
    fun people(c:Context):Any=mapOf("data" to InterviewInterests.people(p(c,"people"),HrAccess.actor(c),interviewers,slots))
    fun prepare(c:Context):Any=mapOf("data" to InterviewInterests.prepare(p(c,"prepare"),HrAccess.actor(c),interviewers,slots))
}
