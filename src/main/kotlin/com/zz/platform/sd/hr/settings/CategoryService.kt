package com.zz.platform.sd.hr.settings

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.recruitment.RecruitmentRules
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component

@Component
class CategoryService {
    private val columns="id,parent_id,code,name,status,archived,sort_order,revision"
    private fun category(db:AnylineService<*>,id:Long,locked:Boolean=false):Map<String,Any?> {
        val row=RecruitmentDb.row(db,"hr_job_category",id,columns,locked)
        if(row["archived"]==true)JobRules.fail("职位分类不存在",404)
        return row
    }
    fun lock(db:AnylineService<*>) {RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("hr:${RecruitmentDb.scope[0]}:categories"))}
    fun detail(id:Long)=category(RecruitmentDb.db(),id)
    fun options():List<Map<String,Any?>> = RecruitmentDb.query("select c.id,c.name,c.parent_id,p.name as parent_name from hr_job_category c left join hr_job_category p on p.id=c.parent_id and p.tenant_id=c.tenant_id and p.application_id=c.application_id where c.tenant_id=? and c.application_id=? and c.archived=false and c.status='enabled' and (c.parent_id is null or p.status='enabled' and p.archived=false) order by coalesce(p.sort_order,c.sort_order),c.sort_order,c.id limit 1000",RecruitmentDb.scope).map {
        mapOf("value" to it["id"],"label" to listOfNotNull(it["parentName"],it["name"]).joinToString(" / "),"parentId" to it["parentId"])
    }
    fun save(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","parentId","code","name","status","sortOrder"))
        val id=input["id"]?.let{JobRules.positiveId(it)}
        val parentId=input["parentId"]?.toString()?.takeIf{it.isNotBlank()}?.let{JobRules.positiveId(it,"父分类")}
        val code=RecruitmentRules.text(input,"code",64,true)
        if(!Regex("[a-z][a-z0-9_]{1,63}").matches(code))JobRules.fail("分类编号须为2–64位小写字母、数字或下划线",400)
        val name=RecruitmentRules.text(input,"name",100,true)
        val status=input["status"]?.toString()?:"enabled"
        if(status !in setOf("enabled","disabled"))JobRules.fail("分类状态无效",400)
        val order=JobRules.integer(input["sortOrder"]?:0,"排序",0,999999)
        return RecruitmentDb.tx{db->
            lock(db)
            val old=id?.let{category(db,it,true)}
            if(old!=null){if(old["revision"].toString().toInt()!=JobRules.revision(input))JobRules.fail("分类已修改，请重新加载",409);if(old["code"]!=code)JobRules.fail("分类编号不可修改",400)}
            else if(input.containsKey("expectedRevision"))JobRules.fail("新增分类不需要修订号",400)
            if(parentId!=null){
                if(parentId==id)JobRules.fail("分类不能以自身为父节点",400)
                val parent=category(db,parentId,true)
                if(parent["parentId"]!=null)JobRules.fail("职位分类最多两级",400)
                if(status=="enabled" && parent["status"]!="enabled")JobRules.fail("父分类已停用",409)
            }
            if(id!=null){
                val children=RecruitmentDb.query(db,"select id,status from hr_job_category where tenant_id=? and application_id=? and parent_id=? and archived=false",RecruitmentDb.scope+id)
                if(parentId!=null && children.isNotEmpty())JobRules.fail("含子分类的节点不能移动到二级",409)
                if(status=="disabled" && children.any{it["status"]=="enabled"})JobRules.fail("请先停用有效子分类",409)
            }
            val duplicate=RecruitmentDb.query(db,"select id from hr_job_category where tenant_id=? and application_id=? and code=?",RecruitmentDb.scope+code).firstOrNull()
            if(duplicate!=null && duplicate["id"].toString()!=id?.toString())JobRules.fail("分类编号已存在",409)
            val data=mapOf("parentId" to parentId,"code" to code,"name" to name,"status" to status,"sortOrder" to order)
            val result=if(id==null)RecruitmentDb.insert(db,"hr_job_category",data+("revision" to 1),actor) else {RecruitmentDb.update(db,"hr_job_category",id,data+("revision" to old!!["revision"].toString().toInt()+1),actor);id}
            RecruitmentDb.row(db,"hr_job_category",result,columns)
        }
    }
    fun delete(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> = RecruitmentDb.tx{db->deleteInTransaction(input,actor,db)}
    internal fun deleteInTransaction(input:Map<String,Any?>,actor:RecruitmentDb.Actor,db:AnylineService<*>):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision"));val id=JobRules.positiveId(input["id"])
        lock(db);val old=category(db,id,true);RecruitmentRules.checkRevision(old,input)
        if(RecruitmentDb.query(db,"select id from hr_job_category where tenant_id=? and application_id=? and parent_id=? and archived=false limit 1",RecruitmentDb.scope+id).isNotEmpty())JobRules.fail("请先删除子分类，再删除此分类",409)
        if(RecruitmentDb.query(db,"select id from hr_job where tenant_id=? and application_id=? and category_id=? and archived=false limit 1",RecruitmentDb.scope+id).isNotEmpty())JobRules.fail("分类仍被职位引用，请先调整职位分类",409)
        RecruitmentDb.update(db,"hr_job_category",id,mapOf("archived" to true,"status" to "disabled","revision" to old["revision"].toString().toInt()+1),actor)
        RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "job_category","entityId" to id,"operation" to "archive_category","reason" to "删除无有效子分类及业务引用的职位分类，保留历史记录","metadata" to RecruitmentDb.encode(old)),actor)
        return mapOf("id" to id.toString(),"deleted" to true)
    }
    fun jobCategory(db:AnylineService<*>,id:Long):String {
        val category=category(db,id)
        if(category["status"]!="enabled")JobRules.fail("职位分类已停用",400)
        if(RecruitmentDb.query(db,"select id from hr_job_category where tenant_id=? and application_id=? and parent_id=? and status='enabled' limit 1",RecruitmentDb.scope+id).isNotEmpty())JobRules.fail("请选择具体子分类",400)
        val parent=category["parentId"]?.let{this.category(db,JobRules.positiveId(it))}
        if(parent!=null && parent["status"]!="enabled")JobRules.fail("职位父分类已停用",400)
        return listOfNotNull(parent?.get("name"),category["name"]).joinToString(" / ")
    }
}
