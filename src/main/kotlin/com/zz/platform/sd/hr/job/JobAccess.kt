package com.zz.platform.sd.hr.job

import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.core.tool.session

object JobAccess {
    val TENANT: String get() = org.noear.solon.Solon.cfg().get("hr.recruitment.tenant-id")
        ?: JobRules.fail("招聘入口租户尚未配置", 503)
    const val APPLICATION = "hr"
    data class Actor(val id: Long, val name: String)
    fun admin(context: Context): Actor {
        if (context.zzUrl.applicationId != APPLICATION || context.zzUrl.clientId != "qw" || context.zzUrl.menuId != "jobList" ||
            PlatformHolder.getTenant() != TENANT || PlatformHolder.getNoSession()) JobRules.fail("职位管理入口无效", 403)
        com.zz.platform.sd.hr.security.HrAccess.requireEmployee(com.zz.platform.sd.hr.security.HrAccess.actor(context))
        val user = session().getSessionUser() ?: JobRules.fail("请先登录", 401)
        return Actor(user.id ?: JobRules.fail("会话无效", 401), user.name.orEmpty())
    }
    fun public(context: Context) {
        if (context.zzUrl.applicationId != APPLICATION || context.zzUrl.clientId != "h5" || context.zzUrl.menuId != "jobPortal" ||
            context.zzUrl.buttonId !in setOf("search", "detail") || PlatformHolder.getTenant() != TENANT ||
            PlatformHolder.getApplication() != APPLICATION || !PlatformHolder.getNoSession()) JobRules.fail("公开职位入口无效", 403)
    }
}
