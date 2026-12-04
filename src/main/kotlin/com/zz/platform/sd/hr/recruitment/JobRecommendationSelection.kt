package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.InternalAgents
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component

/** Selection and the new screening task commit together with the recommendation result. */
@Component
class JobRecommendationSelection(private val applications:ApplicationService,private val agents:InternalAgents) {
    companion object {
        fun mode(input:Map<String,Any?>):String {
            val mode=input["selectionMode"]?:"manual"
            if(mode !in setOf("auto","manual"))JobRules.fail("请选择自动选择最合适岗位或人工判定",400)
            return mode.toString()
        }
    }
    private data class Target(val app:Map<String,Any?>,val job:Map<String,Any?>,val policy:Map<String,Any?>?)

    fun automatic(db:AnylineService<*>,app:Map<String,Any?>,executionId:Long,input:Map<String,Any?>,report:Map<String,Any?>):Map<String,Any?> {
        // Tasks created before selection was supported remain manual.
        if(input["selectionMode"]!="auto")return mapOf("mode" to "manual","state" to "awaiting_selection")
        if(app["state"] !in JobRecommendationRules.automaticStates)return mapOf("mode" to "manual","state" to "manual_required","message" to "当前阶段须人工确认转岗")
        val first=(report["rankings"] as? List<*>)?.firstOrNull()?.let{RecruitmentDb.jsonMap(it)}
        if(first?.get("score")==null)return mapOf("mode" to "auto","state" to "manual_required","message" to "推荐缺少可靠匹配评分，请人工选择岗位")
        val requester=RecruitmentDb.jsonMap(input["requestedBy"])
        val actor=RecruitmentDb.Actor(JobRules.positiveId(requester["id"]),requester["name"].toString(),"employee")
        val jobId=JobRules.positiveId(first["jobId"])
        val target=try{prepare(db,app,input,report,jobId,actor)}catch(e:ZZException){
            if(e.code !in setOf(400,403,404,409))throw e
            return mapOf("mode" to "auto","state" to "manual_required","message" to (e.message?:"岗位已变化，请人工重新选择"))
        }
        return apply(db,target,executionId,jobId,actor,"auto")
    }

    fun manual(db:AnylineService<*>,app:Map<String,Any?>,execution:Map<String,Any?>,jobId:Long,actor:RecruitmentDb.Actor):Map<String,Any?> {
        if(execution["applicationRecordId"].toString()!=app["id"].toString()||execution["kind"]!="recommend"||execution["state"]!="succeeded")JobRules.fail("请选择本次投递已完成的职位推荐",409)
        if(execution["sourceRevision"].toString()!=app["revision"].toString())JobRules.fail("投递已更新，请重新推荐后选择岗位",409)
        val report=RecruitmentDb.jsonMap(execution["report"])
        if(RecruitmentDb.jsonMap(report["selection"])["state"]=="applied")JobRules.fail("本次推荐已选择岗位，请刷新投递",409)
        return apply(db,prepare(db,app,RecruitmentDb.jsonMap(execution["payload"]),report,jobId,actor),JobRules.positiveId(execution["id"]),jobId,actor,"manual")
    }

    fun direct(db:AnylineService<*>,app:Map<String,Any?>,jobId:Long,actor:RecruitmentDb.Actor):Map<String,Any?> =
        apply(db,prepareTarget(db,app,jobId,actor),null,jobId,actor,"manual")

    private fun prepare(db:AnylineService<*>,app:Map<String,Any?>,input:Map<String,Any?>,report:Map<String,Any?>,jobId:Long,actor:RecruitmentDb.Actor):Target {
        if((report["rankings"] as? List<*>)?.none{RecruitmentDb.jsonMap(it)["jobId"].toString()==jobId.toString()}!=false)JobRules.fail("只能选择本次推荐结果中的岗位",400)
        val submitted=(input["jobs"] as? List<*>)?.map{RecruitmentDb.jsonMap(it)}?.firstOrNull{it["jobId"].toString()==jobId.toString()}?:JobRules.fail("推荐岗位信息缺失，请重新推荐",409)
        return prepareTarget(db,app,jobId,actor,submitted["jobVersionId"]?:JobRules.fail("推荐岗位版本缺失，请重新推荐",409))
    }

    private fun prepareTarget(db:AnylineService<*>,app:Map<String,Any?>,jobId:Long,actor:RecruitmentDb.Actor,expectedVersion:Any?=null):Target {
        JobRecommendationRules.requireSelection(db,app)
        HrAccess.requireEmployee(actor)
        RecruitmentDb.row(db,"hr_candidate",JobRules.positiveId(app["candidateId"]),"id",true)
        val job=RecruitmentDb.query(db,"select j.id,j.published_version_id,v.snapshot::text as snapshot from hr_job j join hr_job_version v on v.id=j.published_version_id and v.job_id=j.id and v.tenant_id=j.tenant_id and v.application_id=j.application_id where j.tenant_id=? and j.application_id=? and j.id=? and j.status='published' and j.archived=false for share of j",RecruitmentDb.scope+jobId).firstOrNull()?:JobRules.fail("所选岗位已停止招聘，请重新推荐或选择其他岗位",409)
        if(expectedVersion!=null&&expectedVersion.toString()!=job["publishedVersionId"].toString())JobRules.fail("所选岗位发布信息已更新，请重新推荐",409)
        if(RecruitmentDb.query(db,"select id from hr_application where tenant_id=? and application_id=? and candidate_id=? and job_id=? and id<>? and state not in ('withdrawn','closed','hired','not_hired')",RecruitmentDb.scope+listOf(JobRules.positiveId(app["candidateId"]),jobId,JobRules.positiveId(app["id"]))).isNotEmpty())JobRules.fail("候选人已有该岗位的有效投递，请选择其他岗位",409)
        val policy=RecruitmentDb.query(db,"select id,snapshot::text as snapshot from hr_recruitment_policy where tenant_id=? and application_id=? and kind='job' and job_id=? and status='published' order by version_no desc limit 1",RecruitmentDb.scope+jobId).firstOrNull()
        return Target(app,job,policy)
    }

    private fun apply(db:AnylineService<*>,target:Target,executionId:Long?,jobId:Long,actor:RecruitmentDb.Actor,mode:String):Map<String,Any?> {
        val app=target.app;val appId=JobRules.positiveId(app["id"]);val revision=app["revision"].toString().toInt()+1
        val previousJob=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(app["snapshot"])["job"])
        val job=RecruitmentDb.jsonMap(target.job["snapshot"])
        val snapshot=RecruitmentDb.jsonMap(app["snapshot"])+mapOf("job" to job,"policy" to target.policy?.let{RecruitmentDb.jsonMap(it["snapshot"])}.orEmpty())
        RecruitmentDb.update(db,"hr_application",appId,mapOf("jobId" to jobId,"jobVersionId" to JobRules.positiveId(target.job["publishedVersionId"]),"policyId" to target.policy?.get("id")?.let{JobRules.positiveId(it)},"snapshot" to RecruitmentDb.encode(snapshot),"currentRoundNo" to 1,"currentAppointmentId" to null,"latestInterviewResultId" to null),actor)
        RecruitmentDb.updateWhere(db,"hr_ai_execution",mapOf("state" to "cancelled","leaseUntil" to null),"application_record_id=? and kind='screen' and state in ('pending','running','blocked','retry_wait','unknown')",listOf(appId),actor)
        val screenId=RecruitmentDb.insert(db,"hr_ai_execution",mapOf("applicationRecordId" to appId,"kind" to "screen","state" to "pending","idempotencyKey" to "screen:$appId:$revision","sourceRevision" to revision,"payload" to RecruitmentDb.encode(com.zz.platform.sd.hr.ai.AgentJobContext.application(db,app+mapOf("jobId" to jobId,"jobVersionId" to target.job["publishedVersionId"],"snapshot" to snapshot))+("agentBinding" to agents.pin("screen",db))),"availableAt" to RecruitmentDb.now()),actor)
        val selection=mapOf("mode" to mode,"source" to if(executionId==null)"direct"else"recommendation","state" to "applied","executionId" to executionId?.toString(),
            "previousState" to app["state"],"previousRoundNo" to app["currentRoundNo"],"previousAppointmentId" to app["currentAppointmentId"],"previousInterviewResultId" to app["latestInterviewResultId"],"previousSnapshot" to RecruitmentDb.jsonMap(app["snapshot"]),
            "previousJobId" to app["jobId"].toString(),"previousJobVersionId" to app["jobVersionId"]?.toString(),"previousJobTitle" to previousJob["title"],"previousJobSnapshot" to previousJob,
            "jobId" to jobId.toString(),"jobVersionId" to target.job["publishedVersionId"].toString(),"jobTitle" to job["title"],"jobSnapshot" to job,
            "selectedBy" to mapOf("id" to actor.id.toString(),"name" to actor.name,"type" to actor.type),"selectedAt" to RecruitmentDb.now().toString()+"Z",
            "applicationRevision" to revision,"screenExecutionId" to screenId.toString())
        applications.event(db,app,"recommended_job_selected","screening_manual",if(mode=="auto")"自动选择最合适岗位，重新初筛"else if(executionId==null)"人工直接选择岗位，重新初筛"else"人工选择推荐岗位，重新初筛",actor,selection+mapOf("selectionMode" to mode,"publicLabel" to "岗位已更新，重新初筛"))
        return selection
    }
}
