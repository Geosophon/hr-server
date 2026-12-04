package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.service.AnylineService

/** Private AI input only. Never persist this projection in application/job public snapshots. */
object AgentJobContext {
    fun capture(publicJob:Map<String,Any?>,jobId:Any?,versionId:Any?,current:Map<String,Any?>,
                capturedAt:String=RecruitmentDb.now().toString()+"Z"):Map<String,Any?> = publicJob+mapOf(
        "internalNote" to (current["internalNote"]?:""),
        "_internalContext" to mapOf("jobId" to JobRules.positiveId(jobId).toString(),
            "jobVersionId" to versionId?.toString(),"jobRevision" to current["revision"],"capturedAt" to capturedAt))

    fun applicationJob(db:AnylineService<*>,app:Map<String,Any?>):Map<String,Any?> {
        val id=JobRules.positiveId(app["jobId"])
        val current=RecruitmentDb.query(db,"select id,revision,internal_note from hr_job where tenant_id=? and application_id=? and id=? for share",RecruitmentDb.scope+id)
            .firstOrNull()?:JobRules.fail("职位资料不存在，无法准备智能体输入",409)
        return capture(RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(app["snapshot"])["job"]),id,app["jobVersionId"],current)
    }

    fun application(db:AnylineService<*>,app:Map<String,Any?>):Map<String,Any?> =
        RecruitmentDb.jsonMap(app["snapshot"])+("job" to applicationJob(db,app))
}
