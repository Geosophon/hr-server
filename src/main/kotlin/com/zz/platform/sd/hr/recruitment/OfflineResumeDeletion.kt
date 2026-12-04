package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.logging.FailureLog
import org.anyline.service.AnylineService

/** Preserve foreign keys/audit tombstones, but release deleted intakes' exclusive content. */
internal object OfflineResumeDeletion {
    private fun sameDocument(left:String,right:String)="""
        ($left.id=$right.id or ($left.upload_context->>'imageGroup'='true' and $right.upload_context->>'imageGroup'='true'
          and $left.candidate_id=$right.candidate_id and $left.upload_context->>'offlineId'=$right.upload_context->>'offlineId'
          and coalesce($left.upload_context->>'imageGroupId','')=coalesce($right.upload_context->>'imageGroupId','')))
    """.trimIndent()

    /** Active roots protect every page, including references to a retained historical version. */
    private fun liveReferences(asset:String)="""
        exists(select 1 from hr_asset root where root.tenant_id=$asset.tenant_id and root.application_id=$asset.application_id
          and ${sameDocument("root",asset)} and (
            exists(select 1 from hr_offline_resume live where live.tenant_id=root.tenant_id and live.application_id=root.application_id
              and live.archived=false and live.asset_id=root.id)
            or exists(select 1 from hr_application app left join hr_resume_version v on v.id=app.resume_version_id
              and v.tenant_id=app.tenant_id and v.application_id=app.application_id
              where app.tenant_id=root.tenant_id and app.application_id=root.application_id and app.archived=false
                and (v.asset_id=root.id or app.snapshot->>'assetId'=cast(root.id as text)))))
    """.trimIndent()

    /** Only explicit deletion releases dedup; merge archives and ordinary historical versions still count. */
    fun releasedSql(asset:String)="""
        (exists(select 1 from hr_offline_resume removed where removed.tenant_id=$asset.tenant_id and removed.application_id=$asset.application_id
          and cast(removed.id as text)=$asset.upload_context->>'offlineId' and removed.archived=true and removed.state='closed'
          and exists(select 1 from hr_audit audit where audit.tenant_id=removed.tenant_id and audit.application_id=removed.application_id
            and audit.entity_type='offline_resume' and audit.entity_id=removed.id and audit.operation='delete'))
          and not (${liveReferences(asset)}))
    """.trimIndent()

    fun retire(db:AnylineService<*>,offlineId:Long,actor:RecruitmentDb.Actor):List<String> {
        val candidates=RecruitmentDb.query(db,"select a.id,a.storage_key from hr_asset a where a.tenant_id=? and a.application_id=? and a.kind='resume' and a.upload_context->>'offlineId'=? and ${releasedSql("a")} for update of a",RecruitmentDb.scope+offlineId.toString())
        val empty=ResumeRecord.storage(ResumeRecord.data(null))
        for(asset in candidates){
            val id=JobRules.positiveId(asset["id"])
            RecruitmentDb.update(db,"hr_asset",id,mapOf("status" to "deleted"),actor)
            RecruitmentDb.updateWhere(db,"hr_resume_parse",empty+mapOf("state" to "cancelled","output" to "{}","parseTrace" to "{}","errorCode" to null,"leaseUntil" to null),"asset_id=?",listOf(id),actor,incrementRevision=true)
            RecruitmentDb.updateWhere(db,"hr_resume_version",empty+mapOf("profile" to "{}","resumeText" to "","contactPhone" to null,"confirmed" to false),"asset_id=?",listOf(id),actor)
        }
        return candidates.map{it["storageKey"].toString()}.distinct()
    }

    /** Run after the metadata transaction commits; never delete a file while rollback can restore it. */
    fun discard(keys:List<String>,assets:AssetService):Int {
        var pending=0
        for(key in keys){
            try {
                // Reordering/merging can share a storage key across several asset rows.
                val shared=RecruitmentDb.query("select id from hr_asset where storage_key=? and status='validated' limit 1",listOf(key)).isNotEmpty()
                if(!shared)assets.discardResumeFragment(key)
            } catch(cause:Exception){
                pending++
                FailureLog.error("offline.delete.file_cleanup.failed",cause)
            }
        }
        return pending
    }
}
