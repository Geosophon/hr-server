package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService

/** A copy grants access to exactly one submitted evaluation and its application resume. */
object EvaluationCopies {
    const val MENU = "evaluationCopyView"
    const val EVENT = "interview_evaluation_copied"
    private fun enabled()=org.noear.solon.Solon.cfg().getBool("hr.evaluation-copy.enabled",true)
    private fun requireEnabled(){if(!enabled())JobRules.fail("评价抄送暂时维护中",503)}

    fun ids(value:Any?):List<Long> {
        if(value==null)return emptyList()
        val values=value as? List<*>?:JobRules.fail("抄送人须为员工 ID 数组",400)
        if(values.size>50)JobRules.fail("每次最多选择50位抄送人",400)
        return values.map{JobRules.positiveId(it,"抄送人")}.distinct()
    }
    private fun receiver(actor:RecruitmentDb.Actor):Boolean = HrAccess.member(actor)

    /** Copy recipients need active tenant/application membership, regardless of role grants. */
    fun recipients(actor:RecruitmentDb.Actor):List<Map<String,Any?>> {
        if(!receiver(actor))JobRules.fail("当前员工不属于本租户 HR 应用或已停用",403)
        if(!enabled())return emptyList()
        return RecruitmentDb.query(getSysDb(),"select distinct u.id,u.name,u.code from zz_user u join zz_tenant_application_user m on m.user_id=u.id where u.status=1 and m.tenant_id=? and m.application_id=? order by u.name,u.id",RecruitmentDb.scope)
            .map{mapOf("value" to it["id"],"label" to "${it["name"]}（${it["code"]}）")}
    }
    private fun names(people:List<Long>):Map<Long,String> {
        if(people.isEmpty())return emptyMap()
        val employees=RecruitmentDb.query(getSysDb(),"select distinct u.id,u.name from zz_user u join zz_tenant_application_user m on m.user_id=u.id where u.status=1 and m.tenant_id=? and m.application_id=? and u.id in (${people.joinToString{"?"}})",RecruitmentDb.scope+people).associate{JobRules.positiveId(it["id"]) to it["name"].toString()}
        for(id in people)if(id !in employees)JobRules.fail("抄送人不属于当前租户 HR 应用或已停用，请刷新选择",400)
        return employees
    }
    fun available(app:Map<String,Any?>,candidateStatus:Any?) {
        if(app["archived"]==true||app["state"]=="withdrawn"||candidateStatus !in setOf("active","offline"))JobRules.fail("投递或候选人资料已不可查看",403)
    }
    private fun application(db:AnylineService<*>,id:Long):Map<String,Any?> {
        val app=RecruitmentDb.row(db,"hr_application",id,"id,candidate_id,resume_version_id,state,archived,snapshot::text as snapshot")
        val candidate=RecruitmentDb.row(db,"hr_candidate",JobRules.positiveId(app["candidateId"]),"id,status")
        available(app,candidate["status"])
        return app
    }
    private fun evaluation(db:AnylineService<*>,id:Long,actor:RecruitmentDb.Actor,lock:Boolean=false):Map<String,Any?> {
        requireEnabled()
        HrAccess.requireEmployee(actor)
        val row=RecruitmentDb.row(db,"hr_evaluation",id,"id,application_record_id,appointment_id,employee_id,state",lock)
        if(row["employeeId"].toString()!=actor.id.toString())JobRules.fail("仅原评价人可查看或追加抄送",403)
        if(row["state"]!="submitted")JobRules.fail("请先正式提交面试评价",409)
        application(db,JobRules.positiveId(row["applicationRecordId"]))
        return row
    }
    /** Caller holds the evaluation lock; unique constraints also protect duplicate requests. */
    fun enqueue(db:AnylineService<*>,evaluationId:Long,people:List<Long>,actor:RecruitmentDb.Actor) {
        if(people.isEmpty())return
        val employees=names(people)
        val row=evaluation(db,evaluationId,actor,true)
        for(person in people){
            if(RecruitmentDb.query(db,"select id from hr_evaluation_copy where tenant_id=? and application_id=? and evaluation_id=? and recipient_id=?",RecruitmentDb.scope+listOf(evaluationId,person)).isNotEmpty())continue
            val copy=RecruitmentDb.insert(db,"hr_evaluation_copy",mapOf("evaluationId" to evaluationId,"applicationRecordId" to JobRules.positiveId(row["applicationRecordId"]),"recipientId" to person,"recipientName" to employees.getValue(person)),actor)
            RecruitmentDb.insert(db,"hr_notification_task",mapOf("applicationRecordId" to JobRules.positiveId(row["applicationRecordId"]),"eventType" to EVENT,"recipientKind" to "employee","recipientId" to person,"channel" to "wecom","state" to "pending","dedupeKey" to "$EVENT:$evaluationId:$person:wecom","availableAt" to RecruitmentDb.now(),"payload" to RecruitmentDb.encode(mapOf("title" to "面试评价抄送","text" to "您收到一份面试评价抄送，请登录查看简历及本次面试评价。","copyId" to copy.toString()))),actor)
        }
    }
    fun sent(input:Map<String,Any?>,actor:RecruitmentDb.Actor):List<Map<String,Any?>> {
        JobRules.rejectUnknown(input,setOf("evaluationId"))
        val id=JobRules.positiveId(input["evaluationId"]);evaluation(RecruitmentDb.db(),id,actor)
        // Anyline treats colon-prefixed SQL literals as named parameters; build the separator without a literal colon.
        return RecruitmentDb.query("select c.id,c.recipient_id,c.recipient_name,c.found_time,c.read_at,n.state as notification_state,n.error_message from hr_evaluation_copy c left join hr_notification_task n on n.tenant_id=c.tenant_id and n.application_id=c.application_id and n.dedupe_key=concat(?,cast(c.recipient_id as text),chr(58),'wecom') where c.tenant_id=? and c.application_id=? and c.evaluation_id=? order by c.found_time,c.id",listOf("$EVENT:$id:")+RecruitmentDb.scope+id)
    }
    fun append(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Any {
        JobRules.rejectUnknown(input,setOf("evaluationId","ccEmployeeIds"))
        val id=JobRules.positiveId(input["evaluationId"]);val people=ids(input["ccEmployeeIds"])
        RecruitmentDb.tx{db->evaluation(db,id,actor,true);enqueue(db,id,people,actor)}
        return sent(mapOf("evaluationId" to id),actor)
    }
    private fun owned(id:Long,actor:RecruitmentDb.Actor):Pair<Map<String,Any?>,Map<String,Any?>> {
        requireEnabled()
        if(!receiver(actor))JobRules.fail("当前员工不属于本租户 HR 应用或已停用",403)
        val db=RecruitmentDb.db()
        val copy=RecruitmentDb.query(db,"select id,evaluation_id,application_record_id from hr_evaluation_copy where tenant_id=? and application_id=? and id=? and recipient_id=?",RecruitmentDb.scope+listOf(id,actor.id)).singleOrNull()?:JobRules.fail("此面试评价未抄送给您",403)
        return copy to application(db,JobRules.positiveId(copy["applicationRecordId"]))
    }
    private fun resume(app:Map<String,Any?>,assets:AssetService):Map<String,Any?> {
        val snapshot=RecruitmentDb.jsonMap(app["snapshot"])
        val version=RecruitmentDb.row(RecruitmentDb.db(),"hr_resume_version",JobRules.positiveId(app["resumeVersionId"]),"id,candidate_id,asset_id")
        if(version["candidateId"].toString()!=app["candidateId"].toString()||snapshot["assetId"].toString()!=version["assetId"].toString())JobRules.fail("简历归属无效",403)
        val asset=RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",JobRules.positiveId(version["assetId"]),"id,candidate_id,kind,status,file_name")
        if(asset["candidateId"].toString()!=app["candidateId"].toString()||asset["kind"]!="resume"||asset["status"]!="validated")JobRules.fail("简历原件已不可查看",403)
        return snapshot.filterKeys{it in setOf("profile","job","resumeData","resumeText")}+mapOf("assetId" to asset["id"],"fileName" to asset["fileName"],"files" to assets.resumeFiles(JobRules.positiveId(asset["id"])))
    }
    private fun submitted(copy:Map<String,Any?>,app:Map<String,Any?>):Map<String,Any?> {
        return RecruitmentDb.query("select e.id,e.score,e.recommendation,e.content,e.evaluation_details::text as evaluation_details,e.submitted_at,e.founder_name as evaluator_name,e.state,a.round_no,a.start_at,a.end_at from hr_evaluation e join hr_appointment a on a.id=e.appointment_id and a.tenant_id=e.tenant_id and a.application_id=e.application_id and a.application_record_id=e.application_record_id where e.tenant_id=? and e.application_id=? and e.id=? and e.application_record_id=? and e.state='submitted' and a.state='completed'",RecruitmentDb.scope+listOf(JobRules.positiveId(copy["evaluationId"]),JobRules.positiveId(app["id"]))).singleOrNull()?:JobRules.fail("正式面试评价已不可查看",403)
    }
    fun detail(input:Map<String,Any?>,actor:RecruitmentDb.Actor,assets:AssetService):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id"))
        val id=JobRules.positiveId(input["id"]);val(copy,app)=owned(id,actor)
        val row=submitted(copy,app)
        val snapshot=resume(app,assets)
        RecruitmentDb.updateWhere(RecruitmentDb.db(),"hr_evaluation_copy",mapOf("readAt" to RecruitmentDb.now()),"id=? and recipient_id=? and read_at is null",listOf(id,actor.id),actor)
        return mapOf("id" to id.toString(),"snapshot" to snapshot,"evaluation" to (row+mapOf("evaluationDetails" to RecruitmentDb.jsonMap(row["evaluationDetails"]))),"roundNo" to row["roundNo"],"startAt" to row["startAt"],"endAt" to row["endAt"])
    }
    fun requireAsset(id:Long,assetId:Long,actor:RecruitmentDb.Actor,assets:AssetService) {
        val(copy,app)=owned(id,actor)
        submitted(copy,app)
        val snapshot=resume(app,assets)
        @Suppress("UNCHECKED_CAST")
        ResumePreviewFiles.select(JobRules.positiveId(snapshot["assetId"]),snapshot["files"] as List<Map<String,Any?>>,assetId)
        val asset=RecruitmentDb.row(RecruitmentDb.db(),"hr_asset",assetId,"id,candidate_id,kind,status")
        if(asset["candidateId"].toString()!=app["candidateId"].toString()||asset["kind"]!="resume"||asset["status"]!="validated")JobRules.fail("无权查看此简历附件",403)
    }
    fun download(input:Map<String,Any?>,actor:RecruitmentDb.Actor,assets:AssetService):Any {
        JobRules.rejectUnknown(input,setOf("id","assetId"))
        return assets.downloadTicket(JobRules.positiveId(input["assetId"]),actor,evaluationCopyId=JobRules.positiveId(input["id"]))
    }
    fun validate(task:Map<String,Any?>,assets:AssetService):NotificationDelivery.Result? {
        if(!enabled())return NotificationDelivery.Result("blocked","COPY_PAUSED","评价抄送暂时维护中，恢复后核查通知任务")
        if(task["channel"]!="wecom"||task["recipientKind"]!="employee")return NotificationDelivery.Result("blocked","COPY_RECIPIENT_INVALID","抄送接收人或通知渠道无效")
        return try {
            val actor=RecruitmentDb.Actor(JobRules.positiveId(task["recipientId"]),"","employee")
            val id=JobRules.positiveId(RecruitmentDb.jsonMap(task["payload"])["copyId"])
            val(copy,app)=owned(id,actor)
            if(task["applicationRecordId"].toString()!=app["id"].toString())JobRules.fail("抄送投递归属无效",403)
            submitted(copy,app)
            resume(app,assets)
            null
        }catch(e:com.zz.platform.sd.core.exception.ZZException){if(e.code !in setOf(400,403,404,409))throw e;NotificationDelivery.Result("blocked","COPY_UNAVAILABLE","接收权限、评价或简历已不可用，请核查")}
    }
}
