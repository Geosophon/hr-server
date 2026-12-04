package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.settings.CategoryService
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component

/** Platform zz_user is the employee identity; HR stores interview preferences, never new platform accounts. */
@Component
class InterviewerService(private val categories:CategoryService,private val jobScopes:InterviewerJobService){
    val defaults=mapOf("enabled" to true,"weeklyLimit" to 3,"includedRounds" to emptyList<Int>(),"excludedRounds" to emptyList<Int>(),"jobIds" to emptyList<String>(),"windows" to emptyList<Any>(),"exceptions" to emptyList<Any>(),"timezone" to "Asia/Shanghai")
    private val columns="id,employee_id,employee_name,enabled,weekly_limit,timezone,revision,included_rounds::text as included_rounds,excluded_rounds::text as excluded_rounds"
    private fun rootFixture():Boolean=org.noear.solon.Solon.cfg().get("solon.env")=="test"&&org.noear.solon.Solon.cfg().getBool("hr.interviewer.allow-root-fixture",false)
    fun employees():List<Map<String,Any?>> = RecruitmentDb.query(getSysDb(),"select u.id,u.name,u.code from zz_user u where u.id>0 and u.status=1 and (exists(select 1 from zz_tenant_application_user m where m.user_id=u.id and m.tenant_id=? and m.application_id='hr') or (?=true and u.code='root')) order by u.name,u.id limit 2000",listOf(RecruitmentDb.scope[0],rootFixture())).map{mapOf("value" to it["id"],"label" to it["name"].toString()+"（"+it["code"]+"）")}
    private fun employee(id:Long,activeOnly:Boolean):String = RecruitmentDb.query(getSysDb(),"select u.name from zz_user u where u.id=? and (?=false or u.status=1) and (exists(select 1 from zz_tenant_application_user m where m.user_id=u.id and m.tenant_id=? and m.application_id='hr') or (?=true and u.code='root'))",listOf(id,activeOnly,RecruitmentDb.scope[0],rootFixture())).firstOrNull()?.get("name")?.toString()?:JobRules.fail("员工不在当前租户或账号不可用",400)
    fun row(id:Long,db:AnylineService<*> = RecruitmentDb.db(),lock:Boolean=false)=RecruitmentDb.row(db,"hr_interviewer",id,columns,lock)
    private fun eligibleEmployees():List<Map<String,Any?>> {
        val fixture=rootFixture()
        // Roster eligibility follows the framework confirmation button, including custom roles.
        return RecruitmentDb.query(getSysDb(),"select u.id,u.name from zz_user u where u.id>0 and u.status=1 and (exists(select 1 from zz_tenant_application_user m where m.user_id=u.id and m.tenant_id=? and m.application_id='hr') or (?=true and u.code='root')) and (exists(select 1 from zz_user_role r join zz_tenant_role t on t.tenant_id=r.tenant_id and t.application_id=r.application_id and t.role_id=r.role_id and t.status=1 join zz_permission p on p.tenant_id=r.tenant_id and p.application_id=r.application_id and p.role_id=r.role_id join zz_tenant_menu_button b on b.tenant_id=p.tenant_id and b.application_id=p.application_id and b.menu_id=p.menu_id and b.button_id=p.button_id and b.client='qw' where r.user_id=u.id and r.tenant_id=? and r.application_id=? and p.menu_id='interviewTaskList' and p.button_id='confirmSlots') or (?=true and exists(select 1 from zz_user_role r where r.user_id=u.id and r.role_id='root')))",listOf(RecruitmentDb.scope[0],fixture)+RecruitmentDb.scope+listOf(fixture))
    }
    fun eligibleEmployeeIds():Set<Long> = eligibleEmployees().map{JobRules.positiveId(it["id"],"员工ID")}.toSet()

    /** Only fills missing preferences. Existing values, revisions and explicit disablement are preserved. */
    fun synchronizeRoster(actor:RecruitmentDb.Actor,onlyEmployeeId:Long?=null) {
        val employees=eligibleEmployees().filter{onlyEmployeeId==null||it["id"].toString()==onlyEmployeeId.toString()}
        if(onlyEmployeeId!=null&&employees.isEmpty())JobRules.fail("当前账号没有面试确认按钮权限或员工身份已停用",403)
        if(employees.isEmpty())return
        fun existing(db:AnylineService<*>)=RecruitmentDb.query(db,"select employee_id from hr_interviewer where tenant_id=? and application_id=?",RecruitmentDb.scope).map{it["employeeId"].toString()}.toSet()
        val known=existing(RecruitmentDb.db())
        if(employees.all{it["id"].toString() in known})return
        RecruitmentDb.tx { db ->
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("hr:${RecruitmentDb.scope[0]}:interviewers"))
            val current=existing(db)
            for(employee in employees)if(employee["id"].toString() !in current) {
                RecruitmentDb.insert(db,"hr_interviewer",mapOf("employeeId" to JobRules.positiveId(employee["id"]),"employeeName" to employee["name"].toString(),"enabled" to true,"weeklyLimit" to 3,"timezone" to "Asia/Shanghai","revision" to 1),actor)
            }
        }
    }

    private fun requireInterviewer(actor:RecruitmentDb.Actor) {
        com.zz.platform.sd.hr.security.HrAccess.requireEmployee(actor)
        if(actor.id !in eligibleEmployeeIds())JobRules.fail("当前账号没有面试确认按钮权限或员工身份已停用",403)
    }

    fun detail(id:Long,db:AnylineService<*> = RecruitmentDb.db()):Map<String,Any?> {
        val profile=row(id,db)
        jobScopes.requireReady(db)
        val ids=jobScopes.jobIds(db,id)
        return profile+mapOf("includedRounds" to InterviewerRules.storedRounds(profile["includedRounds"]),"excludedRounds" to InterviewerRules.storedRounds(profile["excludedRounds"]),"jobIds" to ids)+timeSettings(id,db)
    }
    fun timeSettings(id:Long,db:AnylineService<*> = RecruitmentDb.db()):Map<String,Any?> {
        val windows=RecruitmentDb.query(db,"select weekday,start_minute,end_minute from hr_interviewer_availability where tenant_id=? and application_id=? and interviewer_id=? and enabled=true order by weekday,start_minute",RecruitmentDb.scope+id).map{mapOf("weekday" to it["weekday"],"start" to InterviewerRules.clock(it["startMinute"]),"end" to InterviewerRules.clock(it["endMinute"]))}
        val exceptions=RecruitmentDb.query(db,"select date_local,start_minute,end_minute,available,reason from hr_interviewer_exception where tenant_id=? and application_id=? and interviewer_id=? and enabled=true order by date_local,start_minute",RecruitmentDb.scope+id).map{mapOf("date" to it["dateLocal"].toString(),"start" to InterviewerRules.clock(it["startMinute"]),"end" to InterviewerRules.clock(it["endMinute"]),"available" to it["available"],"reason" to it["reason"])}
        return mapOf("windows" to windows,"exceptions" to exceptions)
    }
    private fun own(actor:RecruitmentDb.Actor,db:AnylineService<*> = RecruitmentDb.db()):Map<String,Any?> {
        if(actor.type!="employee")JobRules.fail("面试官身份无效",403)
        return RecruitmentDb.query(db,"select $columns from hr_interviewer where tenant_id=? and application_id=? and employee_id=? and enabled=true",RecruitmentDb.scope+actor.id).firstOrNull()?:JobRules.fail("尚未登记为当前应用的面试官",403)
    }
    fun myDetail(actor:RecruitmentDb.Actor):Map<String,Any?> {requireInterviewer(actor);val mine=own(actor);return detail(JobRules.positiveId(mine["id"]))}
    fun myAvailability(actor:RecruitmentDb.Actor):Map<String,Any?> {
        if(actor.type!="employee")JobRules.fail("面试官身份无效",403)
        synchronizeRoster(actor,actor.id)
        val profile=RecruitmentDb.query("select $columns from hr_interviewer where tenant_id=? and application_id=? and employee_id=?",RecruitmentDb.scope+actor.id).singleOrNull()
        if(profile==null||profile["enabled"]!=true)return mapOf("configured" to false,"message" to "面试官配置已停用，请联系 HR 确认后再维护本人设置。")
        return detail(JobRules.positiveId(profile["id"]))+mapOf("configured" to true)
    }
    private fun replaceTime(db:AnylineService<*>,id:Long,windows:List<Map<String,Any?>>,exceptions:List<Map<String,Any?>>,actor:RecruitmentDb.Actor){
        RecruitmentDb.updateWhere(db,"hr_interviewer_availability",mapOf("enabled" to false),"interviewer_id=? and enabled=true",listOf(id),actor)
        RecruitmentDb.updateWhere(db,"hr_interviewer_exception",mapOf("enabled" to false),"interviewer_id=? and enabled=true",listOf(id),actor)
        windows.forEach{RecruitmentDb.insert(db,"hr_interviewer_availability",it+mapOf("interviewerId" to id,"enabled" to true),actor)}
        exceptions.forEach{RecruitmentDb.insert(db,"hr_interviewer_exception",it+mapOf("interviewerId" to id,"enabled" to true),actor)}
    }
    fun save(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> = savePreferences(input,actor,false)

    private fun savePreferences(input:Map<String,Any?>,actor:RecruitmentDb.Actor,personal:Boolean):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","employeeId","enabled","weeklyLimit","jobIds","includedRounds","excludedRounds","windows","exceptions"))
        val id=input["id"]?.let{JobRules.positiveId(it)};val employeeId=JobRules.positiveId(input["employeeId"],"面试人员")
        // System identity reads are intentionally outside the HR transaction.
        val name=employee(employeeId,input["enabled"]!=false)
        if(input["enabled"]!=false&&employeeId !in eligibleEmployeeIds())JobRules.fail("请先为该员工授权面试确认按钮，再启用面试配置",400)
        if(input["enabled"]!=null && input["enabled"] !is Boolean)JobRules.fail("启用状态无效",400)
        val enabled=input["enabled"]?:true;val weekly=JobRules.integer(input["weeklyLimit"]?:3,"每周最多面试次数",1,30)
        val jobIds=InterviewerRules.selectionIds(input["jobIds"],"职位")
        val windows=InterviewerRules.windows(input["windows"]);val exceptions=InterviewerRules.exceptions(input["exceptions"])
        val result=RecruitmentDb.tx{db->
            categories.lock(db)
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("hr:${RecruitmentDb.scope[0]}:interviewers"))
            val old=id?.let{row(it,db,true)}
            if(old!=null){RecruitmentRules.checkRevision(old,input);if(old["employeeId"].toString()!=employeeId.toString())JobRules.fail("已登记的面试人员不可更换",400)}else if(input.containsKey("expectedRevision"))JobRules.fail("新增面试官不需要修订号",400)
            if(personal&&old?.get("enabled")!=true)JobRules.fail("面试官配置已停用，请联系 HR 确认",403)
            val included=if(input.containsKey("includedRounds"))InterviewerRules.rounds(input["includedRounds"])else InterviewerRules.storedRounds(old?.get("includedRounds"))
            val excluded=if(input.containsKey("excludedRounds"))InterviewerRules.rounds(input["excludedRounds"])else InterviewerRules.storedRounds(old?.get("excludedRounds"))
            InterviewerRules.validateRounds(included,excluded)
            val duplicate=RecruitmentDb.query(db,"select id from hr_interviewer where tenant_id=? and application_id=? and employee_id=?",RecruitmentDb.scope+employeeId).firstOrNull()
            if(duplicate!=null&&duplicate["id"].toString()!=id?.toString())JobRules.fail("该员工已登记为面试官",409)
            val data=mapOf("includedRounds" to RecruitmentDb.encode(included),"excludedRounds" to RecruitmentDb.encode(excluded),"employeeId" to employeeId,"employeeName" to name,"enabled" to enabled,"weeklyLimit" to weekly,"timezone" to "Asia/Shanghai","revision" to ((old?.get("revision")?.toString()?.toInt()?:0)+1))
            val saved=if(id==null)RecruitmentDb.insert(db,"hr_interviewer",data,actor)else{RecruitmentDb.update(db,"hr_interviewer",id,data,actor);id}
            jobScopes.replaceForInterviewer(db,saved,jobIds,actor)
            replaceTime(db,saved,windows,exceptions,actor);saved
        }
        return detail(result)
    }
    fun remove(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision"))
        val id=JobRules.positiveId(input["id"],"面试官ID")
        val eligible=eligibleEmployeeIds()
        return RecruitmentDb.tx{db->
            categories.lock(db)
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("hr:${RecruitmentDb.scope[0]}:interviewers"))
            val profile=row(id,db,true)
            RecruitmentRules.checkRevision(profile,input)
            if(JobRules.positiveId(profile["employeeId"]) in eligible)JobRules.fail("该员工仍具有面试官角色，无需删除配置；暂停面试请停用",409)
            val references=RecruitmentDb.query(db,"select (select count(*) from hr_schedule_proposal where tenant_id=? and application_id=? and interviewer_id=?) as proposals,(select count(*) from (select id from hr_appointment where tenant_id=? and application_id=? and interviewer_id=? union select appointment_id from hr_appointment_participant where tenant_id=? and application_id=? and kind='employee' and participant_id=?) history) as appointments",RecruitmentDb.scope+id+RecruitmentDb.scope+id+RecruitmentDb.scope+profile["employeeId"].toString().toLong()).single()
            val proposalCount=references["proposals"].toString().toLong()
            val appointmentCount=references["appointments"].toString().toLong()
            if(proposalCount>0||appointmentCount>0)JobRules.fail("该面试官关联排期 $proposalCount 条、面试邀约 $appointmentCount 条（包含已取消和已完成的历史记录），不能删除；请停用，或先清理关联测试记录",409)
            val snapshot=detail(id,db)
            jobScopes.replaceForInterviewer(db,id,emptyList(),actor)
            for(table in listOf("hr_interviewer_job","hr_interviewer_category","hr_interviewer_availability","hr_interviewer_exception")){
                RecruitmentDb.execute(db,"delete from $table where tenant_id=? and application_id=? and interviewer_id=?",RecruitmentDb.scope+id)
            }
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "interviewer","entityId" to id,"operation" to "remove_interviewer","reason" to "删除未关联面试安排的面试官配置","metadata" to RecruitmentDb.encode(snapshot)),actor)
            RecruitmentDb.execute(db,"delete from hr_interviewer where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+id)
            mapOf("id" to id.toString(),"removed" to true)
        }
    }
    fun saveMine(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("expectedRevision","jobIds","weeklyLimit","includedRounds","excludedRounds","windows","exceptions"))
        requireInterviewer(actor)
        val current=detail(JobRules.positiveId(own(actor)["id"]))
        // Recheck enablement under the same row lock as the revision; an HR disable must win.
        return savePreferences(mapOf(
            "id" to current["id"],"employeeId" to actor.id,"enabled" to true,
            "expectedRevision" to input["expectedRevision"],
            "jobIds" to if(input.containsKey("jobIds"))input["jobIds"]else current["jobIds"],
            "weeklyLimit" to if(input.containsKey("weeklyLimit"))input["weeklyLimit"]else current["weeklyLimit"],
            "includedRounds" to if(input.containsKey("includedRounds"))input["includedRounds"]else current["includedRounds"],
            "excludedRounds" to if(input.containsKey("excludedRounds"))input["excludedRounds"]else current["excludedRounds"],
            "windows" to input["windows"],"exceptions" to input["exceptions"]
        ),actor,true)
    }
}
