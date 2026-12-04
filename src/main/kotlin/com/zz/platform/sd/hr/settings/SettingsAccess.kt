package com.zz.platform.sd.hr.settings

import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.core.tool.session
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb

/** The framework authorizes the settings button; this guard validates its entry and employee. */
object SettingsAccess {
    val menus=setOf("aiDigestList","smsSettings","mailConnectionList","jobCategoryList","llmModelList","agentList","companyProfile","integrationSettings")
    fun actor(context:Context):RecruitmentDb.Actor {
        if(context.zzUrl.applicationId!="hr" || context.zzUrl.clientId!="qw" || context.zzUrl.menuId !in menus || PlatformHolder.getTenant()!=JobAccess.TENANT || PlatformHolder.getNoSession()  )JobRules.fail("基础设置入口无效",403)
        val user=session().getSessionUser()?:JobRules.fail("请先登录",401)
        val actor=RecruitmentDb.Actor(user.id?:JobRules.fail("会话无效",401),user.name.orEmpty(),"employee")
        com.zz.platform.sd.hr.security.HrAccess.requireEmployee(actor)
        return actor
    }
}
