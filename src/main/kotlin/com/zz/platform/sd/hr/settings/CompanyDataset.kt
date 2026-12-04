package com.zz.platform.sd.hr.settings

import com.zz.platform.sd.core.annotation.*
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component

@Component
class CompanyService {
    private val columns="id,name,summary,content,contact,addresses::text as addresses,status,archived,revision,version_no,published_at,found_time"
    private fun profile(db:AnylineService<*>,id:Long,lock:Boolean=false):Map<String,Any?> {
        val row=RecruitmentDb.row(db,"hr_company_profile",id,columns,lock)
        if(row["archived"]==true)JobRules.fail("公司介绍不存在",404)
        return row+("addresses" to CompanyAddresses.decode(row["addresses"]))
    }
    fun list():List<Map<String,Any?>> = RecruitmentDb.query("select id,name,summary,status,revision,version_no,published_at,found_time from hr_company_profile where tenant_id=? and application_id=? and archived=false order by found_time desc,id desc limit 100",RecruitmentDb.scope)
    fun detail(id:Long)=profile(RecruitmentDb.db(),id)
    fun current():Map<String,Any?>?=RecruitmentDb.query("select name,summary,content,contact,version_no,published_at from hr_company_profile where tenant_id=? and application_id=? and archived=false and status='published' order by version_no desc limit 1",RecruitmentDb.scope).firstOrNull()
    fun save(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","name","summary","content","contact","addresses"))
        val data=mapOf("name" to RecruitmentRules.text(input,"name",120,true),"summary" to RecruitmentRules.text(input,"summary",500),"content" to RecruitmentRules.text(input,"content",30000,true),"contact" to RecruitmentRules.text(input,"contact",300))+(if(input.containsKey("addresses"))mapOf("addresses" to RecruitmentDb.encode(CompanyAddresses.validate(input["addresses"])))else emptyMap())
        val id=RecruitmentDb.tx{db->if(input["id"]==null)RecruitmentDb.insert(db,"hr_company_profile",data+mapOf("status" to "draft","revision" to 1,"versionNo" to 0),actor)
            else{val id=JobRules.positiveId(input["id"]);val old=profile(db,id,true);RecruitmentRules.checkRevision(old,input);if(old["status"]!="draft")JobRules.fail("发布内容不能覆盖，请新建版本",409);RecruitmentDb.update(db,"hr_company_profile",id,data+("revision" to old["revision"].toString().toInt()+1),actor);id}}
        return detail(id)
    }
    fun publish(input:Map<String,Any?>,actor:RecruitmentDb.Actor,withdraw:Boolean=false):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision"));val id=JobRules.positiveId(input["id"])
        return RecruitmentDb.tx{db->RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("company-profile:${RecruitmentDb.scope}"));val old=profile(db,id,true);RecruitmentRules.checkRevision(old,input)
            if(old["status"]!=if(withdraw)"published"else"draft")JobRules.fail("内容状态已变化，请刷新",409)
            val version=if(withdraw)old["versionNo"].toString().toInt()else RecruitmentDb.query(db,"select coalesce(max(version_no),0) as n from hr_company_profile where tenant_id=? and application_id=?",RecruitmentDb.scope).first()["n"].toString().toInt()+1
            if(!withdraw)RecruitmentDb.updateWhere(db,"hr_company_profile",mapOf("status" to "withdrawn"),"status='published'",emptyList(),actor,true)
            RecruitmentDb.update(db,"hr_company_profile",id,mapOf("status" to if(withdraw)"withdrawn"else"published","versionNo" to version,"publishedAt" to if(withdraw)old["publishedAt"]?.let{RecruitmentDb.instant(it)}else RecruitmentDb.now(),"revision" to old["revision"].toString().toInt()+1),actor)
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "company_profile","entityId" to id,"operation" to if(withdraw)"withdraw"else"publish","reason" to "公司介绍版本发布管理","metadata" to RecruitmentDb.encode(mapOf("versionNo" to version))),actor)
            mapOf("id" to id.toString(),"versionNo" to version,"status" to if(withdraw)"withdrawn"else"published")}
    }
    fun delete(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> = RecruitmentDb.tx{db->deleteInTransaction(input,actor,db)}
    internal fun deleteInTransaction(input:Map<String,Any?>,actor:RecruitmentDb.Actor,db:AnylineService<*>):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision"));val id=JobRules.positiveId(input["id"])
        RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("company-profile:${RecruitmentDb.scope}"))
        val old=profile(db,id,true);RecruitmentRules.checkRevision(old,input)
        if(old["status"]=="published")JobRules.fail("请先撤下当前发布的公司介绍，再删除",409)
        RecruitmentDb.update(db,"hr_company_profile",id,mapOf("archived" to true,"revision" to old["revision"].toString().toInt()+1),actor)
        RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "company_profile","entityId" to id,"operation" to "archive_company_profile","reason" to "删除未发布的公司介绍，保留原内容及版本","metadata" to RecruitmentDb.encode(mapOf("name" to old["name"],"status" to old["status"],"versionNo" to old["versionNo"],"revision" to old["revision"]))),actor)
        return mapOf("id" to id.toString(),"deleted" to true)
    }
}

@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="company",datasetIds=["list","detail","save","publish","withdraw","delete","current"])
@Component
class CompanyDataset(private val service:CompanyService):BeanDataset(){
    private fun actor(c:Context):RecruitmentDb.Actor{if(c.zzUrl.menuId!="companyProfile")JobRules.fail("公司介绍入口无效",403);return SettingsAccess.actor(c)}
    private fun p(c:Context,id:String)=c.getParam("company",id).orEmpty()
    fun list(c:Context):Any{actor(c);JobRules.rejectUnknown(p(c,"list"),emptySet());return mapOf("data" to service.list())}
    fun detail(c:Context):Any{actor(c);val input=p(c,"detail");JobRules.rejectUnknown(input,setOf("id"));return mapOf("data" to service.detail(JobRules.positiveId(input["id"])))}
    fun save(c:Context):Any=mapOf("data" to service.save(p(c,"save"),actor(c)))
    fun publish(c:Context):Any=mapOf("data" to service.publish(p(c,"publish"),actor(c)))
    fun withdraw(c:Context):Any=mapOf("data" to service.publish(p(c,"withdraw"),actor(c),true))
    fun delete(c:Context):Any=mapOf("data" to service.delete(p(c,"delete"),actor(c)))
    fun current(c:Context):Any{
        if(c.zzUrl.applicationId!="hr"||c.zzUrl.clientId!="h5"||c.zzUrl.menuId!="companyPortal"||c.zzUrl.buttonId!="detail"||PlatformHolder.getTenant()!=JobAccess.TENANT||!PlatformHolder.getNoSession())JobRules.fail("公司公开入口无效",403)
        JobRules.rejectUnknown(p(c,"current"),emptySet());return mapOf("data" to service.current())
    }
}
