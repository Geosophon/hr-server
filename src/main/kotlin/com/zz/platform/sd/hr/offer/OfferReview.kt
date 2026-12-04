package com.zz.platform.sd.hr.offer

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*

/** Recruiting evidence is limited to an already-readable Offer and its application. */
object OfferReview {
    fun application(id:Long,actor:RecruitmentDb.Actor):Map<String,Any?> {
        if(actor.type!="employee")JobRules.fail("仅员工可查看Offer审批资料",403)
        val db=RecruitmentDb.db()
        val offer=RecruitmentDb.row(db,"hr_offer",id,"id,application_record_id")
        return OfferApproval.application(db,JobRules.positiveId(offer["applicationRecordId"]),actor)
    }
    fun resume(app:Map<String,Any?>,assets:AssetService):Map<String,Any?> {
        val db=RecruitmentDb.db();val snapshot=RecruitmentDb.jsonMap(app["snapshot"])
        val resume=RecruitmentDb.row(db,"hr_resume_version",JobRules.positiveId(app["resumeVersionId"]),"id,candidate_id,asset_id,confirmed")
        if(resume["candidateId"].toString()!=app["candidateId"].toString()||resume["confirmed"]!=true)JobRules.fail("投递简历归属或确认状态无效",409)
        val root=RecruitmentDb.row(db,"hr_asset",JobRules.positiveId(resume["assetId"]),"id,candidate_id,kind,file_name,status")
        if(root["candidateId"].toString()!=app["candidateId"].toString()||root["kind"]!="resume")JobRules.fail("投递简历原件归属无效",403)
        return snapshot+mapOf("assetId" to root["id"],"fileName" to root["fileName"],"files" to assets.resumeFiles(JobRules.positiveId(root["id"])))
    }
    fun requireAsset(id:Long,assetId:Long,actor:RecruitmentDb.Actor,assets:AssetService) {
        val app=application(id,actor);val snapshot=resume(app,assets)
        @Suppress("UNCHECKED_CAST")
        ResumePreviewFiles.select(JobRules.positiveId(snapshot["assetId"]),snapshot["files"] as List<Map<String,Any?>>,assetId)
        val asset=RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",assetId,"id,candidate_id,kind,status")
        if(asset["candidateId"].toString()!=app["candidateId"].toString()||asset["kind"]!="resume"||asset["status"]!="validated")JobRules.fail("无权读取该投递简历文件",403)
    }
    fun record(input:Map<String,Any?>,actor:RecruitmentDb.Actor,assets:AssetService):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","appointmentId"))
        val app=application(JobRules.positiveId(input["id"]),actor);val db=RecruitmentDb.db()
        val appointmentId=JobRules.positiveId(input["appointmentId"])
        val record=InterviewFlow.records(db,JobRules.positiveId(app["id"])).firstOrNull{it["id"].toString()==appointmentId.toString()}?:JobRules.fail("面试记录不属于此Offer投递",403)
        val interview=record["interviewId"]?.let { value->
            val row=RecruitmentDb.row(db,"hr_interview",JobRules.positiveId(value),"id,application_record_id,state,mode")
            if(row["applicationRecordId"].toString()!=app["id"].toString())JobRules.fail("面试记录归属无效",403)
            row+mapOf("transcript" to RecruitmentDb.query(db,"select id,sequence_no,speaker,content from hr_transcript where tenant_id=? and application_id=? and interview_id=? order by sequence_no limit 10000",RecruitmentDb.scope+JobRules.positiveId(value)))
        }
        return mapOf("snapshot" to resume(app,assets),"records" to listOf(record),"interview" to interview)
    }
}
