package com.zz.platform.sd.hr.offer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.service.AnylineService

/** Invoked after locking the application. No dependency on Dataset or worker beans. */
object OfferLifecycle {
    fun guardInterview(db:AnylineService<*>,applicationId:Long) {
        if(RecruitmentDb.query(db,"select id from hr_offer where tenant_id=? and application_id=? and application_record_id=? and state in ('draft','sent','accepted')",RecruitmentDb.scope+applicationId).isNotEmpty())JobRules.fail("请先退出 Offer 流程，再安排面试",409)
    }
    fun cancel(db:AnylineService<*>,applicationId:Long,reason:String,actor:RecruitmentDb.Actor) {
        val offer=RecruitmentDb.query(db,"select id,state,revision,approval_round_id,current_version_id from hr_offer where tenant_id=? and application_id=? and application_record_id=? for update",RecruitmentDb.scope+applicationId).firstOrNull()?:return
        if(offer["state"]=="accepted")JobRules.fail("请先由录用审批人登记取消录用",409)
        if(offer["state"] !in setOf("draft","sent"))return
        OfferApproval.close(db,offer,"cancelled",actor)
        val id=JobRules.positiveId(offer["id"])
        offer["currentVersionId"]?.let{vid->val version=RecruitmentDb.row(db,"hr_offer_version",JobRules.positiveId(vid),"id,state",true);if(version["state"]=="sent")RecruitmentDb.update(db,"hr_offer_version",JobRules.positiveId(vid),mapOf("state" to "revoked","revokedAt" to RecruitmentDb.now(),"revocationReason" to reason),actor)}
        RecruitmentDb.update(db,"hr_offer",id,mapOf("state" to "revoked","revision" to offer["revision"].toString().toInt()+1,"approvedRevision" to null),actor)
        cancelInvitations(db,id,actor)
        RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "offer","entityId" to id,"operation" to "application_ended","reason" to reason,"metadata" to "{}"),actor)
    }
    fun cancelInvitations(db:AnylineService<*>,offerId:Long,actor:RecruitmentDb.Actor) {
        OfferApprovalNotifications.cancel(db,offerId,actor)
        RecruitmentDb.updateWhere(db,"hr_notification_task",mapOf("state" to "cancelled","leaseUntil" to null),"offer_id=? and event_type='offer_sent' and state in ('pending','running','blocked','retry_wait','failed')",listOf(offerId),actor)
    }
}
