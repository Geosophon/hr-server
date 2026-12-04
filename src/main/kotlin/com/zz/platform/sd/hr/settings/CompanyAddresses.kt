package com.zz.platform.sd.hr.settings

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.service.AnylineService

internal object CompanyAddresses {
    fun validate(value:Any?):List<String> {
        if(value==null)return emptyList()
        val rows=value as? List<*>?:JobRules.fail("公司地址须为列表",400)
        if(rows.size>20)JobRules.fail("公司地址最多20个",400)
        val addresses=rows.map{if(it !is String||it.trim().isEmpty()||it.trim().length>1000)JobRules.fail("每个公司地址须为1–1000字",400);it.trim()}
        if(addresses.distinct().size!=addresses.size)JobRules.fail("公司地址不能重复",400)
        return addresses
    }
    fun decode(value:Any?):List<String> = validate(if(value is String)RecruitmentDb.json.readValue(value,List::class.java)else value)
    fun available(db:AnylineService<*>):List<String> = RecruitmentDb.query(db,"select addresses::text as addresses from hr_company_profile where tenant_id=? and application_id=? and archived=false and status='published' order by version_no desc limit 1",RecruitmentDb.scope).firstOrNull()?.let{decode(it["addresses"])}?:emptyList()
}
