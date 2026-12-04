package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component

/** Published notices are immutable. Requests record review, never pretend a physical erasure occurred. */
@Component
class PrivacyService {
    fun current(kind:String,db:AnylineService<*> = RecruitmentDb.db()):Map<String,Any?>? = RecruitmentDb.query(db,"select id,version_no,snapshot::text as snapshot,development_only from hr_recruitment_policy where tenant_id=? and application_id=? and kind=? and status='published' order by version_no desc limit 1",RecruitmentDb.scope+kind).firstOrNull()?.let{it+RecruitmentDb.jsonMap(it["snapshot"])}
    fun saveNotice(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("kind","title","content","supportContact","retentionDays","developmentOnly","approved"))
        val kind=input["kind"].toString();if(kind !in setOf("privacy","capture","rtc_capture"))JobRules.fail("告知用途无效",400)
        val snapshot=mapOf("title" to RecruitmentRules.text(input,"title",120,true),"content" to RecruitmentRules.text(input,"content",20000,true),"supportContact" to RecruitmentRules.text(input,"supportContact",300,true),"retentionDays" to JobRules.integer(input["retentionDays"],"留存天数",1,3650),"developmentOnly" to (input["developmentOnly"]!=false),"approved" to (input["approved"]==true))
        return RecruitmentDb.tx{db->mapOf("id" to RecruitmentDb.insert(db,"hr_recruitment_policy",mapOf("kind" to kind,"status" to "draft","revision" to 1,"versionNo" to 0,"snapshot" to RecruitmentDb.encode(snapshot),"developmentOnly" to snapshot["developmentOnly"]),actor).toString())}
    }
    fun publishNotice(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision"));return RecruitmentDb.tx{db->
            val row=RecruitmentDb.row(db,"hr_recruitment_policy",JobRules.positiveId(input["id"]),"id,kind,status,revision,snapshot::text as snapshot",true);RecruitmentRules.checkRevision(row,input)
            if(row["kind"] !in setOf("privacy","capture","rtc_capture") || row["status"]!="draft" || RecruitmentDb.jsonMap(row["snapshot"])["approved"]!=true)JobRules.fail("请先审核告知内容、联系方式和留存策略",409)
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("notice:${row["kind"]}"))
            val version=RecruitmentDb.query(db,"select coalesce(max(version_no),0) as n from hr_recruitment_policy where tenant_id=? and application_id=? and kind=? and status='published'",RecruitmentDb.scope+row["kind"]).first()["n"].toString().toInt()+1
            RecruitmentDb.update(db,"hr_recruitment_policy",JobRules.positiveId(row["id"]),mapOf("status" to "published","revision" to JobRules.revision(input)+1,"versionNo" to version,"publishedAt" to RecruitmentDb.now()),actor);mapOf("versionNo" to version)
        }
    }
    fun candidateHistory(actor:RecruitmentDb.Actor):Any=mapOf("consents" to RecruitmentDb.query("select c.id,c.purpose,c.accepted,c.found_time,p.version_no,p.kind,p.snapshot->>'title' as title from hr_consent c left join hr_recruitment_policy p on p.id=c.policy_id where c.tenant_id=? and c.application_id=? and c.candidate_id=? order by c.found_time desc limit 100",RecruitmentDb.scope+actor.id),"requests" to RecruitmentDb.query("select id,request_type,reason,state,response,revision,found_time,update_time from hr_privacy_request where tenant_id=? and application_id=? and candidate_id=? order by found_time desc limit 100",RecruitmentDb.scope+actor.id))
    fun request(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("requestType","reason"));val type=input["requestType"].toString();if(type !in setOf("data_access","erasure","consent_withdraw"))JobRules.fail("资料请求类型无效",400)
        val reason=RecruitmentRules.text(input,"reason",2000,true)
        return RecruitmentDb.tx{db->RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("privacy-request:${actor.id}:$type"))
            val old=RecruitmentDb.query(db,"select id from hr_privacy_request where tenant_id=? and application_id=? and candidate_id=? and request_type=? and state in ('pending','in_review')",RecruitmentDb.scope+listOf(actor.id,type)).firstOrNull()
            if(old!=null)mapOf("id" to old["id"],"duplicate" to true) else mapOf("id" to RecruitmentDb.insert(db,"hr_privacy_request",mapOf("candidateId" to actor.id,"requestType" to type,"reason" to reason,"state" to "pending","revision" to 1,"response" to ""),actor).toString())
        }
    }
    fun requests():Any=RecruitmentDb.query("select r.id,r.candidate_id,r.request_type,r.reason,r.state,r.response,r.revision,r.found_time,r.update_time,c.name as candidate_name from hr_privacy_request r join hr_candidate c on c.id=r.candidate_id where r.tenant_id=? and r.application_id=? order by r.found_time desc limit 100",RecruitmentDb.scope)
    fun respond(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","state","response"));val state=input["state"].toString();if(state !in setOf("in_review","responded","declined"))JobRules.fail("请求处理状态无效",400)
        val response=RecruitmentRules.text(input,"response",4000,true)
        return RecruitmentDb.tx{db->val row=RecruitmentDb.row(db,"hr_privacy_request",JobRules.positiveId(input["id"]),"id,candidate_id,state,revision",true);RecruitmentRules.checkRevision(row,input)
            if(row["state"] !in setOf("pending","in_review"))JobRules.fail("请求已答复，不能覆盖历史",409)
            RecruitmentDb.update(db,"hr_privacy_request",JobRules.positiveId(row["id"]),mapOf("state" to state,"response" to response,"revision" to JobRules.revision(input)+1),actor)
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "privacy_request","entityId" to JobRules.positiveId(row["id"]),"operation" to "human_response","reason" to response,"metadata" to RecruitmentDb.encode(mapOf("state" to state))),actor)
            mapOf("ok" to true,"message" to "处理答复已登记；本操作不执行文件或历史记录删除")}
    }
}
