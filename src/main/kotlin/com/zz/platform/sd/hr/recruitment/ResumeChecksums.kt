package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.anyline.service.AnylineService
import java.security.MessageDigest

/** Exact content equality within the deployment scope; filenames and recruiter/job do not affect identity. */
internal object ResumeChecksums {
    const val duplicateMessage="该简历已收录，已跳过重复简历"
    fun sha256(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
    fun hash(value:Any?):String {
        val result=value?.toString().orEmpty().lowercase()
        if(!Regex("[a-f0-9]{64}").matches(result))JobRules.fail("文件SHA-256校验值无效",400)
        return result
    }
    fun document(pages:List<String>):String {
        require(pages.isNotEmpty())
        pages.forEach{hash(it)}
        // A one-page image group and a legacy single image have the same identity.
        return if(pages.size==1)pages.single() else sha256(("resume-pages-v1\n"+pages.joinToString("\n")).toByteArray(Charsets.UTF_8))
    }
    fun lock(db:AnylineService<*>,pages:List<String>) {
        RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("offline-content:${RecruitmentDb.scope.joinToString(":")}:${document(pages)}"))
    }
    /** Derive legacy group identity from verified assets so deployment needs no data rewrite. */
    fun matches(db:AnylineService<*>,pages:List<String>,excludeId:Long?=null):List<Map<String,Any?>> {
        val matches=RecruitmentDb.query(db,"""
            select r.id,r.job_id,r.asset_id,r.revision,r.state,r.file_name,r.source,r.founder,coalesce(j.title,'不确定') as job_title,case when a.upload_context->>'imageGroup'='true' then
              (select string_agg(s.sha256,',' order by cast(s.upload_context->>'pageIndex' as int),s.id)
               from hr_asset s where s.tenant_id=r.tenant_id and s.application_id=r.application_id
               and s.candidate_id=coalesce(r.claimed_by,r.candidate_id) and s.kind='resume' and s.status='validated'
               and s.upload_context->>'offlineId'=cast(r.id as text) and s.upload_context->>'imageGroup'='true'
               and coalesce(s.upload_context->>'imageGroupId','')=coalesce(a.upload_context->>'imageGroupId',''))
              else a.sha256 end as page_hashes
            from hr_offline_resume r join hr_asset a on a.id=r.asset_id
              and a.tenant_id=r.tenant_id and a.application_id=r.application_id and a.candidate_id=coalesce(r.claimed_by,r.candidate_id)
            left join hr_job j on j.id=r.job_id and j.tenant_id=r.tenant_id and j.application_id=r.application_id
            where r.tenant_id=? and r.application_id=? and r.archived=false and r.state<>'awaiting_file'
              and a.kind='resume' and a.status='validated' and a.sha256=?
        """.trimIndent(),RecruitmentDb.scope+pages.first())
        return matches.filter{it["id"].toString()!=excludeId?.toString()&&it["pageHashes"]==pages.joinToString(",")}
    }
    /** Read an entire immutable version, never a single page of a multi-page resume. */
    fun pages(db:AnylineService<*>,assetId:Long):List<String> {
        val asset=RecruitmentDb.row(db,"hr_asset",assetId,"id,candidate_id,kind,status,sha256,upload_context::text as upload_context")
        if(asset["kind"]!="resume"||asset["status"]!="validated")JobRules.fail("简历文件不可用",409)
        val context=RecruitmentDb.jsonMap(asset["uploadContext"])
        if(context["imageGroup"]!=true)return listOf(hash(asset["sha256"]))
        val group=context["imageGroupId"]?.toString().orEmpty()
        val records=RecruitmentDb.query(db,"select sha256,status from hr_asset where tenant_id=? and application_id=? and candidate_id=? and kind='resume' and upload_context->>'offlineId'=? and upload_context->>'imageGroup'='true' and "+
            (if(group.isEmpty())"coalesce(upload_context->>'imageGroupId','')=''"else"upload_context->>'imageGroupId'=?")+
            " order by (upload_context->>'pageIndex')::int,id",RecruitmentDb.scope+listOf(JobRules.positiveId(asset["candidateId"]),context["offlineId"].toString())+listOfNotNull(group.takeIf{it.isNotEmpty()}))
        if(records.size!=context["pageCount"]?.toString()?.toIntOrNull()||records.any{it["status"]!="validated"})JobRules.fail("简历文件尚未传齐",409)
        return records.map{hash(it["sha256"])}
    }
    /** All three channels share this exact-content gate, including retained historical versions except explicitly deleted intakes. */
    fun exists(db:AnylineService<*>,pages:List<String>,excludeId:Long?=null,excludeAssetId:Long?=null):Boolean {
        document(pages)
        val exclude=(if(excludeId==null)""else" and coalesce(a.upload_context->>'offlineId','')<>?")+
            (if(excludeAssetId==null)""else" and a.id<>?")
        // CAST syntax avoids Anyline interpreting PostgreSQL double-colon casts as named parameters.
        return RecruitmentDb.query(db,"""
            select a.id,case when a.upload_context->>'imageGroup'='true' then
                (select case when count(*)=cast(a.upload_context->>'pageCount' as int)
                    and count(distinct s.upload_context->>'pageIndex')=count(*)
                    then string_agg(s.sha256,',' order by cast(s.upload_context->>'pageIndex' as int),s.id) end
                 from hr_asset s where s.tenant_id=a.tenant_id and s.application_id=a.application_id
                   and s.candidate_id=a.candidate_id and s.kind='resume' and s.status='validated'
                   and s.upload_context->>'imageGroup'='true'
                   and s.upload_context->>'offlineId'=a.upload_context->>'offlineId'
                   and coalesce(s.upload_context->>'imageGroupId','')=coalesce(a.upload_context->>'imageGroupId',''))
                else a.sha256 end as page_hashes
            from hr_asset a
            where a.tenant_id=? and a.application_id=? and a.kind='resume' and a.status='validated' and a.sha256=?
              and (coalesce(a.upload_context->>'imageGroup','false')<>'true' or a.upload_context->>'pageIndex'='0')
              and not (${OfflineResumeDeletion.releasedSql("a")})
              $exclude
        """.trimIndent(),RecruitmentDb.scope+pages.first()+listOfNotNull(excludeId?.toString(),excludeAssetId))
            .any{it["pageHashes"]==pages.joinToString(",")}
    }
}
