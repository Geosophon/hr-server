package com.zz.platform.sd.hr.offer

import com.zz.platform.sd.core.annotation.*
import com.zz.platform.sd.core.dataset.*
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.noear.solon.Solon
import org.noear.solon.annotation.Component

object OfferAccess {
    fun actor(c:Context):RecruitmentDb.Actor {
        if(!Solon.cfg().getBool("hr.recruitment.enabled",false)||!Solon.cfg().getBool("hr.offer.enabled",true)&&c.zzUrl.buttonId !in setOf("search","templates","detail","offerDetail","templateDetail","options","preview","download"))JobRules.fail("Offer 流程暂时维护中",503)
        if(c.zzUrl.menuId !in setOf("offerList","applicationList"))JobRules.fail("Offer 管理入口无效",403)
        return HrAccess.actor(c)
    }
}
@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="offer",datasetIds=["interviewRecord","resumeDownload","documentExport","documentStatus","options","applications","detail","save","preview","submitApproval","returnApproval","rejectApproval","approve","send","recordResponse","revoke","reopen","cancelAcceptance","exitToInterview","templateDetail","saveTemplate","setTemplateStatus","prepareAttachment","download"])
@Component
class OfferDataset(private val service:OfferService,private val documents:OfferDocumentJobs):BeanDataset() {
    private fun p(c:Context,id:String):Map<String,Any?> {OfferAccess.actor(c);return c.getParam("offer",id).orEmpty()}
    private fun a(c:Context)=OfferAccess.actor(c)
    fun documentExport(c:Context):Any=mapOf("data" to documents.create(p(c,"documentExport"),a(c)))
    fun documentStatus(c:Context):Any=mapOf("data" to documents.status(p(c,"documentStatus"),a(c)))
    fun options(c:Context):Any {JobRules.rejectUnknown(p(c,"options"),emptySet());return mapOf("data" to service.options(a(c)))}
    fun applications(c:Context):Any=mapOf("data" to service.applications(p(c,"applications"),a(c)))
    fun interviewRecord(c:Context):Any=mapOf("data" to service.interviewRecord(p(c,"interviewRecord"),a(c)))
    fun resumeDownload(c:Context):Any=mapOf("data" to service.resumeDownload(p(c,"resumeDownload"),a(c)))
    fun detail(c:Context):Any=mapOf("data" to service.detail(p(c,"detail"),a(c)))
    fun save(c:Context):Any=mapOf("data" to service.save(p(c,"save"),a(c)))
    fun preview(c:Context):Any=mapOf("data" to service.preview(p(c,"preview"),a(c)))
    fun submitApproval(c:Context):Any=mapOf("data" to service.submitApproval(p(c,"submitApproval"),a(c)))
    fun returnApproval(c:Context):Any=mapOf("data" to service.approvalAction(p(c,"returnApproval"),a(c),"returnApproval"))
    fun rejectApproval(c:Context):Any=mapOf("data" to service.approvalAction(p(c,"rejectApproval"),a(c),"rejectApproval"))
    fun approve(c:Context):Any=mapOf("data" to service.approve(p(c,"approve"),a(c)))
    fun send(c:Context):Any=mapOf("data" to service.send(p(c,"send"),a(c)))
    fun recordResponse(c:Context):Any=mapOf("data" to service.respond(p(c,"recordResponse"),a(c),true))
    fun revoke(c:Context):Any=mapOf("data" to service.change(p(c,"revoke"),a(c),"revoke"))
    fun reopen(c:Context):Any=mapOf("data" to service.change(p(c,"reopen"),a(c),"reopen"))
    fun cancelAcceptance(c:Context):Any=mapOf("data" to service.change(p(c,"cancelAcceptance"),a(c),"cancelAcceptance"))
    fun exitToInterview(c:Context):Any=mapOf("data" to service.change(p(c,"exitToInterview"),a(c),"exitToInterview"))
    fun templateDetail(c:Context):Any=mapOf("data" to service.templateDetail(p(c,"templateDetail"),a(c)))
    fun saveTemplate(c:Context):Any=mapOf("data" to service.saveTemplate(p(c,"saveTemplate"),a(c)))
    fun setTemplateStatus(c:Context):Any=mapOf("data" to service.setTemplateStatus(p(c,"setTemplateStatus"),a(c)))
    fun prepareAttachment(c:Context):Any=mapOf("data" to service.prepareAttachment(p(c,"prepareAttachment"),a(c)))
    fun download(c:Context):Any=mapOf("data" to service.download(p(c,"download"),a(c)))
}
abstract class OfferList(private val templates:Boolean):SqlDataset() {
    private val current=ThreadLocal<RecruitmentDb.Actor>()
    override fun execute(c:Context):Any? {
        val actor=OfferAccess.actor(c)
        HrAccess.requireEmployee(actor)
        val key=if(templates)"templates"else"list";val input=c.getParam("offer",key).orEmpty()
        JobRules.rejectUnknown(input,setOf("requireConfig","page","pageSize","keyword","state","approvalStatus","jobId","ownerId","sentFrom","sentTo"))
        val clean=input.toMutableMap();clean["page"]=JobRules.integer(input["page"]?:1,"页码",1,10000);clean["pageSize"]=JobRules.integer(input["pageSize"]?:20,"每页条数",1,100)
        for(field in listOf("keyword","state","approvalStatus"))RecruitmentRules.text(input,field,120)
        for(field in listOf("jobId","ownerId"))if(!input[field]?.toString().isNullOrBlank())clean[field]=JobRules.positiveId(input[field])else clean.remove(field)
        for(field in listOf("sentFrom","sentTo"))if(!input[field]?.toString().isNullOrBlank())clean[field]=RecruitmentDb.instant(input[field])else clean.remove(field)
        c.param["offer.$key"]=clean;current.set(actor)
        try{
            val result=super.execute(c)
            if(templates||result !is Map<*,*>)return result
            val rows=result["data"] as? List<*>?:return result
            val enriched=result+mapOf("data" to OfferApproval.listRows(rows.map{RecruitmentDb.jsonMap(it)},actor))
            c.setResult("offer","list",enriched)
            return enriched
        }finally{current.remove()}
    }
    override fun getConditions():ConditionConfig {
        val actor=current.get()?:JobRules.fail("列表上下文无效",403)
        return ConditionConfig(items=super.getConditions()?.items.orEmpty()+listOf(ConditionItem(var_="t1.tenant_id",values=listOf("zz")),ConditionItem(var_="t1.application_id",values=listOf("hr")))+if(templates)emptyList()else HrAccess.conditions("t1.job_id",actor,OfferApprovalRules.readers)+listOf(ConditionItem(var_="a.archived",values=listOf(false))))
    }
}
@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="offer",datasetIds=["list"])
@Component class Offers:OfferList(false)
@Dataset(type=DatasetType.SQL,applicationId="hr",modelId="offer",datasetIds=["templates"])
@Component class OfferTemplates:OfferList(true)
