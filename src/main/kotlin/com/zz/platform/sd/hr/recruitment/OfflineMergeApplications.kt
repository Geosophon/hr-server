package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import com.zz.platform.sd.hr.offer.OfferLifecycle
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component

/** Candidate login identities and completed recruiting history never move between accounts. */
@Component
class OfflineMergeApplications(private val applications:ApplicationService,private val schedules:SchedulingService,private val assets:AssetService) {
    /** Only an active intake can reopen its own withdrawn application for review. */
    internal fun reviewApplication(db:AnylineService<*>,id:Long,record:Map<String,Any?>,actor:RecruitmentDb.Actor,lock:Boolean=false):Map<String,Any?> {
        val app=RecruitmentDb.row(db,"hr_application",id,ApplicationService.APP_COLUMNS,lock)
        if(app["archived"]==true){
            val snapshot=RecruitmentDb.jsonMap(app["snapshot"])
            if(record["archived"]==true||record["state"]!="awaiting_review"||record["applicationRecordId"].toString()!=id.toString()||snapshot["offlineReviewPending"]!=true||snapshot["offlineResumeId"].toString()!=record["id"].toString()||app["candidateId"].toString()!=(record["claimedBy"]?:record["candidateId"]).toString())JobRules.fail("投递记录不存在",404)
        }
        HrAccess.requireEmployee(actor)
        return app
    }
    internal fun rows(db:AnylineService<*>,records:List<Map<String,Any?>>,actor:RecruitmentDb.Actor,lock:Boolean):List<Map<String,Any?>> =
        records.mapNotNull{it["applicationRecordId"]?.let{raw->JobRules.positiveId(raw)}}.distinct().sorted().map{id->
            val app=reviewApplication(db,id,records.first{it["applicationRecordId"].toString()==id.toString()},actor,lock)
            if(records.none{it["applicationRecordId"].toString()==id.toString()&&it["candidateId"].toString()==app["candidateId"].toString()&&it["jobId"].toString()==app["jobId"].toString()})JobRules.fail("投递归属已变化，请刷新后重新合并",409)
            app
        }
    internal fun cancelAi(db:AnylineService<*>,appId:Long,actor:RecruitmentDb.Actor,screenOnly:Boolean=false) {
        val kinds=if(screenOnly)" and kind in ('screen','recommend')"else""
        val calls=RecruitmentDb.query(db,"select id from hr_agent_step_execution where tenant_id=? and application_id=? and (parent_execution_id in (select id from hr_ai_execution where tenant_id=? and application_id=? and application_record_id=?$kinds)"+
            (if(screenOnly)""else" or source_type='evaluation_report' and source_id in (select id from hr_appointment where tenant_id=? and application_id=? and application_record_id=?)")+
            ") order by id",RecruitmentDb.scope+RecruitmentDb.scope+appId+(if(screenOnly)emptyList()else RecruitmentDb.scope+appId)).map{JobRules.positiveId(it["id"])}
        if(calls.isNotEmpty()){
            val tasks=RecruitmentDb.query(db,"select id,execution_token from hr_agent_task where tenant_id=? and application_id=? and call_id in (${calls.joinToString{"?"}}) and state in ('queued','running') for update",RecruitmentDb.scope+calls)
            tasks.forEach{task->task["executionToken"]?.let{token->RecruitmentDb.updateWhere(db,"hr_ai_capacity_lease",mapOf("state" to "completed","finishedAt" to RecruitmentDb.now()),"execution_token=? and state='running'",listOf(token),actor)}
                RecruitmentDb.update(db,"hr_agent_task",JobRules.positiveId(task["id"]),mapOf("state" to "completed","outcome" to "cancelled","leaseUntil" to null,"finishedAt" to RecruitmentDb.now(),"errorMessage" to "简历归并，原任务已停止"),actor)}
            RecruitmentDb.updateWhere(db,"hr_agent_step_execution",mapOf("state" to "cancelled","finishedAt" to RecruitmentDb.now(),"errorMessage" to "简历归并，原任务已停止"),"id in (${calls.joinToString{"?"}}) and state in ('queued','running','result_ready')",calls,actor)
        }
        RecruitmentDb.updateWhere(db,"hr_ai_execution",mapOf("state" to "cancelled","leaseUntil" to null),"application_record_id=?$kinds and state in ('pending','running','blocked','failed','retry_wait','unknown')",listOf(appId),actor)
    }
    internal fun archive(db:AnylineService<*>,app:Map<String,Any?>,primary:Long?,intake:Long,actor:RecruitmentDb.Actor) {
        val id=JobRules.positiveId(app["id"])
        if(RecruitmentDb.query(db,"select id from hr_offer where tenant_id=? and application_id=? and application_record_id=? and state='accepted'",RecruitmentDb.scope+id).isNotEmpty())JobRules.fail("待归档投递已有接受的Offer，请将该投递对应的简历选为主简历；有多份已接受Offer时须先处理重复录用",409)
        OfferLifecycle.cancel(db,id,"多页简历归并，重复投递归档",actor)
        val appointments=RecruitmentDb.query(db,"select id from hr_appointment where tenant_id=? and application_id=? and application_record_id=? and state in ('proposed','confirmed') for update",RecruitmentDb.scope+id)
        appointments.forEach{row->
            RecruitmentDb.updateWhere(db,"hr_appointment",mapOf("state" to "cancelled"),"id=?",listOf(JobRules.positiveId(row["id"])),actor,true)
            schedules.cancelTasks(db,JobRules.positiveId(row["id"]),actor)
        }
        RecruitmentDb.updateWhere(db,"hr_schedule_proposal",mapOf("state" to "cancelled"),"application_record_id=? and state in ('awaiting_interviewer','awaiting_candidate')",listOf(id),actor,true)
        RecruitmentDb.updateWhere(db,"hr_interview",mapOf("state" to "cancelled","leaseHash" to null,"leaseUntil" to null),"application_record_id=? and state in ('await_provider','ready','active','finish_requested','technical_interrupted')",listOf(id),actor,true)
        RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled","leaseUntil" to null),"application_record_id=? and state in ('pending','running','blocked','failed','retry_wait')",listOf(id),actor)
        cancelAi(db,id,actor)
        applications.event(db,app,"merged_into",if(app["state"] in RecruitmentRules.terminal)app["state"].toString()else"closed","重复投递归档，历史保留在主投递",actor,mapOf("primaryApplicationId" to primary?.toString(),"primaryOfflineResumeId" to intake.toString(),"previousState" to app["state"]))
        RecruitmentDb.update(db,"hr_application",id,mapOf("archived" to true),actor)
    }
    internal fun pending(db:AnylineService<*>,primary:Long,intake:Long,sourceIds:List<Long>,archived:List<Long>,actor:RecruitmentDb.Actor,confirmed:Boolean=false) {
        RecruitmentDb.insert(db,"hr_application_event",mapOf("applicationRecordId" to primary,"eventType" to "resume_merge_started","fromState" to null,"toState" to null,"reason" to if(confirmed)"完整简历已核对并生成投递；归档投递历史保留"else"完整简历已合并，等待重新解析并核对；主投递流程保留","payload" to RecruitmentDb.encode(mapOf("offlineResumeId" to intake.toString(),"sourceOfflineIds" to sourceIds.map{it.toString()},"archivedApplicationIds" to archived.map{it.toString()}))),actor)
    }
    internal fun attachHistory(db:AnylineService<*>,app:Long,record:Map<String,Any?>,actor:RecruitmentDb.Actor) {
        val asset=RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(record["assetId"]),"upload_context::text as upload_context")
        val context=RecruitmentDb.jsonMap(asset["uploadContext"])
        val sources=(context["mergedSourceIds"] as? List<*>)?.map{JobRules.positiveId(it)}?:return
        val archived=(context["mergedArchivedApplicationIds"] as? List<*>).orEmpty().map{JobRules.positiveId(it)}
        pending(db,app,JobRules.positiveId(record["id"]),sources,archived,actor,true)
    }
    fun metadata(db:AnylineService<*>,record:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val assetId=record["assetId"]?:return emptyMap()
        val asset=RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(assetId),"upload_context::text as upload_context")
        val context=RecruitmentDb.jsonMap(asset["uploadContext"])
        val merged=if(context["mergeRequestKey"]!=null)mapOf("mergeSourceIds" to context["mergedSourceIds"])else emptyMap()
        val primary=(context["mergedPrimaryApplicationId"]?:record["applicationRecordId"]?.takeIf{record["state"]=="awaiting_review"})?.let{JobRules.positiveId(it)}?:return merged
        val app=reviewApplication(db,primary,record,actor)
        val review=mapOf("id" to app["id"],"revision" to app["revision"],"state" to app["state"])
        return merged+mapOf("reviewApplication" to review,"withdrawnForReview" to (RecruitmentDb.jsonMap(app["snapshot"])["offlineReviewPending"]==true))+(if(context["mergedPrimaryApplicationId"]!=null)mapOf("mergePrimaryApplication" to review)else emptyMap())
    }
    internal fun confirm(db:AnylineService<*>,record:Map<String,Any?>,input:Map<String,Any?>,data:Map<String,Any?>,text:String,name:String,phone:String,source:String,actor:RecruitmentDb.Actor):Map<String,Any?>? {
        val asset=RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(record["assetId"]),"candidate_id,upload_context::text as upload_context")
        val context=RecruitmentDb.jsonMap(asset["uploadContext"])
        if(record["jobId"]!=null&&context["mergeRequestKey"]!=null&&context["mergedPrimaryApplicationId"]==null&&record["applicationRecordId"]==null&&input["jobId"]?.toString()?.let{it!=record["jobId"].toString()}==true)JobRules.fail("合并简历应保留主简历岗位",409)
        val primary=(context["mergedPrimaryApplicationId"]?:record["applicationRecordId"]?.takeIf{record["state"]=="awaiting_review"})?.let{JobRules.positiveId(it)}?:return null
        val app=reviewApplication(db,primary,record,actor,true)
        val withdrawn=RecruitmentDb.jsonMap(app["snapshot"])["offlineReviewPending"]==true
        RecruitmentRules.checkRevision(app,mapOf("expectedRevision" to input["expectedApplicationRevision"]),"主投递")
        val jobId=input["jobId"]?.let{JobRules.positiveId(it)}?:JobRules.positiveId(record["jobId"])
        if(!withdrawn&&(jobId.toString()!=app["jobId"].toString()||record["jobId"].toString()!=app["jobId"].toString()))JobRules.fail("合并简历应保留主投递岗位",409)
        if(withdrawn&&(app["state"]!="resume_manual"||OfflineReviewRules.arranged(db,primary)))JobRules.fail("投递已重新推进或已安排面试，请刷新后重试",409)
        val changedJob=withdrawn&&jobId.toString()!=app["jobId"].toString()
        val job=if(changedJob)RecruitmentDb.query(db,"select j.id,j.status,j.published_version_id,v.snapshot::text as snapshot from hr_job j join hr_job_version v on v.id=j.published_version_id and v.job_id=j.id where j.tenant_id=? and j.application_id=? and j.id=? for update of j",RecruitmentDb.scope+jobId).firstOrNull()?.also{if(it["status"]!="published")JobRules.fail("请选择正在招聘的职位",409)}?:JobRules.fail("职位尚未发布",409)else null
        val policy=if(changedJob)RecruitmentDb.query(db,"select id,snapshot::text as snapshot from hr_recruitment_policy where tenant_id=? and application_id=? and kind='job' and job_id=? and status='published' order by version_no desc limit 1",RecruitmentDb.scope+jobId).firstOrNull()else null
        val cid=JobRules.positiveId(app["candidateId"])
        if(asset["candidateId"].toString()!=cid.toString()||record["candidateId"].toString()!=cid.toString())JobRules.fail("合并简历归属不匹配",409)
        if(RecruitmentDb.query(db,"select id from hr_ai_execution where tenant_id=? and application_id=? and application_record_id=? and kind not in ('screen','recommend') and state in ('pending','running','retry_wait','unknown')",RecruitmentDb.scope+primary).isNotEmpty()||RecruitmentDb.query(db,"select s.id from hr_agent_step_execution s join hr_appointment a on a.id=s.source_id and a.tenant_id=s.tenant_id and a.application_id=s.application_id where s.tenant_id=? and s.application_id=? and s.source_type='evaluation_report' and a.application_record_id=? and s.state in ('queued','running','result_ready')",RecruitmentDb.scope+primary).isNotEmpty())JobRules.fail("主投递的面试智能任务尚未处理完成，请完成或保存评价后再确认合并资料",409)
        val candidate=RecruitmentDb.row(db,"hr_candidate",cid,"id,revision",true)
        val profile=ResumeRecord.profile(data)+("source" to "hr_checked_offline")
        RecruitmentDb.update(db,"hr_candidate",cid,mapOf("name" to name,"profile" to RecruitmentDb.encode(profile),"contactPhone" to phone,"contactStatus" to "hr_checked","revision" to candidate["revision"].toString().toInt()+1),actor)
        val versionNo=RecruitmentDb.query(db,"select coalesce(max(version_no),0)+1 as n from hr_resume_version where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+cid).single()["n"].toString().toInt()
        val version=RecruitmentDb.insert(db,"hr_resume_version",mapOf("candidateId" to cid,"assetId" to JobRules.positiveId(record["assetId"]),"versionNo" to versionNo,"profile" to RecruitmentDb.encode(profile),"resumeText" to text,"confirmed" to true,"confirmationSource" to "hr_checked_offline","parseId" to JobRules.positiveId(record["parseId"]),"contactPhone" to phone)+ResumeRecord.storage(data,true),actor)
        val snapshot=RecruitmentDb.jsonMap(app["snapshot"])+mapOf("sourceType" to ApplicationSource.resolve(RecruitmentDb.jsonMap(app["snapshot"])),"profile" to profile,"resumeText" to text,"resumeData" to data,"resumeFields" to ResumeRecord.fields(data),"assetId" to record["assetId"],"files" to assets.resumeFiles(JobRules.positiveId(record["assetId"])),"offlineResumeId" to record["id"],"sourceDescription" to source,"contactPhone" to phone,"contactConfirmed" to true,"offlineReviewPending" to false)+(if(job!=null)mapOf("job" to RecruitmentDb.jsonMap(job["snapshot"]),"policy" to policy?.let{RecruitmentDb.jsonMap(it["snapshot"])}.orEmpty())else emptyMap())
        cancelAi(db,primary,actor,true)
        val target=if(app["state"] in setOf("resume_pending","resume_manual","screening_manual"))"screening_pending"else app["state"].toString()
        RecruitmentDb.update(db,"hr_application",primary,mapOf("resumeVersionId" to version,"snapshot" to RecruitmentDb.encode(snapshot))+(if(withdrawn)mapOf("archived" to false)else emptyMap())+(if(job!=null)mapOf("jobId" to jobId,"jobVersionId" to JobRules.positiveId(job["publishedVersionId"]),"policyId" to policy?.get("id")?.let{JobRules.positiveId(it)})else emptyMap()),actor)
        applications.event(db,app,if(withdrawn)"offline_reconfirmed"else"resume_merged",target,if(withdrawn)"HR重新核对撤回的收录资料，复用原投递并重新进入初筛"else"HR已核对合并后的完整简历；原简历和处理历史保留",actor,mapOf("offlineResumeId" to record["id"],"previousResumeVersionId" to app["resumeVersionId"],"resumeVersionId" to version.toString(),"previousJobId" to app["jobId"],"jobId" to jobId.toString()))
        // A resume revision must not invalidate an otherwise unchanged pending interview arrangement.
        RecruitmentDb.updateWhere(db,"hr_schedule_proposal",mapOf("sourceRevision" to app["revision"].toString().toInt()+1),"application_record_id=? and source_revision=? and state in ('awaiting_interviewer','awaiting_candidate')",listOf(primary,app["revision"]),actor)
        val claimed=record["claimedBy"]!=null||context["mergedPrimaryClaimed"]==true
        RecruitmentDb.update(db,"hr_offline_resume",JobRules.positiveId(record["id"]),mapOf("applicationRecordId" to primary,"jobId" to jobId,"state" to if(claimed)"claimed"else"ready","claimedBy" to if(claimed)cid else null,"source" to source,"revision" to record["revision"].toString().toInt()+1),actor)
        return mapOf("id" to primary.toString(),"duplicate" to false,"merged" to !withdrawn,"reconfirmed" to withdrawn)
    }
    fun history(db:AnylineService<*>,primary:Map<String,Any?>,actor:RecruitmentDb.Actor):List<Map<String,Any?>> {
        val primaryId=JobRules.positiveId(primary["id"])
        val ids=linkedSetOf<Long>();val visited=mutableSetOf(primaryId);var pending=listOf(primaryId)
        while(pending.isNotEmpty()){
            val events=RecruitmentDb.query(db,"select payload::text as payload from hr_application_event where tenant_id=? and application_id=? and application_record_id in (${pending.joinToString{"?"}}) and event_type='resume_merge_started' order by found_time desc",RecruitmentDb.scope+pending)
            val next=events.flatMap{(RecruitmentDb.jsonMap(it["payload"])["archivedApplicationIds"] as? List<*>).orEmpty()}.map{JobRules.positiveId(it)}.filter{it!=primaryId}.distinct()
            ids.addAll(next);pending=next.filter{visited.add(it)}
        }
        HrAccess.requireEmployee(actor)
        return ids.mapNotNull{id->
            val app=RecruitmentDb.row(db,"hr_application",id,ApplicationService.APP_COLUMNS)
            if(app["archived"]!=true)JobRules.fail("归并历史关系无效",409)
            val snapshot=RecruitmentDb.jsonMap(app["snapshot"])
            mapOf("id" to app["id"],"snapshot" to snapshot,"state" to app["state"],"interviews" to InterviewFlow.records(db,id),"events" to RecruitmentDb.query(db,"select event_type,from_state,to_state,reason,found_time from hr_application_event where tenant_id=? and application_id=? and application_record_id=? order by found_time,id",RecruitmentDb.scope+id),"ai" to RecruitmentDb.query(db,"select id,kind,state,report::text as report from hr_ai_execution where tenant_id=? and application_id=? and application_record_id=? order by found_time desc,id desc",RecruitmentDb.scope+id).map{it+("report" to RecruitmentDb.jsonMap(it["report"]))},"offers" to RecruitmentDb.query(db,"select id,state,revision from hr_offer where tenant_id=? and application_id=? and application_record_id=?",RecruitmentDb.scope+id))
        }
    }
}
