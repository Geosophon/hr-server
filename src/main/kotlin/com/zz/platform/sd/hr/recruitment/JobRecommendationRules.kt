package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.offer.OfferRules
import org.anyline.service.AnylineService

/** Comparing jobs never changes an interview or an Offer. Applying a result has separate guards. */
object JobRecommendationRules {
    const val MAX_SELECTED_JOBS=3
    val automaticStates=setOf("screening_pending","screening_manual","closed")
    val waitingStates=setOf("waiting_first","first_manual_pending","waiting_second","waiting_interview")
    val interviewStates=setOf("interview_confirming","interview_scheduled","interview_active","interview_evaluation","first_scheduled","first_active","first_evaluation","first_review","second_scheduled","second_evaluation")
    val allowedStates=automaticStates+waitingStates+interviewStates
    fun canRecommend(state:Any?,latestConclusion:Any?=null):Boolean=state in allowedStates || state=="decision_pending"&&latestConclusion=="reserve"
    fun mode(input:Map<String,Any?>,state:Any?):String {
        val mode=JobRecommendationSelection.mode(input)
        if(mode=="auto"&&state !in automaticStates)JobRules.fail("当前阶段仅支持人工核对后选择推荐职位",409)
        return mode
    }
    fun jobIds(value:Any?):List<Long> {
        val raw=value as? List<*>?:JobRules.fail("请选择要比较的职位",400)
        if(raw.size !in 1..MAX_SELECTED_JOBS)JobRules.fail("每次请选择1到${MAX_SELECTED_JOBS}个职位",400)
        val ids=raw.map{JobRules.positiveId(it,"推荐职位")}
        if(ids.toSet().size!=ids.size)JobRules.fail("推荐职位不能重复",400)
        return ids
    }
    fun blockedReason(state:Any?,archived:Any?,screening:Boolean,hasOffer:Boolean,hasInterview:Boolean,latestConclusion:Any?=null):String? = when {
        !canRecommend(state,latestConclusion)||archived==true -> "当前阶段不能采用推荐职位"
        screening -> "初筛执行中或结果待核查，请处理完成后再推荐或转岗"
        hasOffer||state in OfferRules.applicationLabels.keys -> "当前投递已有Offer流程，仅支持比较职位；新职位请另行投递"
        hasInterview||state in interviewStates -> "仍有未完成的面试安排或评价，请完成或取消当前面试后再转岗"
        else -> null
    }
    fun screeningActive(db:AnylineService<*>,app:Map<String,Any?>):Boolean = RecruitmentDb.query(db,"select id from hr_ai_execution where tenant_id=? and application_id=? and application_record_id=? and source_revision=? and kind='screen' and state in ('pending','running','retry_wait','unknown') limit 1",RecruitmentDb.scope+listOf(JobRules.positiveId(app["id"]),app["revision"])).isNotEmpty()
    fun capabilities(db:AnylineService<*>,app:Map<String,Any?>):Map<String,Any?> {
        val id=JobRules.positiveId(app["id"])
        val screening=screeningActive(db,app)
        val offer=RecruitmentDb.query(db,"select id from hr_offer where tenant_id=? and application_id=? and application_record_id=? limit 1",RecruitmentDb.scope+id).isNotEmpty()
        val interview=RecruitmentDb.query(db,"select id from hr_schedule_proposal where tenant_id=? and application_id=? and application_record_id=? and state in ('awaiting_interviewer','awaiting_candidate') and expires_at>? union all select a.id from hr_appointment a where a.tenant_id=? and a.application_id=? and a.application_record_id=? and (a.state='confirmed' or a.state='proposed' and a.expires_at>? or a.state='completed' and a.found_time>=coalesce((select max(e.found_time) from hr_application_event e where e.tenant_id=a.tenant_id and e.application_id=a.application_id and e.application_record_id=a.application_record_id and e.event_type='recommended_job_selected'),timestamp '1970-01-01') and not exists(select 1 from hr_interview_result r where r.tenant_id=a.tenant_id and r.application_id=a.application_id and r.appointment_id=a.id)) limit 1",RecruitmentDb.scope+listOf(id,RecruitmentDb.now())+RecruitmentDb.scope+listOf(id,RecruitmentDb.now())).isNotEmpty()
        val reason=blockedReason(app["state"],app["archived"],screening,offer,interview,app["latestConclusion"])
        return mapOf("canRecommend" to (canRecommend(app["state"],app["latestConclusion"])&&app["archived"]!=true&&!screening),"canAutoSelect" to (app["state"] in automaticStates&&reason==null),"canSelect" to (reason==null),"blockedReason" to reason,"maxJobs" to MAX_SELECTED_JOBS)
    }
    fun requireSelection(db:AnylineService<*>,app:Map<String,Any?>) {
        capabilities(db,app)["blockedReason"]?.let{JobRules.fail(it.toString(),409)}
    }
}
