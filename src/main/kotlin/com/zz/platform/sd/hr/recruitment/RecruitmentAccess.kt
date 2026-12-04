package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.core.tool.session
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules

object CandidateHolder {
    data class Principal(val id:Long,val name:String,val sessionId:Long,val identityProvider:String="legacy_sms")
    private val value=ThreadLocal<Principal>()
    fun get()=value.get()?:JobRules.fail("请先登录",401)
    fun set(principal:Principal){value.set(principal)}
    fun clear(){value.remove()}
    fun actor():RecruitmentDb.Actor { val p=get();return RecruitmentDb.Actor(p.id,p.name,"candidate") }
}
object RecruitmentAccess {
    val menus=setOf("mailCaptureList","applicationList","interviewList","appointmentList","evaluationList","recruitmentConfig","notificationList","privacyRequestList","dashboard")
    fun admin(context:Context):RecruitmentDb.Actor {
        if(context.zzUrl.menuId!="dashboard" && !org.noear.solon.Solon.cfg().getBool("hr.recruitment.enabled",false))JobRules.fail("招聘流程暂时维护中",503)
        if(context.zzUrl.applicationId!="hr" || context.zzUrl.clientId!="qw" || context.zzUrl.menuId !in menus || PlatformHolder.getTenant()!=JobAccess.TENANT || PlatformHolder.getNoSession()  )JobRules.fail("招聘管理入口无效",403)
        val user=session().getSessionUser()?:JobRules.fail("请先登录",401)
        val actor=RecruitmentDb.Actor(user.id?:JobRules.fail("会话无效",401),user.name.orEmpty(),"employee")
        com.zz.platform.sd.hr.security.HrAccess.requireEmployee(actor)
        return actor
    }
    fun candidate(context:Context):RecruitmentDb.Actor {
        if(context.zzUrl.applicationId!="hr" || context.zzUrl.clientId!="h5" || !PlatformHolder.getNoSession() || PlatformHolder.getTenant()!=JobAccess.TENANT)JobRules.fail("候选人入口无效",403)
        return CandidateHolder.actor()
    }
}
