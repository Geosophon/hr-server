package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService

/** Milestone receipts belong to the application, independently of actionable invitations/reminders. */
object InterviewNotifications {
    const val STAFF_CONFIRMED="interview_staff_confirmed"
    const val BOOKED="interview_booked"
    const val FEEDBACK="interview_staff_feedback"
    const val EVALUATED="interview_evaluation_submitted"
    val events=setOf(STAFF_CONFIRMED,BOOKED,FEEDBACK,EVALUATED)

    fun content(event:Any?):Pair<String,String> = when(event) {
        STAFF_CONFIRMED->"面试官已确认时间" to "面试官已确认具体备选时间，请查看排期及应聘者确认进度。"
        BOOKED->"面试安排已确认" to "双方已确认具体面试时间，请查看正式安排并准备会议信息。"
        FEEDBACK->"面试安排有反馈" to "面试官已反馈无法参加或推荐其他面试官，请查看并处理本次安排。"
        EVALUATED->"面试评价已提交" to "面试官已提交正式评价，请查看评价并跟进招聘流程。"
        else->JobRules.fail("面试通知类型无效",400)
    }
    private fun authorized(db:AnylineService<*>,app:Map<String,Any?>,id:Long):Boolean {
        val actor=RecruitmentDb.Actor(id,"","employee")
        return HrAccess.root(actor)||HrAccess.grants(actor,setOf(HrAccess.RECRUITER),db).any{it["jobId"].toString() in setOf("0",app["jobId"].toString())}
    }
    private fun organizer(db:AnylineService<*>,proposal:Long?):Long? = proposal?.let {
        RecruitmentDb.row(db,"hr_schedule_proposal",it,"id,founder")["founder"]?.toString()?.toLongOrNull()?.takeIf{id->id>0}
    }
    private fun enqueue(db:AnylineService<*>,app:Map<String,Any?>,event:String,source:Long,proposal:Long?,actor:RecruitmentDb.Actor,ownerId:Long?=organizer(db,proposal)) {
        val recruiters=HrAccess.members(db,JobRules.positiveId(app["jobId"]),HrAccess.RECRUITER).map{JobRules.positiveId(it["id"])}
        val owner=ownerId?.takeIf{authorized(db,app,it)}
        val recipients=if(event==EVALUATED||owner==null)recruiters+listOfNotNull(owner)else listOf(owner)
        val (title,text)=content(event)
        for(person in recipients.distinct())RecruitmentDb.insert(db,"hr_notification_task",mapOf(
            "applicationRecordId" to JobRules.positiveId(app["id"]),"eventType" to event,
            "recipientKind" to "employee","recipientId" to person,"channel" to "wecom","state" to "pending",
            "dedupeKey" to "$event:$source:$person:wecom","availableAt" to RecruitmentDb.now(),
            "payload" to RecruitmentDb.encode(mapOf("title" to title,"text" to text,"sourceId" to source.toString()))),actor)
    }
    fun proposal(db:AnylineService<*>,app:Map<String,Any?>,id:Long,event:String,actor:RecruitmentDb.Actor) {
        require(event in setOf(STAFF_CONFIRMED,BOOKED,FEEDBACK))
        enqueue(db,app,event,id,id,actor)
    }
    fun evaluated(db:AnylineService<*>,app:Map<String,Any?>,appointment:Map<String,Any?>,evaluation:Long,actor:RecruitmentDb.Actor) {
        val proposal=appointment["proposalId"]?.let{JobRules.positiveId(it)}
        val owner=if(proposal!=null)organizer(db,proposal)else RecruitmentDb.row(db,"hr_appointment",JobRules.positiveId(appointment["id"]),"id,founder")["founder"]?.toString()?.toLongOrNull()
        enqueue(db,app,EVALUATED,evaluation,proposal,actor,owner)
    }
    /** Evaluation rejection closes the application in the same transaction; its HR receipt must still send. */
    fun validate(db:AnylineService<*>,task:Map<String,Any?>):NotificationDelivery.Result? {
        val event=task["eventType"]
        val app=RecruitmentDb.row(db,"hr_application",JobRules.positiveId(task["applicationRecordId"]),"id,job_id,state,archived")
        if(app["archived"]==true||app["state"]=="withdrawn"||app["state"]=="closed"&&event!=EVALUATED)
            return NotificationDelivery.Result("cancelled","APPLICATION_ENDED","投递已结束或归档")
        if(task["channel"]!="wecom"||task["recipientKind"]!="employee"||!authorized(db,app,JobRules.positiveId(task["recipientId"])))
            return NotificationDelivery.Result("blocked","INTERVIEW_RECIPIENT_UNAUTHORIZED","接收人当前缺少菜单按钮权限")
        val source=JobRules.positiveId(RecruitmentDb.jsonMap(task["payload"])["sourceId"])
        val matches=if(event==EVALUATED) {
            RecruitmentDb.query(db,"select e.id from hr_evaluation e join hr_appointment a on a.id=e.appointment_id and a.tenant_id=e.tenant_id and a.application_id=e.application_id where e.tenant_id=? and e.application_id=? and e.id=? and e.application_record_id=? and e.state='submitted' and a.state='completed'",RecruitmentDb.scope+listOf(source,JobRules.positiveId(app["id"]))).isNotEmpty()
        }else {
            val proposal=RecruitmentDb.row(db,"hr_schedule_proposal",source,"id,application_record_id,state,staff_confirmed_at,confirmation_details::text as confirmation_details")
            val booked=proposal["state"]=="booked"&&RecruitmentDb.query(db,"select id from hr_appointment where tenant_id=? and application_id=? and proposal_id=? and state in ('confirmed','completed')",RecruitmentDb.scope+source).isNotEmpty()
            proposal["applicationRecordId"].toString()==app["id"].toString()&&when(event) {
                STAFF_CONFIRMED->proposal["staffConfirmedAt"]!=null&&(proposal["state"]=="awaiting_candidate"||booked)
                BOOKED->booked
                FEEDBACK->proposal["state"]=="declined"&&RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(proposal["confirmationDetails"])["staffResponse"])["type"] in setOf("reject","recommend")
                else->false
            }
        }
        return if(matches)null else NotificationDelivery.Result("cancelled","STALE_INTERVIEW_NOTIFICATION","面试记录已取消、替换或变化")
    }
}
