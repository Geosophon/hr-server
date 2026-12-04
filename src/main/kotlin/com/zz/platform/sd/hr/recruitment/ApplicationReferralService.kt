package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component

@Component
class ApplicationReferralService(private val applications:ApplicationService) {
    fun save(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","isReferral","referrerName"))
        if(input["isReferral"] !is Boolean)JobRules.fail("请选择是否内推",400)
        val fields=ApplicationReferral.fields(input)
        return RecruitmentDb.tx { db ->
            val id=JobRules.positiveId(input["id"])
            val app=applications.managed(db,id,actor,true)
            RecruitmentRules.checkRevision(app,input)
            val snapshot=RecruitmentDb.jsonMap(app["snapshot"])
            val previous=mapOf("isReferral" to snapshot["isReferral"],"referrerName" to snapshot["referrerName"])
            val revision=app["revision"].toString().toInt()
            if(previous==fields)return@tx mapOf("id" to id.toString(),"revision" to revision)
            val payload=mapOf("previous" to previous,"current" to fields)
            val reason=if(fields["isReferral"]==true)"设置为内推，推荐人：${fields["referrerName"]}"else"设置为非内推，清空推荐人"
            RecruitmentDb.update(db,"hr_application",id,mapOf("snapshot" to RecruitmentDb.encode(snapshot+fields),"revision" to revision+1),actor)
            RecruitmentDb.insert(db,"hr_application_event",mapOf("applicationRecordId" to id,"eventType" to "referral_updated","fromState" to app["state"],"toState" to app["state"],"reason" to reason,"payload" to RecruitmentDb.encode(payload)),actor)
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "application","entityId" to id,"operation" to "update_referral","reason" to reason,"metadata" to RecruitmentDb.encode(payload)),actor)
            mapOf("id" to id.toString(),"revision" to revision+1)
        }
    }
}
