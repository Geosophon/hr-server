package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb

/** Existing enabled leaf for synthetic job fixtures; never changes the catalog. */
object JobTestFixtures {
    fun createJob(actor:RecruitmentDb.Actor):Long {
        val jobs=org.noear.solon.Solon.context().getBean(com.zz.platform.sd.hr.job.JobRepository::class.java)
        return JobRules.positiveId(jobs.save(mapOf("jobCode" to "SCOPE_FIXTURE_${RecruitmentDb.id()}","title" to "职位范围合成岗位","departmentId" to jobs.departments().first()["id"],"categoryId" to categoryId(),"location" to "合成地点","targetType" to "any","education" to "any","responsibilities" to "合成职责","requirements" to "合成要求"),com.zz.platform.sd.hr.job.JobAccess.Actor(actor.id,actor.name))["id"])
    }
    /** Explicit test setup: newly created jobs never inherit a category's interviewers. */
    fun assign(profile:Map<String,Any?>,job:Long):Map<String,Any?> {
        val scopes=org.noear.solon.Solon.context().getBean(com.zz.platform.sd.hr.interviewer.InterviewerJobService::class.java)
        val people=org.noear.solon.Solon.context().getBean(com.zz.platform.sd.hr.interviewer.InterviewerService::class.java)
        val id=JobRules.positiveId(profile["id"])
        RecruitmentDb.tx{db->
            scopes.lock(db);scopes.replaceForInterviewer(db,id,listOf(job),RecruitmentDb.system)
            RecruitmentDb.updateWhere(db,"hr_interviewer",emptyMap(),"id=?",listOf(id),RecruitmentDb.system,incrementRevision=true)
        }
        return people.detail(id)
    }
    fun categoryId():Long = JobRules.positiveId(RecruitmentDb.query("select c.id from hr_job_category c left join hr_job_category p on p.id=c.parent_id and p.tenant_id=c.tenant_id and p.application_id=c.application_id where c.tenant_id=? and c.application_id=? and c.status='enabled' and (c.parent_id is null or p.status='enabled') and not exists (select 1 from hr_job_category child where child.tenant_id=c.tenant_id and child.application_id=c.application_id and child.parent_id=c.id and child.status='enabled') order by c.id limit 1",RecruitmentDb.scope).single()["id"])
}
