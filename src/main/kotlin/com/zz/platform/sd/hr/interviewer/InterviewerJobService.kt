package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component

/** One association for all three editors. Publication never writes this association. */
@Component
class InterviewerJobService {
    fun lock(db:AnylineService<*>) {
        RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("hr:${RecruitmentDb.scope[0]}:interviewers"))
    }
    fun requireReady(db:AnylineService<*> = RecruitmentDb.db()) {
        val exists=RecruitmentDb.query(db,"select to_regclass('hr_interviewer_job') is not null and to_regclass('hr_interviewer_job_migration') is not null as ready").single()["ready"]==true
        if(!exists)JobRules.fail("职位面试官配置尚未升级，请联系管理员执行迁移",503)
        val ready=RecruitmentDb.query(db,"select exists(select 1 from hr_interviewer_job_migration where tenant_id=? and application_id=?) or not exists(select 1 from hr_interviewer_category where tenant_id=? and application_id=? and enabled=true) as ready",RecruitmentDb.scope+RecruitmentDb.scope).single()["ready"]==true
        if(!ready)JobRules.fail("原分类面试范围尚未迁移核对，请联系管理员完成职位配置迁移",503)
    }
    fun jobIds(db:AnylineService<*>,interviewer:Long):List<String> = RecruitmentDb.query(db,"select job_id from hr_interviewer_job where tenant_id=? and application_id=? and interviewer_id=? and enabled=true order by job_id",RecruitmentDb.scope+interviewer).map{it["jobId"].toString()}
    fun jobOptions():List<Map<String,Any?>> {
        requireReady()
        val rows=RecruitmentDb.query("select j.id,j.title,j.job_code,j.status,j.archived,j.category_id,j.category_name from hr_job j where j.tenant_id=? and j.application_id=? and (j.archived=false or exists(select 1 from hr_interviewer_job ij where ij.tenant_id=j.tenant_id and ij.application_id=j.application_id and ij.job_id=j.id and ij.enabled=true)) order by j.archived,j.title,j.id limit 2001",RecruitmentDb.scope)
        if(rows.size>2000)JobRules.fail("职位数量超过选择上限，请联系管理员整理职位后重试",413)
        val statuses=mapOf("draft" to "草稿","published" to "招聘中","closed" to "已撤销")
        return rows.map{it+mapOf("value" to it["id"].toString(),"label" to "${it["title"]}（${it["jobCode"]} · ${if(it["archived"]==true)"已删除" else statuses[it["status"]]}）")}
    }
    fun matchedIds(db:AnylineService<*>,job:Long):Set<Long> {
        requireReady(db)
        return RecruitmentDb.query(db,"select interviewer_id from hr_interviewer_job where tenant_id=? and application_id=? and job_id=? and enabled=true",RecruitmentDb.scope+job).map{JobRules.positiveId(it["interviewerId"])}.toSet()
    }
    fun matched(db:AnylineService<*>,interviewer:Long,job:Long):Boolean = interviewer in matchedIds(db,job)

    private fun job(db:AnylineService<*>,id:Long,lock:Boolean=false)=RecruitmentDb.query(db,"select id,title,archived,interviewer_revision from hr_job where tenant_id=? and application_id=? and id=?"+(if(lock)" for update" else ""),RecruitmentDb.scope+id).firstOrNull()?:JobRules.fail("职位不存在",404)
    private fun bumpJob(db:AnylineService<*>,id:Long) {
        RecruitmentDb.execute(db,"update hr_job set interviewer_revision=interviewer_revision+1 where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+id)
    }
    private fun setLink(db:AnylineService<*>,interviewer:Long,job:Long,enabled:Boolean,actor:RecruitmentDb.Actor) {
        val link=RecruitmentDb.query(db,"select id from hr_interviewer_job where tenant_id=? and application_id=? and interviewer_id=? and job_id=?",RecruitmentDb.scope+listOf(interviewer,job)).firstOrNull()
        if(link==null)RecruitmentDb.insert(db,"hr_interviewer_job",mapOf("interviewerId" to interviewer,"jobId" to job,"enabled" to enabled),actor)
        else RecruitmentDb.update(db,"hr_interviewer_job",JobRules.positiveId(link["id"]),mapOf("enabled" to enabled),actor)
    }
    /** Caller holds the scope lock and owns the profile revision update. */
    fun replaceForInterviewer(db:AnylineService<*>,interviewer:Long,selected:List<Long>,actor:RecruitmentDb.Actor) {
        requireReady(db)
        val old=jobIds(db,interviewer).map{it.toLong()}.toSet();val wanted=selected.toSet()
        for(id in (wanted-old).sorted())if(job(db,id,true)["archived"]==true)JobRules.fail("所选职位已删除，请刷新后重新选择",409)
        for(id in (old-wanted)+(wanted-old)) {
            setLink(db,interviewer,id,id in wanted,actor);bumpJob(db,id)
        }
    }
    fun detail(id:Long):Map<String,Any?> {
        requireReady()
        val row=job(RecruitmentDb.db(),id)
        if(row["archived"]==true)JobRules.fail("职位已删除，不能配置面试官",409)
        return mapOf("id" to id.toString(),"title" to row["title"],"interviewerRevision" to row["interviewerRevision"],"interviewerIds" to matchedIds(RecruitmentDb.db(),id).sorted().map{it.toString()})
    }
    fun save(input:Map<String,Any?>,eligible:Set<Long>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedInterviewerRevision","interviewerIds"))
        val id=JobRules.positiveId(input["id"],"职位")
        val expected=JobRules.integer(input["expectedInterviewerRevision"],"面试官配置修订号",1,Int.MAX_VALUE)
        val wanted=InterviewerRules.selectionIds(input["interviewerIds"],"面试官").toSet()
        return RecruitmentDb.tx{db->
            lock(db);requireReady(db)
            val row=job(db,id,true)
            if(row["archived"]==true)JobRules.fail("职位已删除，不能配置面试官",409)
            if(row["interviewerRevision"].toString().toInt()!=expected)JobRules.fail("面试官配置已被修改，请重新打开后再保存",409)
            val old=matchedIds(db,id)
            for(person in wanted-old) {
                val profile=RecruitmentDb.row(db,"hr_interviewer",person,"id,employee_id,enabled")
                if(profile["enabled"]!=true||JobRules.positiveId(profile["employeeId"]) !in eligible)JobRules.fail("所选面试官已停用或没有面试确认权限",409)
            }
            val changed=(wanted-old)+(old-wanted)
            for(person in changed) {
                setLink(db,person,id,person in wanted,actor)
                RecruitmentDb.updateWhere(db,"hr_interviewer",emptyMap(),"id=?",listOf(person),actor,incrementRevision=true)
            }
            if(changed.isNotEmpty()) {
                bumpJob(db,id)
                RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "job","entityId" to id,"operation" to "configure_interviewers","reason" to "配置职位面试官","metadata" to RecruitmentDb.encode(mapOf("before" to old.sorted().map{it.toString()},"after" to wanted.sorted().map{it.toString()}))),actor)
            }
            mapOf("id" to id.toString(),"interviewerRevision" to expected+if(changed.isEmpty())0 else 1,"interviewerIds" to wanted.sorted().map{it.toString()})
        }
    }
}
