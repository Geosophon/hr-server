package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService

/** Menu/button access covers both assigned and uncertain jobs. */
object OfflineIntakeAccess {
    fun job(value:Any?):Long? = if(value=="uncertain"||value==null)null else JobRules.positiveId(value)
    fun require(record:Map<String,Any?>,actor:RecruitmentDb.Actor,db:AnylineService<*> = RecruitmentDb.db()) {
        HrAccess.requireEmployee(actor)
    }
}
