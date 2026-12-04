package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.hr.interviewer.AvailableSlotService
import com.zz.platform.sd.hr.interviewer.InterviewerRules
import com.zz.platform.sd.hr.interviewer.InterviewerService
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.offer.OfferRules
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService

/** A wish to interview is independent of an appointment and never confirms a time. */
object InterviewInterestRules {
    val resetEvents=setOf("screen_requested","recommended_job_selected","offline_withdrawn")
    val excludedPoolStates=RecruitmentRules.terminal+setOf("resume_pending","resume_manual","screening_pending","screening_manual")+OfferRules.applicationLabels.keys
    fun poolState(state:Any?,archived:Any?):Boolean = archived!=true && state!=null &&
        state !in excludedPoolStates
    fun canExpress(app:Map<String,Any?>):Boolean = poolState(app["state"],app["archived"]) &&
        (app["state"]!="decision_pending" || app["latestConclusion"]=="reserve")
    fun canSchedule(app:Map<String,Any?>,hasActive:Boolean,hasOffer:Boolean):Boolean =
        app["archived"]!=true && app["state"] in InterviewFlow.waiting && !hasActive && !hasOffer
    fun cycle(events:List<Map<String,Any?>>):String? {
        val last=events.filter{it["eventType"]=="human_screen" || it["eventType"] in resetEvents}
            .maxByOrNull{JobRules.positiveId(it["id"])}?:return null
        return last["id"].toString().takeIf{last["eventType"]=="human_screen"&&RecruitmentDb.jsonMap(last["payload"])["decision"]=="pass"}
    }
}

object InterviewInterests {
    // IDs are the existing ordered Snowflake event sequence, including resets in the same millisecond.
    fun cycleSql(alias:String):String {
        require(alias in setOf("a","t1"))
        return "(select case when e.event_type='human_screen' and e.payload->>'decision'='pass' then e.id end from hr_application_event e where e.tenant_id=$alias.tenant_id and e.application_id=$alias.application_id and e.application_record_id=$alias.id and e.event_type in ('human_screen','screen_requested','recommended_job_selected','offline_withdrawn') order by e.id desc limit 1)"
    }
    fun poolSql(alias:String):String = "$alias.archived=false and $alias.state not in (${InterviewInterestRules.excludedPoolStates.joinToString{ "'$it'" }}) and ${cycleSql(alias)} is not null"
    private val appColumns="id,job_id,candidate_id,resume_version_id,state,archived,revision,current_round_no,snapshot::text as snapshot,(select r.conclusion from hr_interview_result r where r.id=hr_application.latest_interview_result_id and r.tenant_id=hr_application.tenant_id and r.application_id=hr_application.application_id) as latest_conclusion"
    fun ready(db:AnylineService<*> = RecruitmentDb.db()):Boolean = RecruitmentDb.query(db,"select to_regclass('hr_interview_interest') is not null as ready").single()["ready"]==true
    fun requireReady(){if(!ready())JobRules.fail("面试意愿功能尚未完成升级，请联系管理员",409)}
    fun requireInterviewer(actor:RecruitmentDb.Actor){
        if(!HrAccess.platformRole(actor,HrAccess.INTERVIEWER))JobRules.fail("仅当前租户具有有效面试官角色的员工可查看",403)
    }
    fun app(id:Long,db:AnylineService<*> = RecruitmentDb.db(),lock:Boolean=false):Map<String,Any?> = RecruitmentDb.row(db,"hr_application",id,appColumns,lock)
    fun cycle(app:Map<String,Any?>,db:AnylineService<*> = RecruitmentDb.db()):Long? {
        if(!InterviewInterestRules.poolState(app["state"],app["archived"]))return null
        return RecruitmentDb.query(db,"select ${cycleSql("a")} as screening_event_id from hr_application a where a.tenant_id=? and a.application_id=? and a.id=?",RecruitmentDb.scope+JobRules.positiveId(app["id"])).single()["screeningEventId"]?.toString()?.toLongOrNull()
    }
    private fun visible(id:Long,actor:RecruitmentDb.Actor):Pair<Map<String,Any?>,Long> {
        requireInterviewer(actor);requireReady()
        val app=app(id)
        return app to (cycle(app)?:JobRules.fail("此投递已不在初筛通过简历范围内，请刷新",403))
    }
    private fun members():Map<String,String> = HrAccess.members(RecruitmentDb.db(),0,HrAccess.INTERVIEWER).associate{it["id"].toString() to it["name"].toString()}
    private fun interests(ids:List<Long>,db:AnylineService<*> = RecruitmentDb.db()):List<Map<String,Any?>> {
        if(ids.isEmpty())return emptyList()
        return RecruitmentDb.query(db,"select i.employee_id,i.application_record_id,i.screening_event_id,i.update_time from hr_interview_interest i join hr_application a on a.id=i.application_record_id and a.tenant_id=i.tenant_id and a.application_id=i.application_id where i.tenant_id=? and i.application_id=? and i.application_record_id in (${ids.joinToString{"?"}}) and i.interested=true and ${poolSql("a")} and i.screening_event_id=${cycleSql("a")} order by i.update_time,i.id",RecruitmentDb.scope+ids)
    }
    fun planPermission(actor:RecruitmentDb.Actor):Boolean = listOf("search","plan","applications","preview","offer").all{HrAccess.hasButton(actor,"appointmentList",it)}
    /** Share current-cycle wishes with the schedule picker without requiring shortcut permissions. */
    fun schedulingSummary(rows:List<Map<String,Any?>>):List<Map<String,Any?>> {
        if(rows.isEmpty())return rows
        val names=if(ready())members()else emptyMap()
        val wishes=if(names.isEmpty())emptyList()else interests(rows.map{JobRules.positiveId(it["id"])}).filter{it["employeeId"].toString() in names}
        val grouped=wishes.groupBy{it["applicationRecordId"].toString()}
        return rows.map{row->
            val people=grouped[row["id"].toString()].orEmpty().map{mapOf("employeeId" to it["employeeId"].toString(),"employeeName" to names[it["employeeId"].toString()])}
            row+mapOf("interestCount" to people.size,"interestPeople" to people)
        }
    }
    private fun facts(ids:List<Long>,db:AnylineService<*> = RecruitmentDb.db()):List<Map<String,Any?>> {
        if(ids.isEmpty())return emptyList()
        return RecruitmentDb.query(db,"select a.id,a.state,a.archived,a.current_round_no,exists(select 1 from hr_schedule_proposal p where p.tenant_id=a.tenant_id and p.application_id=a.application_id and p.application_record_id=a.id and p.state in ('awaiting_interviewer','awaiting_candidate') and p.expires_at>?) or exists(select 1 from hr_appointment p where p.tenant_id=a.tenant_id and p.application_id=a.application_id and p.application_record_id=a.id and (p.state='confirmed' or p.state='proposed' and p.expires_at>?)) as has_active,exists(select 1 from hr_offer o where o.tenant_id=a.tenant_id and o.application_id=a.application_id and o.application_record_id=a.id and o.state in ('draft','sent','accepted')) as has_offer from hr_application a where a.tenant_id=? and a.application_id=? and a.id in (${ids.joinToString{"?"}})",listOf(RecruitmentDb.now(),RecruitmentDb.now())+RecruitmentDb.scope+ids)
    }
    /** One bounded batch for the current SQL page, never a query for every application. */
    fun decorate(rows:List<Map<String,Any?>>,actor:RecruitmentDb.Actor,pool:Boolean=false):List<Map<String,Any?>> {
        if(rows.isEmpty())return rows
        if(!ready())return rows.map{it+mapOf("interestCount" to 0,"canSchedule" to false)}
        val ids=rows.map{JobRules.positiveId(it["id"])}
        val names=members();val wishes=interests(ids).filter{it["employeeId"].toString() in names}
        val facts=if(pool)emptyMap()else facts(ids).associateBy{it["id"].toString()}
        val permission=!pool&&HrAccess.hasButton(actor,"applicationList","arrangeInterview")&&planPermission(actor)
        return rows.map{row->
            val own=wishes.filter{it["applicationRecordId"].toString()==row["id"].toString()}
            val f=facts[row["id"].toString()]
            row+if(pool)mapOf("interested" to own.any{it["employeeId"].toString()==actor.id.toString()},"canExpress" to InterviewInterestRules.canExpress(row))else mapOf(
                "interestCount" to own.size,"interestPeople" to own.map{mapOf("employeeId" to it["employeeId"],"employeeName" to names[it["employeeId"].toString()])},"nextRoundNo" to InterviewFlow.nextRound(row),
                "canSchedule" to (permission&&f!=null&&InterviewInterestRules.canSchedule(f,f["hasActive"]==true,f["hasOffer"]==true)))
        }
    }
    fun change(input:Map<String,Any?>,actor:RecruitmentDb.Actor,interested:Boolean):Any {
        JobRules.rejectUnknown(input,setOf("id","screeningEventId"));requireInterviewer(actor);requireReady()
        return RecruitmentDb.tx{db->
            val app=app(JobRules.positiveId(input["id"]),db,true)
            // Revalidate the role after taking the application lock as well.
            requireInterviewer(actor)
            val cycle=cycle(app,db)?:JobRules.fail("投递已变化，请刷新后重新查看",409)
            if(cycle.toString()!=input["screeningEventId"]?.toString())JobRules.fail("初筛批次已变化，请刷新后重试",409)
            if(interested&&!InterviewInterestRules.canExpress(app))JobRules.fail("当前阶段暂停新增面试意愿，请刷新查看",409)
            val old=RecruitmentDb.query(db,"select id,interested,revision from hr_interview_interest where tenant_id=? and application_id=? and application_record_id=? and screening_event_id=? and employee_id=? for update",RecruitmentDb.scope+listOf(JobRules.positiveId(app["id"]),cycle,actor.id)).singleOrNull()
            if(old==null){if(interested){
                val id=RecruitmentDb.insert(db,"hr_interview_interest",mapOf("applicationRecordId" to JobRules.positiveId(app["id"]),"screeningEventId" to cycle,"employeeId" to actor.id,"interested" to true,"revision" to 1),actor)
                InterviewInterestNotifications.enqueue(db,app,cycle,id,1,actor)
            }} else if(old["interested"]!=interested){
                val id=JobRules.positiveId(old["id"]);val revision=old["revision"].toString().toInt()+1
                RecruitmentDb.update(db,"hr_interview_interest",id,mapOf("interested" to interested,"revision" to revision),actor)
                if(interested)InterviewInterestNotifications.enqueue(db,app,cycle,id,revision,actor)
            }
            if(old?.get("interested")!=interested&&(old!=null||interested))RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "interview_interest","entityId" to JobRules.positiveId(app["id"]),"operation" to if(interested)"express"else"withdraw","reason" to "","metadata" to RecruitmentDb.encode(mapOf("screeningEventId" to cycle.toString()))),actor)
            mapOf("interested" to interested,"screeningEventId" to cycle.toString())
        }
    }
    private fun resume(app:Map<String,Any?>,assets:AssetService):Map<String,Any?> {
        val snapshot=RecruitmentDb.jsonMap(app["snapshot"])
        val version=RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_version",JobRules.positiveId(app["resumeVersionId"]),"id,candidate_id,asset_id")
        if(version["candidateId"].toString()!=app["candidateId"].toString()||snapshot["assetId"].toString()!=version["assetId"].toString())JobRules.fail("简历归属无效",403)
        val asset=RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(version["assetId"]),"id,candidate_id,kind,status,file_name")
        if(asset["candidateId"].toString()!=app["candidateId"].toString()||asset["kind"]!="resume"||asset["status"]!="validated")JobRules.fail("简历原件不可查看",403)
        return snapshot.filterKeys{it in setOf("profile","job","resumeData","resumeText")}+mapOf("assetId" to asset["id"],"fileName" to asset["fileName"],"files" to assets.resumeFiles(JobRules.positiveId(asset["id"])))
    }
    fun detail(input:Map<String,Any?>,actor:RecruitmentDb.Actor,assets:AssetService):Any {
        JobRules.rejectUnknown(input,setOf("id"));val(app,cycle)=visible(JobRules.positiveId(input["id"]),actor)
        val own=interests(listOf(JobRules.positiveId(app["id"]))).any{it["employeeId"].toString()==actor.id.toString()}
        return mapOf("id" to app["id"],"screeningEventId" to cycle.toString(),"interested" to own,"canExpress" to InterviewInterestRules.canExpress(app),"state" to app["state"],"currentRoundNo" to app["currentRoundNo"],"stageLabel" to ResumePoolFields.stageLabel(app),"snapshot" to resume(app,assets))
    }
    fun requireAsset(id:Long,assetId:Long,actor:RecruitmentDb.Actor,assets:AssetService,expectedCycle:Long?=null):Long {
        val(app,cycle)=visible(id,actor)
        if(expectedCycle!=null&&cycle!=expectedCycle)JobRules.fail("简历授权对应的初筛批次已失效",403)
        if(!HrAccess.hasButton(actor,"resumePool","download"))JobRules.fail("无权查看简历原件",403)
        val snapshot=resume(app,assets)
        @Suppress("UNCHECKED_CAST")
        ResumePreviewFiles.select(JobRules.positiveId(snapshot["assetId"]),snapshot["files"] as List<Map<String,Any?>>,assetId)
        val asset=RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",assetId,"id,candidate_id,kind,status")
        if(asset["candidateId"].toString()!=app["candidateId"].toString()||asset["kind"]!="resume"||asset["status"]!="validated")JobRules.fail("无权查看此简历附件",403)
        return cycle
    }
    fun people(input:Map<String,Any?>,actor:RecruitmentDb.Actor,interviewers:InterviewerService,slots:AvailableSlotService):List<Map<String,Any?>> {
        JobRules.rejectUnknown(input,setOf("id"));HrAccess.requireEmployee(actor);requireReady()
        val app=app(JobRules.positiveId(input["id"]));val names=members()
        val wishes=interests(listOf(JobRules.positiveId(app["id"]))).filter{it["employeeId"].toString() in names}
        if(wishes.isEmpty())return emptyList<Map<String,Any?>>()
        val eligible=interviewers.eligibleEmployeeIds();val job=slots.job(app)
        val profiles=RecruitmentDb.query("select p.id,p.employee_id,p.enabled,p.included_rounds::text as included_rounds,p.excluded_rounds::text as excluded_rounds,COALESCE((select string_agg(j.title || '（' || j.job_code || '）','、' order by j.title,j.id) from hr_interviewer_job ij join hr_job j on j.id=ij.job_id and j.tenant_id=ij.tenant_id and j.application_id=ij.application_id where ij.interviewer_id=p.id and ij.tenant_id=p.tenant_id and ij.application_id=p.application_id and ij.enabled=true),'') as job_names from hr_interviewer p where p.tenant_id=? and p.application_id=?",RecruitmentDb.scope).associateBy{it["employeeId"].toString()}
        val matched=slots.matchedIds(RecruitmentDb.db(),job).map{it.toString()}.toSet()
        return wishes.map{wish->
            val employeeId=wish["employeeId"].toString();val profile=profiles[employeeId]
            val reason=when{
                employeeId.toLong() !in eligible->"尚无面试确认权限"
                profile==null->"尚未建立面试官配置，请在面试官管理刷新"
                profile["enabled"]!=true->"面试官已停用"
                !InterviewerRules.allowsRound(profile,InterviewFlow.nextRound(app))->"不参加本轮面试"
                profile["id"].toString() !in matched->"未配置该职位的面试范围"
                else->""
            }
            mapOf("employeeId" to employeeId,"employeeName" to names[employeeId],"interviewerId" to profile?.get("id"),"jobNames" to (profile?.get("jobNames")?:""),"canSelect" to reason.isEmpty(),"unavailableReason" to reason)
        }
    }
    private fun requireSchedulable(app:Map<String,Any?>,actor:RecruitmentDb.Actor){
        if(!planPermission(actor))JobRules.fail("没有完整的面试安排权限",403)
        val f=facts(listOf(JobRules.positiveId(app["id"]))).single()
        if(!InterviewInterestRules.canSchedule(f,f["hasActive"]==true,f["hasOffer"]==true))JobRules.fail("该投递当前不能新建面试安排，请刷新查看已有安排或招聘进度",409)
    }
    fun prepare(input:Map<String,Any?>,actor:RecruitmentDb.Actor,interviewers:InterviewerService,slots:AvailableSlotService):Any {
        JobRules.rejectUnknown(input,setOf("id"));val app=app(JobRules.positiveId(input["id"]));requireSchedulable(app,actor)
        return mapOf("id" to app["id"],"nextRoundNo" to InterviewFlow.nextRound(app),"people" to people(input,actor,interviewers,slots))
    }
    fun entry(input:Map<String,Any?>,actor:RecruitmentDb.Actor,interviewers:InterviewerService,slots:AvailableSlotService):Any {
        JobRules.rejectUnknown(input,setOf("applicationRecordId","interviewerEmployeeId"))
        val app=app(JobRules.positiveId(input["applicationRecordId"]));requireSchedulable(app,actor)
        val snapshot=RecruitmentDb.jsonMap(app["snapshot"])
        val people=if(ready())people(mapOf("id" to app["id"]),actor,interviewers,slots)else emptyList()
        val selected=input["interviewerEmployeeId"]?.let{raw->
            val employeeId=JobRules.positiveId(raw)
            val person=people.singleOrNull{it["employeeId"].toString()==employeeId.toString()}?:JobRules.fail("该面试官的意愿已失效，请重新选择",409)
            if(person["canSelect"]!=true)JobRules.fail(person["unavailableReason"].toString(),409)
            person
        }
        return mapOf("id" to app["id"],"revision" to app["revision"],"candidateName" to RecruitmentDb.jsonMap(snapshot["profile"])["name"],"title" to RecruitmentDb.jsonMap(snapshot["job"])["title"],"nextRoundNo" to InterviewFlow.nextRound(app),"interviewerId" to selected?.get("interviewerId"),"employeeName" to selected?.get("employeeName"),"interestPeople" to people,"ignoreInterests" to (selected==null))
    }
}
