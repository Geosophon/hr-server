package com.zz.platform.sd.hr.offer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.security.HrAccess

/** Also applied to generic asset tickets, preventing bypass through resume downloads. */
object OfferAssetAccess {
    fun check(actor:RecruitmentDb.Actor,asset:Map<String,Any?>):Boolean {
        if(asset["kind"] !in setOf("offer_document","offer_proof"))return false
        val context=RecruitmentDb.jsonMap(asset["uploadContext"])
        val offer=RecruitmentDb.row(RecruitmentDb.db(),"hr_offer",JobRules.positiveId(context["offerId"]),"id,candidate_id,job_id,application_record_id")
        if(actor.type=="employee")HrAccess.requireEmployee(actor)
        else {
            if(actor.type!="candidate"||asset["kind"]!="offer_document"||offer["candidateId"].toString()!=actor.id.toString())JobRules.fail("无权读取此 Offer 附件",403)
            val rows=RecruitmentDb.query("select id from hr_offer_version where tenant_id=? and application_id=? and offer_id=? and snapshot->'attachmentIds' @> cast(? as jsonb) limit 1",RecruitmentDb.scope+listOf(JobRules.positiveId(offer["id"]),RecruitmentDb.encode(listOf(asset["id"].toString()))))
            if(rows.isEmpty())JobRules.fail("此附件尚未发出",403)
        }
        return true
    }
}
