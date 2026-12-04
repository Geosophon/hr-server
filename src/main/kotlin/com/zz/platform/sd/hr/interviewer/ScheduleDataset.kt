package com.zz.platform.sd.hr.interviewer

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.noear.solon.annotation.Component

@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="schedule",datasetIds=["participantOptions","transferInterview","addInterviewers","respondParticipantInvitation","withdrawParticipantInvitation","entryContext","generateEvaluation","registerConfirmation","digitalOffer","applications","calendarRetry","calendarReconcile","fallback","adminList","preview","offer","detail","cancel","tasks","staffDetail","confirmSlots","decline","download","complete","evaluate","submitEvaluation"])
@Component
class ScheduleDataset(private val proposals:ProposalService,private val slots:AvailableSlotService,private val applications:ApplicationService,private val assets:AssetService,private val schedules:SchedulingService,private val recruitment:RecruitmentService,private val calendar:CalendarWorker,private val reports:EvaluationReportService,private val interviewers:InterviewerService,private val participants:InterviewParticipantService):BeanDataset(){
    private fun input(context:Context,id:String)=context.getParam("schedule",id).orEmpty()
    fun participantOptions(context:Context):Any=mapOf("data" to participants.options(input(context,"participantOptions"),InterviewerAccess.actor(context,false)))
    fun transferInterview(context:Context):Any=mapOf("data" to participants.invite(input(context,"transferInterview"),InterviewerAccess.actor(context,false),true))
    fun addInterviewers(context:Context):Any=mapOf("data" to participants.invite(input(context,"addInterviewers"),InterviewerAccess.actor(context,false),false))
    fun respondParticipantInvitation(context:Context):Any=mapOf("data" to participants.respond(input(context,"respondParticipantInvitation"),InterviewerAccess.actor(context,false)))
    fun withdrawParticipantInvitation(context:Context):Any=mapOf("data" to participants.respond(input(context,"withdrawParticipantInvitation"),InterviewerAccess.actor(context,false),true))
    fun registerConfirmation(context:Context):Any=mapOf("data" to proposals.registerConfirmation(input(context,"registerConfirmation"),RecruitmentAccess.admin(context)))
    fun calendarRetry(context:Context):Any=mapOf("data" to calendar.retry(input(context,"calendarRetry"),RecruitmentAccess.admin(context)))
    fun calendarReconcile(context:Context):Any=mapOf("data" to calendar.reconcile(input(context,"calendarReconcile"),RecruitmentAccess.admin(context)))
    fun fallback(context:Context):Any=mapOf("data" to proposals.fallback(input(context,"fallback"),RecruitmentAccess.admin(context)))
    fun adminList(context:Context):Any{RecruitmentAccess.admin(context);JobRules.rejectUnknown(input(context,"adminList"),emptySet());return mapOf("data" to proposals.adminList(RecruitmentAccess.admin(context)))}
    fun entryContext(context:Context):Any=mapOf("data" to InterviewInterests.entry(input(context,"entryContext"),RecruitmentAccess.admin(context),interviewers,slots))
    fun preview(context:Context):Any=mapOf("data" to slots.preview(input(context,"preview"),RecruitmentAccess.admin(context),applications))
    fun digitalOffer(context:Context):Any=mapOf("data" to proposals.digitalOffer(input(context,"digitalOffer"),RecruitmentAccess.admin(context)))
    fun applications(context:Context):Any=mapOf("data" to recruitment.selectApplications(input(context,"applications"),RecruitmentAccess.admin(context)))
    fun offer(context:Context):Any=mapOf("data" to proposals.offer(input(context,"offer"),RecruitmentAccess.admin(context)))
    fun detail(context:Context):Any{val actor=RecruitmentAccess.admin(context);val p=input(context,"detail");JobRules.rejectUnknown(p,setOf("id"));return mapOf("data" to proposals.detail(JobRules.positiveId(p["id"]),actor))}
    fun cancel(context:Context):Any=mapOf("data" to proposals.cancel(input(context,"cancel"),RecruitmentAccess.admin(context)))
    fun tasks(context:Context):Any=mapOf("data" to proposals.tasks(InterviewerAccess.actor(context,false),input(context,"tasks")))
    fun generateEvaluation(context:Context):Any {val actor=InterviewerAccess.actor(context,false);val p=input(context,"generateEvaluation");proposals.staffDetail(mapOf("kind" to "appointment","id" to p["appointmentId"]),actor);return mapOf("data" to reports.execute(p,actor))}
    fun staffDetail(context:Context):Any=mapOf("data" to proposals.staffDetail(input(context,"staffDetail"),InterviewerAccess.actor(context,false)))
    fun confirmSlots(context:Context):Any=mapOf("data" to proposals.confirmStaff(input(context,"confirmSlots"),InterviewerAccess.actor(context,false)))
    fun decline(context:Context):Any{val p=input(context,"decline");val actor=InterviewerAccess.actor(context,false);return mapOf("data" to if(p.containsKey("response"))proposals.respond(p,actor)else proposals.cancel(p,actor,true))}
    fun download(context:Context):Any=mapOf("data" to proposals.staffDownload(input(context,"download"),InterviewerAccess.actor(context,false),assets))
    fun complete(context:Context):Any{val p=input(context,"complete");val actor=InterviewerAccess.actor(context,false);proposals.staffDetail(mapOf("kind" to "appointment","id" to p["id"]),actor);return mapOf("data" to schedules.complete(p,actor))}
    private fun evaluation(context:Context,id:String,submit:Boolean):Any{
        val actor=InterviewerAccess.actor(context,false);val p=input(context,id);val evaluation=RecruitmentDb.row(RecruitmentDb.db(),"hr_evaluation",JobRules.positiveId(p["id"]),"id,appointment_id,employee_id")
        if(evaluation["employeeId"].toString()!=actor.id.toString())JobRules.fail("不是本次面试的评价人",403)
        proposals.staffDetail(mapOf("kind" to "appointment","id" to evaluation["appointmentId"]),actor)
        return mapOf("data" to recruitment.evaluate(p,actor,submit))
    }
    fun evaluate(context:Context):Any {val p=input(context,"evaluate");return if(p.containsKey("appointmentId"))mapOf("data" to recruitment.saveEvaluation(p,InterviewerAccess.actor(context,false)))else evaluation(context,"evaluate",false)}
    fun submitEvaluation(context:Context):Any {val p=input(context,"submitEvaluation");return if(p.containsKey("appointmentId"))mapOf("data" to recruitment.completeEvaluation(p,InterviewerAccess.actor(context,false)))else evaluation(context,"submitEvaluation",true)}
}
