package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.anyline.service.AnylineService
import java.time.LocalDateTime

/** A business duplicate never changes account ownership or the previous application. */
internal object ApplicationDedup {
    const val personMessage="该候选人最近一年内已有投递，请勿重复投递"
    fun phone(value:Any?):String? {
        val raw=value?.toString()?.trim()?.replace(Regex("[ ()-]"),"").orEmpty()
        val number=Regex("^(?:\\+86|0086)(1[3-9][0-9]{9})$").matchEntire(raw)?.groupValues?.get(1)?:raw
        if(!Regex("\\+?[1-9][0-9]{5,14}").matches(number))return null
        return number
    }
    fun windowStart(now:LocalDateTime)=now.minusYears(1)
    fun confirmedPhone(candidate:Map<String,Any?>):String? =
        if(candidate["contactStatus"] in setOf("self_confirmed","hr_checked"))phone(candidate["contactPhone"])else null

    internal fun check(fileDuplicate:()->Boolean,personDuplicate:()->Boolean) {
        if(fileDuplicate())JobRules.fail(ResumeChecksums.duplicateMessage,409)
        if(personDuplicate())JobRules.fail(personMessage,409)
    }
    private fun lockPerson(db:AnylineService<*>,candidateId:Long,phone:String?) {
        val keys=listOfNotNull("candidate:$candidateId",phone?.let{"phone:$it"}).map{
            // Do not place the contact number in SQL parameters or database lock diagnostics.
            "application-person:${RecruitmentDb.scope.joinToString(":")}:${ResumeChecksums.sha256(it.toByteArray())}"
        }.sorted()
        keys.forEach{RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf(it))}
    }
    internal fun recent(db:AnylineService<*>,candidateId:Long,contact:String?,now:LocalDateTime=RecruitmentDb.now()):Boolean {
        val number=phone(contact)
        // Model extraction alone is not a checked phone. Prefer the immutable submission contact.
        val historicalPhone="""case
            when a.snapshot->>'contactConfirmed'='true' then a.snapshot->>'contactPhone'
            when a.snapshot->>'contactConfirmed'='false' then null
            when v.confirmed=true and coalesce(a.snapshot->'submission'->>'resumeReviewed','true')<>'false'
              then coalesce(nullif(a.snapshot->>'contactPhone',''),v.contact_phone)
            end""".trimIndent()
        // Avoid SQL template braces: Anyline interprets a regex quantifier as a bind variable.
        val normalized="""regexp_replace(regexp_replace(($historicalPhone),'[ ()-]','','g'),'^(\+86|0086)(1[3-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9])$','\2')"""
        return RecruitmentDb.query(db,"""
            select a.id from hr_application a
            join hr_resume_version v on v.id=a.resume_version_id and v.tenant_id=a.tenant_id and v.application_id=a.application_id
            where a.tenant_id=? and a.application_id=? and a.found_time>=? and a.found_time<=?
              and not (a.archived=true and exists (
                select 1 from hr_offline_resume removed
                where removed.tenant_id=a.tenant_id and removed.application_id=a.application_id
                  and removed.application_record_id=a.id and removed.archived=true and removed.state='closed'
                  and exists (select 1 from hr_audit audit
                    where audit.tenant_id=removed.tenant_id and audit.application_id=removed.application_id
                      and audit.entity_type='offline_resume' and audit.entity_id=removed.id and audit.operation='delete')))
              and (a.candidate_id=? ${if(number==null)""else"or $normalized=?"}) limit 1
        """.trimIndent(),RecruitmentDb.scope+listOf(windowStart(now),now,candidateId)+listOfNotNull(number)).isNotEmpty()
    }
    /** Call before taking the job lock; callers serialize their candidate row first. */
    fun requireNew(db:AnylineService<*>,assetId:Long,candidateId:Long,contact:String?) {
        val hashes=ResumeChecksums.pages(db,assetId)
        ResumeChecksums.lock(db,hashes)
        check({
            ResumeChecksums.exists(db,hashes,excludeAssetId=assetId)||RecruitmentDb.query(db,"""
                select f.id from hr_asset f where f.tenant_id=? and f.application_id=? and f.id=?
                  and (f.upload_context->>'applicationRecordId' is not null or exists
                    (select 1 from hr_offline_resume r where r.tenant_id=f.tenant_id and r.application_id=f.application_id
                      and cast(r.id as text)=f.upload_context->>'offlineId' and r.application_record_id is not null)) limit 1
            """.trimIndent(),RecruitmentDb.scope+assetId).isNotEmpty()||RecruitmentDb.query(db,"""
                select a.id from hr_application a join hr_resume_version v
                  on v.id=a.resume_version_id and v.tenant_id=a.tenant_id and v.application_id=a.application_id
                where a.tenant_id=? and a.application_id=? and (v.asset_id=? or a.snapshot->>'assetId'=?) limit 1
            """.trimIndent(),RecruitmentDb.scope+listOf(assetId,assetId.toString())).isNotEmpty()
        },{
            val number=phone(contact)
            lockPerson(db,candidateId,number)
            recent(db,candidateId,number)
        })
    }
    /** Remember consumption even if a later resume revision replaces the application's current asset. */
    fun submitted(db:AnylineService<*>,assetId:Long,applicationId:Long,actor:RecruitmentDb.Actor) {
        val source=RecruitmentDb.row(db,"hr_asset",assetId,"upload_context::text as upload_context")
        val context=RecruitmentDb.jsonMap(source["uploadContext"])
        RecruitmentDb.update(db,"hr_asset",assetId,mapOf("uploadContext" to RecruitmentDb.encode(context+("applicationRecordId" to applicationId.toString()))),actor)
    }
}
