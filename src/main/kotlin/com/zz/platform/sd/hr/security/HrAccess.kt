package com.zz.platform.sd.hr.security

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.core.tool.session
import com.zz.platform.sd.core.dataset.ConditionItem
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.service.AnylineService

/** Platform menu/button grants apply to every job; approval roles retain workflow meaning. */
object HrAccess {
    const val RECRUITER="hr_recruiter"
    const val APPROVER="hr_approver"
    const val HR_MANAGER="hr_manager"
    const val GENERAL_MANAGER="hr_general_manager"
    const val SETTINGS="hr_settings"
    const val OPERATOR="hr_operator"
    const val INTERVIEWER="hr_interviewer"
    fun members(db:AnylineService<*>,job:Long,role:String,person:Long?=null):List<Map<String,Any?>> {
        val filter=if(person==null)""else" and u.id=?"
        return RecruitmentDb.query(getSysDb(),"select distinct u.id,u.name from zz_user u join zz_tenant_application_user m on m.user_id=u.id join zz_user_role r on r.user_id=u.id and r.tenant_id=m.tenant_id and r.application_id=m.application_id join zz_tenant_role t on t.tenant_id=r.tenant_id and t.application_id=r.application_id and t.role_id=r.role_id and t.status=1 where u.status=1 and m.tenant_id=? and m.application_id=? and r.role_id=?$filter order by u.name,u.id",RecruitmentDb.scope+role+if(person==null)emptyList()else listOf(person))
    }

    fun actor(context:Context):RecruitmentDb.Actor {
        if(context.zzUrl.applicationId!="hr"||context.zzUrl.clientId!="qw"||PlatformHolder.getTenant()!=JobAccess.TENANT||PlatformHolder.getNoSession())JobRules.fail("员工入口无效",403)
        val user=session().getSessionUser()?:JobRules.fail("请先登录",401)
        return RecruitmentDb.Actor(user.id?:JobRules.fail("会话无效",401),user.name.orEmpty(),"employee")
    }
    fun root(actor:RecruitmentDb.Actor):Boolean = actor.type=="employee" && RecruitmentDb.query(getSysDb(),"select r.id from zz_user_role r join zz_user u on u.id=r.user_id where r.user_id=? and r.role_id='root' and u.status=1 limit 1",listOf(actor.id)).isNotEmpty()
    fun member(actor:RecruitmentDb.Actor):Boolean = actor.type=="employee" && RecruitmentDb.query(getSysDb(),"select u.id from zz_user u join zz_tenant_application_user m on m.user_id=u.id where u.id=? and u.status=1 and m.tenant_id=? and m.application_id=? limit 1",listOf(actor.id)+RecruitmentDb.scope).isNotEmpty()
    fun platformRole(actor:RecruitmentDb.Actor,role:String):Boolean = member(actor) && RecruitmentDb.query(getSysDb(),"select r.id from zz_user_role r join zz_tenant_role t on t.tenant_id=r.tenant_id and t.application_id=r.application_id and t.role_id=r.role_id and t.status=1 where r.user_id=? and r.tenant_id=? and r.application_id=? and r.role_id=? limit 1",listOf(actor.id)+RecruitmentDb.scope+role).isNotEmpty()
    /** For presentation or queued work outside Dataset invocation; reuse the framework's exact button policy. */
    fun hasButton(actor:RecruitmentDb.Actor,menu:String,button:String):Boolean {
        if(actor.type!="employee"||actor.id<=0)return false
        if(root(actor))return true
        if(!member(actor))return false
        val roles=RecruitmentDb.query(getSysDb(),"select r.role_id from zz_user_role r join zz_tenant_role t on t.tenant_id=r.tenant_id and t.application_id=r.application_id and t.role_id=r.role_id and t.status=1 where r.user_id=? and r.tenant_id=? and r.application_id=?",listOf(actor.id)+RecruitmentDb.scope).map{it["roleId"].toString()}
        return org.noear.solon.Solon.context().getBean(com.zz.platform.sd.auth.repo.AuthRepo::class.java).verify(RecruitmentDb.scope[0].toString(),"hr",roles,actor.id,menu,button)
    }
    fun grants(actor:RecruitmentDb.Actor,roles:Set<String>,db:AnylineService<*> = RecruitmentDb.db()):List<Map<String,Any?>> {
        if(actor.type!="employee"||!member(actor))return emptyList()
        val permissions=RecruitmentDb.query(getSysDb(),"select distinct p.menu_id,p.button_id from zz_permission p join zz_user_role r on r.role_id=p.role_id and r.tenant_id=p.tenant_id and r.application_id=p.application_id join zz_tenant_role t on t.role_id=r.role_id and t.tenant_id=r.tenant_id and t.application_id=r.application_id and t.status=1 where r.user_id=? and r.tenant_id=? and r.application_id=?",listOf(actor.id)+RecruitmentDb.scope)
        val roleIds=RecruitmentDb.query(getSysDb(),"select role_id from zz_user_role where user_id=? and tenant_id=? and application_id=?",listOf(actor.id)+RecruitmentDb.scope).map{it["roleId"].toString()}
        val administratorPermissions=if(roleIds.any{it in setOf("admin","super")}) {
            val auth=org.noear.solon.Solon.context().getBean(com.zz.platform.sd.auth.repo.AuthRepo::class.java)
            RecruitmentDb.query(getSysDb(),"select menu_id,button_id from zz_tenant_menu_button where tenant_id=? and application_id=? and client='qw'",RecruitmentDb.scope).filter{
                auth.verify(RecruitmentDb.scope[0].toString(),"hr",roleIds,actor.id,it["menuId"].toString(),it["buttonId"].toString())
            }
        }else emptyList()
        val effectivePermissions=permissions+administratorPermissions
        val offerRead=roles==com.zz.platform.sd.hr.offer.OfferApprovalRules.readers && effectivePermissions.any{it["menuId"]=="offerList"}
        return roles.filter{role->
            when(role){
                HR_MANAGER,GENERAL_MANAGER,INTERVIEWER->platformRole(actor,role)
                APPROVER->offerRead||effectivePermissions.any{HrPermissionPolicy.allows(role,it["menuId"].toString(),it["buttonId"].toString())}
                else->effectivePermissions.any{HrPermissionPolicy.allows(role,it["menuId"].toString(),it["buttonId"].toString())}
            }
        }.map{mapOf("roleId" to it,"jobId" to 0L)}
    }
    /** The framework authorizes the exact menu/button and its Mapping before invoking a Dataset.
     * Services only validate employee identity; they must not infer another grant from a role or job.
     * Workflow role selection remains in grants/platformRole (for example Offer approval nodes).
     */
    fun requireEmployee(actor:RecruitmentDb.Actor) {
        if(actor.type!="employee"||actor.id<=0)JobRules.fail("员工身份无效",403)
    }
    fun jobIds(actor:RecruitmentDb.Actor,roles:Set<String> = setOf(RECRUITER,APPROVER)):List<Long>? {
        requireEmployee(actor)
        return null
    }
    fun conditions(column:String,actor:RecruitmentDb.Actor,roles:Set<String> = setOf(RECRUITER,APPROVER)):List<ConditionItem> {
        requireEmployee(actor)
        return emptyList()
    }

    fun asset(actor:RecruitmentDb.Actor,assetId:Long) {
        if(actor.type!="employee")return
        requireEmployee(actor)
        val asset=RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",assetId,"id,candidate_id,kind,upload_context::text as upload_context")
        if(asset["kind"]=="rtc_photo"){com.zz.platform.sd.hr.recruitment.RtcPhotoAccess.read(asset,actor);return}
        if(root(actor))return
        if(com.zz.platform.sd.hr.offer.OfferAssetAccess.check(actor,asset))return
        val rows=RecruitmentDb.query("select id,job_id from hr_application where tenant_id=? and application_id=? and archived=false and (snapshot->>'assetId'=? or resume_version_id in (select id from hr_resume_version where asset_id=?)) limit 100",RecruitmentDb.scope+listOf(assetId.toString(),assetId))
        if(rows.isNotEmpty())return
        val offline=RecruitmentDb.query("select r.id,r.job_id,r.founder from hr_offline_resume r join hr_asset s on s.candidate_id=coalesce(r.claimed_by,r.candidate_id) and s.tenant_id=r.tenant_id and s.application_id=r.application_id where r.tenant_id=? and r.application_id=? and s.id=? and (r.asset_id=s.id or s.upload_context->>'offlineId'=cast(r.id as text) and s.upload_context->>'imageGroup'='true')",RecruitmentDb.scope+assetId)
        if(offline.any{row->try{com.zz.platform.sd.hr.recruitment.OfflineIntakeAccess.require(row,actor);true}catch(e:com.zz.platform.sd.core.exception.ZZException){if(e.code!=403)throw e;false}})return
        // Keep files linked to a record within the current tenant/application.
        val photo=RecruitmentDb.query("select a.job_id from hr_asset s join hr_interview i on i.id=s.interview_id and i.tenant_id=s.tenant_id and i.application_id=s.application_id join hr_application a on a.id=i.application_record_id where s.tenant_id=? and s.application_id=? and s.id=? and s.kind='photo'",RecruitmentDb.scope+assetId).firstOrNull()
        if(photo!=null){requireEmployee(actor);return}
        JobRules.fail("无权读取该文件",403)
    }
}
