package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.annotation.*
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component

@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="recruitment",datasetIds=["saveReferral","confirmTeamConclusion","meetingPreview","confirmMeetingSend","generateEvaluation","autoMeeting","meetingReconcile","recordDetail","options","detail","runScreen","recommendJobs","selectRecommendedJob","screen","invite","close","retry","download","decide","interviewDetail","review","prepareQuestions","generateQuestions","plan","appointmentDetail","confirm","cancel","reschedule","meeting","complete","availability","evaluationDetail","evaluate","submitEvaluation","savePolicy","publishPolicy","policyDetail","status","taskDetail","retryTask","dashboard","saveNotice","publishNotice","privacyRequests","respondPrivacy","reconcileTask","noShow"])
@Component
class RecruitmentDataset(private val referrals:ApplicationReferralService,private val service:RecruitmentService,private val interviews:InterviewService,private val schedules:SchedulingService,private val privacy:PrivacyService,private val meetings:TencentMeetings,private val dispatch:MeetingDispatch,private val worker:RecruitmentWorker,private val proposals:com.zz.platform.sd.hr.interviewer.ProposalService,private val reports:EvaluationReportService):BeanDataset(){
 private fun p(c:Context,id:String):Map<String,Any?>{RecruitmentAccess.admin(c);return c.getParam("recruitment",id).orEmpty()}
 private fun a(c:Context)=RecruitmentAccess.admin(c)
 private fun id(c:Context,name:String):Long{val input=p(c,name);JobRules.rejectUnknown(input,setOf("id"));return JobRules.positiveId(input["id"])}
 fun saveNotice(c:Context):Any=mapOf("data" to privacy.saveNotice(p(c,"saveNotice"),a(c)))
 fun publishNotice(c:Context):Any=mapOf("data" to privacy.publishNotice(p(c,"publishNotice"),a(c)))
 fun privacyRequests(c:Context):Any{p(c,"privacyRequests");return mapOf("data" to privacy.requests())}
 fun respondPrivacy(c:Context):Any=mapOf("data" to privacy.respond(p(c,"respondPrivacy"),a(c)))
 fun options(c:Context):Any{p(c,"options");return service.options(a(c))}
 fun detail(c:Context):Any=mapOf("data" to service.detail(id(c,"detail"),a(c)))
 fun saveReferral(c:Context):Any=mapOf("data" to referrals.save(p(c,"saveReferral"),a(c)))
 fun runScreen(c:Context):Any=mapOf("data" to service.runScreen(p(c,"runScreen"),a(c)))
 fun recommendJobs(c:Context):Any=mapOf("data" to service.recommendJobs(p(c,"recommendJobs"),a(c)))
 fun selectRecommendedJob(c:Context):Any=mapOf("data" to service.selectRecommendedJob(p(c,"selectRecommendedJob"),a(c)))
 fun screen(c:Context):Any=mapOf("data" to service.screen(p(c,"screen"),a(c)))
 fun invite(c:Context):Any=mapOf("data" to service.invite(p(c,"invite"),a(c)))
 fun close(c:Context):Any=mapOf("data" to service.close(p(c,"close"),a(c)))
 fun retry(c:Context):Any=mapOf("data" to service.retry(p(c,"retry")+mapOf("kind" to if(c.zzUrl.menuId in setOf("interviewList","appointmentList"))"report" else "screen"),a(c)))
 fun download(c:Context):Any=mapOf("data" to service.download(p(c,"download"),a(c)))
 fun decide(c:Context):Any=mapOf("data" to service.decide(p(c,"decide"),a(c)))
 fun interviewDetail(c:Context):Any{val actor=a(c);val record=interviews.detail(id(c,"interviewDetail"),actor);return mapOf("data" to record+("resumeSnapshot" to service.resumeSnapshot(JobRules.positiveId(record["applicationRecordId"]),actor)))}
 fun review(c:Context):Any=mapOf("data" to service.review(p(c,"review"),a(c)))
 fun prepareQuestions(c:Context):Any=mapOf("data" to service.prepareQuestions(p(c,"prepareQuestions"),a(c)))
 fun generateQuestions(c:Context):Any=mapOf("data" to service.generateQuestions(p(c,"generateQuestions"),a(c)))
 fun confirmTeamConclusion(c:Context):Any=mapOf("data" to service.confirmTeamConclusion(p(c,"confirmTeamConclusion"),a(c)))
 fun plan(c:Context):Any=mapOf("data" to schedules.propose(p(c,"plan"),a(c)))
 fun appointmentDetail(c:Context):Any{
  val input=p(c,"appointmentDetail");JobRules.rejectUnknown(input,setOf("id","kind"));val actor=a(c);val id=JobRules.positiveId(input["id"])
  if(input["kind"]=="proposal")return mapOf("data" to proposals.detail(id,actor).let{it+mapOf("recordKind" to "proposal","resumeSnapshot" to service.resumeSnapshot(JobRules.positiveId(it["applicationRecordId"]),actor))})
  if(input["kind"]!=null&&input["kind"]!="appointment")JobRules.fail("面试记录类型无效",400)
  val appointment=schedules.row(id,actor);val appId=JobRules.positiveId(appointment["applicationRecordId"])
  val latestSend=if(MeetingArrangementDispatch.installed(RecruitmentDb.db()))RecruitmentDb.query("select id,appointment_revision,snapshot::text as snapshot from hr_meeting_arrangement_send where tenant_id=? and application_id=? and appointment_id=? order by id desc limit 1",RecruitmentDb.scope+id).singleOrNull()else null
  val meetingTask=meetings.info(id)
  val arrangementSubmitted=latestSend?.get("appointmentRevision")?.toString()==appointment["revision"].toString()||meetingTask?.get("sendState")=="submitted"&&meetingTask["appointmentRevision"].toString()==appointment["revision"].toString()||RecruitmentDb.query("select id from hr_notification_task where tenant_id=? and application_id=? and appointment_id=? and appointment_revision=? and event_type='meeting_ready' limit 1",RecruitmentDb.scope+listOf(id,appointment["revision"])).isNotEmpty()
  val recovering=(meetingTask?.get("autoRecovery") as? Map<*,*>)?.get("active")==true
  if(recovering&&meetings.recoveryDue(JobRules.positiveId(meetingTask?.get("id"))))worker.wakeMeetingRecovery(JobRules.positiveId(meetingTask?.get("id")))
  val meetingSetup=if(!MeetingArrangements.offline(appointment)&&!recovering&&appointment["state"]=="confirmed"&&appointment["mode"]=="human"&&appointment["meetingUrl"].toString() in setOf("null","")&&meetingTask?.get("state") !in setOf("pending","running"))meetings.setup(actor,appointment)else null
  return mapOf("data" to appointment+mapOf("resumeSnapshot" to service.resumeSnapshot(appId,a(c)),"arrangementSubmitted" to arrangementSubmitted,"arrangementLastSendId" to latestSend?.get("id"),"arrangementCopies" to (latestSend?.let{RecruitmentDb.jsonList(RecruitmentDb.encode(RecruitmentDb.jsonMap(it["snapshot"])["copies"])).map{p->p["employeeId"]}}?:emptyList<Any>()),"companyAddresses" to com.zz.platform.sd.hr.settings.CompanyAddresses.available(RecruitmentDb.db()),"recordKind" to "appointment","applicationRevision" to RecruitmentDb.row(RecruitmentDb.db(),"hr_application",appId,"id,revision")["revision"],"calendar" to CalendarSync.info(RecruitmentDb.db(),id),"meetingTask" to meetingTask,"meetingSetup" to meetingSetup,"previousArrangement" to RescheduleCleanup.previous(RecruitmentDb.db(),appointment),"interviewRecords" to InterviewFlow.records(RecruitmentDb.db(),appId).filter{it["id"].toString()==id.toString()},"proposal" to appointment["proposalId"]?.let{proposals.detail(JobRules.positiveId(it),actor)},"interviewers" to com.zz.platform.sd.hr.interviewer.InterviewParticipantService.people(RecruitmentDb.db(),id),"participantInvitations" to com.zz.platform.sd.hr.interviewer.InterviewParticipantService.invitations(RecruitmentDb.db(),id),"evaluationSummary" to InterviewEvaluationSummary.detail(RecruitmentDb.db(),id),"participants" to RecruitmentDb.query("select kind,participant_id,confirmed,confirmed_at from hr_appointment_participant where appointment_id=?",listOf(id))))
 }
 fun confirm(c:Context):Any=mapOf("data" to schedules.confirm(p(c,"confirm"),a(c)))
 fun cancel(c:Context):Any=mapOf("data" to schedules.cancel(p(c,"cancel"),a(c)))
 fun reschedule(c:Context):Any=mapOf("data" to schedules.reschedule(p(c,"reschedule"),a(c)))
 fun autoMeeting(c:Context):Any{val result=meetings.request(p(c,"autoMeeting"),a(c));worker.wakeMeetings();return mapOf("data" to result)}
 fun meetingPreview(c:Context):Any=mapOf("data" to dispatch.preview(p(c,"meetingPreview"),a(c)))
 fun confirmMeetingSend(c:Context):Any=mapOf("data" to dispatch.confirm(p(c,"confirmMeetingSend"),a(c)))
 fun meetingReconcile(c:Context):Any=mapOf("data" to meetings.reconcile(p(c,"meetingReconcile"),a(c)))
 fun recordDetail(c:Context):Any{
  val id=id(c,"recordDetail");val actor=a(c);val appointment=schedules.row(id,actor)
  val records=InterviewFlow.records(RecruitmentDb.db(),JobRules.positiveId(appointment["applicationRecordId"])).filter{it["id"].toString()==id.toString()}
  return mapOf("data" to appointment+mapOf("snapshot" to service.resumeSnapshot(JobRules.positiveId(appointment["applicationRecordId"]),actor),"records" to records,"interviewers" to com.zz.platform.sd.hr.interviewer.InterviewParticipantService.people(RecruitmentDb.db(),id),"evaluationSummary" to InterviewEvaluationSummary.detail(RecruitmentDb.db(),id),"evaluationTranscripts" to if(appointment["mode"]=="human")reports.transcripts(id,actor)else emptyList<Map<String,Any?>>(),"interview" to appointment["interviewId"]?.let{interviews.detail(JobRules.positiveId(it),actor)}))
 }
 fun meeting(c:Context):Any=mapOf("data" to schedules.meeting(p(c,"meeting"),a(c)))
 fun noShow(c:Context):Any=mapOf("data" to schedules.noShow(p(c,"noShow"),a(c)))
 fun complete(c:Context):Any=mapOf("data" to schedules.complete(p(c,"complete"),a(c)))
 fun availability(c:Context):Any=mapOf("data" to schedules.availability(p(c,"availability"),a(c)))
 fun evaluationDetail(c:Context):Any{val row=RecruitmentDb.row(RecruitmentDb.db(),"hr_evaluation",id(c,"evaluationDetail"),"id,appointment_id,application_record_id,employee_id,score,recommendation,content,state,revision,submitted_at,evaluation_details::text as evaluation_details");if(row["state"]!="submitted"&&row["employeeId"].toString()!=a(c).id.toString())JobRules.fail("不能查看他人的评价草稿",403);val app=service.detail(JobRules.positiveId(row["applicationRecordId"]),a(c));val appointment=schedules.row(JobRules.positiveId(row["appointmentId"]),a(c));return mapOf("data" to (row+mapOf("canCopy" to (row["employeeId"].toString()==a(c).id.toString()),"snapshot" to app["snapshot"],"startAt" to appointment["startAt"],"appointmentRevision" to appointment["revision"],"evaluatorName" to a(c).name)))}
 fun generateEvaluation(c:Context):Any=mapOf("data" to reports.execute(p(c,"generateEvaluation"),a(c)))
 fun evaluate(c:Context):Any=mapOf("data" to service.evaluate(p(c,"evaluate"),a(c),false))
 fun submitEvaluation(c:Context):Any=mapOf("data" to service.evaluate(p(c,"submitEvaluation"),a(c),true))
 fun savePolicy(c:Context):Any=mapOf("data" to service.savePolicy(p(c,"savePolicy"),a(c)))
 fun publishPolicy(c:Context):Any=mapOf("data" to service.publishPolicy(p(c,"publishPolicy"),a(c)))
 fun policyDetail(c:Context):Any{val row=RecruitmentDb.row(RecruitmentDb.db(),"hr_recruitment_policy",id(c,"policyDetail"),"id,kind,job_id,status,revision,version_no,snapshot::text as snapshot,development_only");com.zz.platform.sd.hr.security.HrAccess.requireEmployee(a(c));return mapOf("data" to row+("snapshot" to RecruitmentDb.jsonMap(row["snapshot"])))}
 fun status(c:Context):Any{p(c,"status");return mapOf("data" to service.status())}
 fun taskDetail(c:Context):Any{val row=RecruitmentDb.row(RecruitmentDb.db(),"hr_notification_task",id(c,"taskDetail"),"id,event_type,recipient_kind,recipient_id,channel,state,available_at,attempts,error_code,error_message,provider_message_id,accepted_at,delivered_at,read_at,payload::text as payload");return mapOf("data" to row+("payload" to RecruitmentDb.jsonMap(row["payload"])))}
 fun reconcileTask(c:Context):Any=mapOf("data" to service.reconcileTask(p(c,"reconcileTask"),a(c)))
 fun retryTask(c:Context):Any=mapOf("data" to service.taskRetry(p(c,"retryTask"),a(c)))
 fun dashboard(c:Context):Any{p(c,"dashboard");return mapOf("data" to service.dashboard(a(c)))}
}
