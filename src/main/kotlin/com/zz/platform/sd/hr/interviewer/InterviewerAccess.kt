package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb

object InterviewerAccess {
    fun actor(context:Context,admin:Boolean):RecruitmentDb.Actor {
        val menu=context.zzUrl.menuId
        if(context.zzUrl.applicationId!="hr"||context.zzUrl.clientId!="qw"||PlatformHolder.getTenant()!=JobAccess.TENANT||PlatformHolder.getNoSession()||menu !in (if(admin)setOf("interviewerList")else setOf("myAvailability","interviewTaskList")))JobRules.fail("面试官入口无效",403)
        return com.zz.platform.sd.hr.security.HrAccess.actor(context)
    }
}
