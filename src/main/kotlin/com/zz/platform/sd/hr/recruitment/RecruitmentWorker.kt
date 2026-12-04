package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import org.noear.solon.core.event.AppLoadEndEvent
import org.noear.solon.core.event.EventListener
import org.noear.solon.annotation.Destroy
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.zz.platform.sd.hr.ai.InternalAgents

// Anyline registers its default service in AppLoadEndEvent at index 0.
@Component(index = 1000)
class RecruitmentWorker(private val evolution:com.zz.platform.sd.hr.ai.ScreeningEvolutionService,private val digests:com.zz.platform.sd.hr.digest.AiDigestService,private val copyAssets:AssetService,private val rtc:RtcMeetingWorker,private val bridge:AgentBridge,private val jiusi:JiusiWorkflowClient,private val delivery:NotificationDelivery,private val agents:InternalAgents,private val parsing:ResumeParsingService,private val calendar:CalendarWorker,private val copyCalendar:MeetingCopyCalendar,private val applications:ApplicationService,private val meetings:TencentMeetings,private val meetingDispatch:MeetingDispatch,private val offers:com.zz.platform.sd.hr.offer.OfferService,private val jobSelection:JobRecommendationSelection,private val participants:com.zz.platform.sd.hr.interviewer.InterviewParticipantService): EventListener<AppLoadEndEvent> {
    private val executor=Executors.newSingleThreadScheduledExecutor{r->Thread(r,"hr-recruitment-worker").apply{isDaemon=true}}
    private val aiWorkers=java.util.concurrent.ThreadPoolExecutor(8,8,0,TimeUnit.SECONDS,java.util.concurrent.SynchronousQueue(),{r->Thread(r,"hr-ai-orchestration").apply{isDaemon=true}},java.util.concurrent.ThreadPoolExecutor.AbortPolicy())
    private val aiSlots=java.util.concurrent.Semaphore(8)
    internal fun dispatchAi(onlyId:Long?=null){
        val synchronous=Solon.cfg().get("solon.env")=="test"&&!Solon.cfg().getBool("hr.worker.enabled",false)
        if(synchronous){for(task in claim("hr_ai_execution",onlyId))ai(task);return}
        while(aiSlots.tryAcquire()){
            val task=try{claim("hr_ai_execution",onlyId).firstOrNull()}catch(e:Exception){aiSlots.release();throw e}
            if(task==null){aiSlots.release();break}
            try{aiWorkers.execute{try{CandidateHolder.clear();PlatformHolder.clear();ai(task)}catch(e:Exception){FailureLog.error("recruitment.ai.worker.failed",e,"taskId" to task["id"])}finally{CandidateHolder.clear();PlatformHolder.clear();aiSlots.release()}}}
            catch(e:java.util.concurrent.RejectedExecutionException){aiSlots.release();FailureLog.warn("recruitment.ai.submit.failed",e,"taskId" to task["id"]);break}
            if(onlyId!=null)break
        }
    }
    override fun onEvent(event:AppLoadEndEvent){
        if(!Solon.cfg().getBool("hr.worker.enabled",false))return
        val interval=Solon.cfg().get("hr.worker.interval-seconds","30").toLongOrNull()
        require(interval!=null&&interval>0){"hr.worker.interval-seconds must be a positive integer"}
        executor.scheduleWithFixedDelay({try{runOnce()}catch(e:Exception){FailureLog.warn("recruitment.poll.failed",e)}},30,interval,TimeUnit.SECONDS)
    }
    @Destroy fun destroy(){executor.shutdownNow();aiWorkers.shutdownNow()}
    fun runOnce(){if(!Solon.cfg().getBool("hr.recruitment.enabled",false))return;try{CandidateHolder.clear();PlatformHolder.clear();
        // The local RTC launcher can run only its requested media jobs; normal startup is unchanged.
        if(Solon.cfg().getBool("hr.worker.rtc-only",false)){if(Solon.cfg().getBool("hr.livekit.enabled",false))rtc.runOnce();return}
        evolution.runOnce();participants.expireDue();expireAppointments();if(Solon.cfg().getBool("hr.offer.enabled",true))offers.expireDue();meetings.runOnce();if(Solon.cfg().getBool("hr.livekit.enabled",false))rtc.runOnce();calendar.runOnce();copyCalendar.runOnce();parsing.runOnce();dispatchAi();for(task in claim("hr_notification_task"))notice(task)}finally{CandidateHolder.clear();PlatformHolder.clear()}}
    /** Business clicks and verified provider completion wake only their persisted task. */
    fun wakeAi(id:Long){
        if(Solon.cfg().get("solon.env")=="test"&&!Solon.cfg().getBool("hr.worker.enabled",false))return
        executor.execute{try{CandidateHolder.clear();PlatformHolder.clear();dispatchAi(id)}catch(e:Exception){FailureLog.warn("recruitment.ai.wake.failed",e,"taskId" to id)}finally{CandidateHolder.clear();PlatformHolder.clear()}}
    }
    fun wakeMeetings(){executor.execute{try{CandidateHolder.clear();PlatformHolder.clear();meetings.runOnce()}catch(e:Exception){FailureLog.warn("meeting.wake.failed",e)}finally{CandidateHolder.clear();PlatformHolder.clear()}}}
    private val meetingRecoveries=java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    /** Detail refresh may wake only a saved receipt; the database lease also excludes other JVMs. */
    fun wakeMeetingRecovery(id:Long){
        if(!meetingRecoveries.add(id))return
        try{executor.execute{try{CandidateHolder.clear();PlatformHolder.clear();meetings.runOnce(id)}catch(e:Exception){FailureLog.warn("meeting.recovery.wake.failed",e,"taskId" to id)}finally{CandidateHolder.clear();PlatformHolder.clear();meetingRecoveries.remove(id)}}}
        catch(e:java.util.concurrent.RejectedExecutionException){meetingRecoveries.remove(id);FailureLog.warn("meeting.recovery.submit.failed",e,"taskId" to id)}
    }
    private fun claim(table:String,onlyId:Long?=null):List<Map<String,Any?>> =RecruitmentDb.tx{db->
        // Exclude before LIMIT and locking: leave shared WeCom tasks for the server instance.
        val channelFilter=(if(table=="hr_notification_task"&&!WecomEnvironment.enabled())" and channel<>'wecom'"else"")+(if(table=="hr_notification_task"&&!com.zz.platform.sd.hr.digest.AiDigestService.enabled())" and event_type<>'ai_digest_published'"else"")
        val selected=RecruitmentDb.query(db,"select id from $table where tenant_id=? and application_id=? and ((state in ('pending','retry_wait') and available_at<=?) or state='running' and lease_until<=?) "+channelFilter+(if(onlyId!=null)" and id=?"else"")+" order by available_at,id limit ${if(table=="hr_ai_execution")1 else 10}",RecruitmentDb.scope+listOf(RecruitmentDb.now(),RecruitmentDb.now())+(onlyId?.let{listOf(it)}?:emptyList()))
        selected.mapNotNull{item->val id=JobRules.positiveId(item["id"]);
            val acquired=RecruitmentDb.query(db,"select id,state,available_at,lease_until${if(table=="hr_notification_task")",channel" else ""} from $table where tenant_id=? and application_id=? and id=?$channelFilter for update skip locked",RecruitmentDb.scope+id).firstOrNull()?:return@mapNotNull null
            val eligible=(acquired["state"] in setOf("pending","retry_wait") && RecruitmentDb.instant(acquired["availableAt"])<=RecruitmentDb.now()) || (acquired["state"]=="running" && acquired["leaseUntil"]!=null && RecruitmentDb.instant(acquired["leaseUntil"])<=RecruitmentDb.now())
            if(!eligible)return@mapNotNull null
            if(table=="hr_ai_execution"&&acquired["state"]=="running"){
                val durable=RecruitmentDb.query(db,"select s.id from hr_agent_step_execution s join hr_agent_task t on t.call_id=s.id and t.tenant_id=s.tenant_id and t.application_id=s.application_id join hr_ai_execution e on e.id=s.parent_execution_id where s.tenant_id=? and s.application_id=? and e.id=? and s.attempt=e.attempts limit 1",RecruitmentDb.scope+id).isNotEmpty()
                if(durable){val row=RecruitmentDb.row(db,table,id,"id,application_record_id,interview_id,kind,state,source_revision,payload::text as payload,attempts");RecruitmentDb.update(db,table,id,mapOf("leaseUntil" to RecruitmentDb.now().plusMinutes(10)),RecruitmentDb.system);return@mapNotNull row+("attempts" to row["attempts"].toString().toInt()-1)}
            }
            if(acquired["state"]=="running" && (table=="hr_ai_execution" || acquired["channel"] in setOf("sms","wecom","wechat"))){
                RecruitmentDb.update(db,table,id,mapOf("state" to "unknown","leaseUntil" to null,"errorCode" to "SEND_RESULT_UNKNOWN","errorMessage" to "外部执行租约到期，结果未确认，须先核对平台记录"),RecruitmentDb.system)
                if(table=="hr_ai_execution")RecruitmentDb.updateWhere(db,"hr_agent_step_execution",mapOf("state" to "unknown","errorCode" to "PARENT_LEASE_EXPIRED"),"parent_execution_id=? and state='running'",listOf(id),RecruitmentDb.system)
                return@mapNotNull null
            }
val cols=if(table=="hr_ai_execution")"id,application_record_id,interview_id,kind,state,source_revision,payload::text as payload,attempts" else "id,application_record_id,appointment_id,appointment_revision,proposal_id,proposal_revision,offer_id,offer_version_id,event_type,recipient_kind,recipient_id,channel,state,payload::text as payload,attempts"
            val row=RecruitmentDb.row(db,table,id,cols);RecruitmentDb.update(db,table,id,mapOf("state" to "running","leaseUntil" to RecruitmentDb.now().plusMinutes(if(table=="hr_ai_execution")10L else 3L),"attempts" to row["attempts"].toString().toInt()+1),RecruitmentDb.system);row}
    }
    private fun expireAppointments(){RecruitmentDb.tx{db->val due=RecruitmentDb.query(db,"select id,revision from hr_appointment where tenant_id=? and application_id=? and state='proposed' and expires_at<=? limit 100",RecruitmentDb.scope+RecruitmentDb.now())
        due.forEach{row->val id=JobRules.positiveId(row["id"]);
            val locked=RecruitmentDb.query(db,"select id,state,expires_at from hr_appointment where id=? for update skip locked",listOf(id)).firstOrNull()?:return@forEach
            if(locked["state"]!="proposed" || RecruitmentDb.instant(locked["expiresAt"])>RecruitmentDb.now())return@forEach
RecruitmentDb.update(db,"hr_appointment",id,mapOf("state" to "expired","revision" to row["revision"].toString().toInt()+1),RecruitmentDb.system);RecruitmentDb.execute(db,"update hr_notification_task set state='cancelled',updater=0,updater_name=?,update_time=?,actor_type='system' where appointment_id=? and state in ('pending','blocked','running','retry_wait')",listOf("招聘后台任务",RecruitmentDb.now(),id))}}
    }
    private fun finish(table:String,id:Long,state:String,code:String?=null,message:String?=null){RecruitmentDb.tx{db->val row=RecruitmentDb.row(db,table,id,"id,state",true);if(row["state"]=="running")RecruitmentDb.update(db,table,id,mapOf("state" to state,"leaseUntil" to null,"errorCode" to code,"errorMessage" to message),RecruitmentDb.system)}}
    private fun ai(task:Map<String,Any?>){
        val id=JobRules.positiveId(task["id"]);val kind=task["kind"].toString()
        val app=RecruitmentDb.row(RecruitmentDb.db(),"hr_application",JobRules.positiveId(task["applicationRecordId"]),ApplicationService.AI_STATE_COLUMNS)
        if(!RecruitmentRules.canRunAi(app["state"],kind,app["latestConclusion"]) || app["revision"].toString()!=task["sourceRevision"].toString()){finish("hr_ai_execution",id,"cancelled","STALE_VERSION","申请已变化，旧任务失效");return}
        val input=RecruitmentDb.jsonMap(task["payload"])
        if(!agents.bound(input,kind)){finish("hr_ai_execution",id,"blocked","AGENT_VERSION_NOT_BOUND","内部智能体尚无已发布版本，请配置并明确重试；原资料保留人工处理");return}
        var writebackReady=false
        var nextScreenId:Long?=null
        try {
            val response=agents.run(task)
            val result=if(kind=="report"){
                if(input["resultContract"]!="evaluation-v1")JobRules.fail("面试报告协议无效",502)
                val appointment=RecruitmentDb.query("select id,start_at from hr_appointment where tenant_id=? and application_id=? and interview_id=? and mode='digital' and state='completed'",RecruitmentDb.scope+JobRules.positiveId(task["interviewId"])).singleOrNull()?:JobRules.fail("缺少已完成的数字人面试安排",409)
                DigitalInterviewReport.result(response,input,appointment)
            }else if(kind=="recommend")response else if(kind=="questions")mapOf("questions" to response["questions"]) else {
                val refs=com.zz.platform.sd.hr.ai.AgentContracts.evidenceIds(kind,com.zz.platform.sd.hr.ai.AgentContracts.prepareInput(kind,input))
                RecruitmentRules.report(response["report"] as? Map<String,Any?>?:JobRules.fail("报告结构无效",502),refs)
            }
            val reportNeedsReview=kind=="report"&&!DigitalInterviewReport.publishable(result)
            writebackReady=true
            RecruitmentDb.tx{db->val currentApp=RecruitmentDb.row(db,"hr_application",JobRules.positiveId(app["id"]),ApplicationService.APP_COLUMNS,true);val current=RecruitmentDb.row(db,"hr_ai_execution",id,"id,state,attempts",true)
                if(current["state"] !in setOf("running","unknown") || current["attempts"].toString().toInt()!=task["attempts"].toString().toInt()+1)return@tx
                if(currentApp["revision"].toString()!=task["sourceRevision"].toString() || !RecruitmentRules.canRunAi(currentApp["state"],kind,currentApp["latestConclusion"])){RecruitmentDb.update(db,"hr_ai_execution",id,mapOf("state" to "cancelled","leaseUntil" to null),RecruitmentDb.system);return@tx}
                if(kind=="questions"){
                    val interview=RecruitmentDb.row(db,"hr_interview",JobRules.positiveId(task["interviewId"]),"id,state,revision",true)
                    if(interview["state"] !in setOf("await_provider","ready") || interview["revision"].toString()!=input["interviewRevision"].toString()){RecruitmentDb.update(db,"hr_ai_execution",id,mapOf("state" to "cancelled"),RecruitmentDb.system);return@tx}
                    RecruitmentDb.update(db,"hr_interview",JobRules.positiveId(interview["id"]),mapOf("questions" to RecruitmentDb.encode(result["questions"]),"revision" to interview["revision"].toString().toInt()+1,"state" to "ready"),RecruitmentDb.system)
                }
                val selection=if(kind=="recommend")jobSelection.automatic(db,currentApp,id,input,result)else null
                val storedResult=result+(selection?.let{mapOf("selection" to it)}?:emptyMap())
                nextScreenId=selection?.get("screenExecutionId")?.let{JobRules.positiveId(it)}
                val review=response["review"] as? Map<*,*>
                RecruitmentDb.update(db,"hr_ai_execution",id,mapOf("state" to if(review?.get("valid")==false||reportNeedsReview)"needs_review"else"succeeded","report" to RecruitmentDb.encode(storedResult+mapOf("requiresHumanReview" to true,"provider" to "internal","agentBinding" to input["agentBinding"])+(if(review!=null)mapOf("review" to review)else emptyMap())),"leaseUntil" to null,"errorCode" to if(reportNeedsReview)"REPORT_NEEDS_HUMAN_REVIEW"else if(review?.get("valid")==false)"REPORT_REVIEW_ISSUES"else null,"errorMessage" to if(reportNeedsReview)"报告缺少可靠评分或明确结论，保留原阶段等待人工处理"else if(review?.get("valid")==false)"协作复核发现问题，需HR核对原报告"else null),RecruitmentDb.system)
                if((kind=="report"&&input["resultContract"]=="evaluation-v1"&&!reportNeedsReview)||(kind=="score"&&input["resultContract"]=="round-v1"&&review?.get("valid")==true)){
                    val conclusion=result["conclusion"]?.toString();val score=result["score"]?.toString()?.toDoubleOrNull()
                    if(conclusion !in (InterviewFlow.conclusions+if(kind=="report")setOf("reserve")else emptySet())||score==null)JobRules.fail("面试报告缺少有效评分或正式结论，请检查智能体输出协议",502)
                    val interview=RecruitmentDb.row(db,"hr_interview",JobRules.positiveId(task["interviewId"]),"id,state,revision,quality::text as quality",true)
                    if(interview["state"]!="complete_record"||RecruitmentDb.jsonMap(interview["quality"])["complete"]!=true||interview["revision"].toString()!=input["interviewRevision"].toString())JobRules.fail("面试记录已变化，结果不能发布",409)
                    val appointment=RecruitmentDb.query(db,"select id,application_record_id,interview_id,round_no,mode,state from hr_appointment where tenant_id=? and application_id=? and interview_id=? and state='completed' for update",RecruitmentDb.scope+JobRules.positiveId(task["interviewId"])).singleOrNull()?:JobRules.fail("缺少已完成的面试安排",409)
                    val app=applications.owned(db,JobRules.positiveId(currentApp["id"]),RecruitmentDb.system,true)
                    InterviewFlow.publish(db,applications,app,appointment,"ai",id,result["summary"].toString(),score,conclusion!!,RecruitmentDb.system)
                }
            }
            nextScreenId?.let{wakeAi(it)}
        }catch(e:Exception){
            FailureLog.warn("recruitment.ai.execute.failed",e,"taskId" to id,"kind" to task["kind"])
            if(writebackReady&&e is com.zz.platform.sd.core.exception.ZZException&&e.code==500){deferAiWriteback(task);return}
            val state=if(e is java.io.IOException||e is InterruptedException||(e is com.zz.platform.sd.core.exception.ZZException&&e.code==504))"unknown"else if(e is com.zz.platform.sd.core.exception.ZZException&&e.code==503)"blocked"else"failed"
            finish("hr_ai_execution",id,state,"INTERNAL_AGENT_NOT_COMPLETED","内部智能体未完成或证据不足，保留原申请并转人工处理；未知结果不能盲重试")}
    }
    internal fun deferAiWriteback(task:Map<String,Any?>){RecruitmentDb.tx{db->
        RecruitmentDb.updateWhere(db,"hr_ai_execution",mapOf("state" to "running","leaseUntil" to RecruitmentDb.now().plusSeconds(30),"errorCode" to "RESULT_WRITEBACK_PENDING","errorMessage" to "执行已完成，结果保存暂未完成，系统稍后恢复保存"),"id=? and attempts=? and state in ('running','unknown')",listOf(JobRules.positiveId(task["id"]),task["attempts"].toString().toInt()+1),RecruitmentDb.system)
    }}
    private fun validateQuestions(response:Map<String,Any?>):Map<String,Any?> {
        val questions=response["questions"] as? List<*>?:JobRules.fail("缺少题目",502);if(questions.size !in 1..8)JobRules.fail("题目数量无效",502)
        val result=questions.mapIndexed{i,raw->val q=raw as? Map<String,Any?>?:JobRules.fail("题目格式无效",502);JobRules.rejectUnknown(q,setOf("text","dimension","reference","followupLimit","seconds"));val text=RecruitmentRules.text(q,"text",2000,true)
            if(q["dimension"] !in setOf("professional","practice","problemSolving","communication"))JobRules.fail("评分维度不属于岗位能力",502)
            mapOf("id" to "q${i+1}","text" to text,"dimension" to q["dimension"],"reference" to RecruitmentRules.text(q,"reference",4000),"followupLimit" to JobRules.integer(q["followupLimit"]?:1,"追问上限",0,1),"seconds" to JobRules.integer(q["seconds"]?:120,"题目秒数",30,300),"source" to "verified_agent")}
        return mapOf("questions" to result)
    }
    internal fun notice(task:Map<String,Any?>){
        var deliveryTask=task
        val id=JobRules.positiveId(task["id"])
        if(task["eventType"]==com.zz.platform.sd.hr.digest.AiDigestRules.EVENT){val invalid=try{digests.validateNotice(task)}catch(e:com.zz.platform.sd.core.exception.ZZException){FailureLog.warn("digest.notice.validation.failed",e,"taskId" to id);NotificationDelivery.Result("blocked","DIGEST_VALIDATION_FAILED","快递或接收人校验失败，请检查配置")};if(invalid!=null){finish("hr_notification_task",id,invalid.state,invalid.code,invalid.message);return}}
        val appId=task["applicationRecordId"]?.toString()?.toLongOrNull()
        val app=appId?.let{RecruitmentDb.row(RecruitmentDb.db(),"hr_application",it,"id,state")}
        if(app?.get("state") in setOf("withdrawn","closed") && task["eventType"] !in setOf("result_update",InterviewNotifications.EVALUATED,EvaluationCopies.EVENT,ResumeShareRules.EVENT)){finish("hr_notification_task",id,"cancelled","APPLICATION_ENDED","申请已撤回或关闭");return}
        if(task["eventType"].toString().startsWith(ParticipantNotifications.PREFIX)){val invalid=ParticipantNotifications.validate(RecruitmentDb.db(),task);if(invalid!=null){finish("hr_notification_task",id,invalid.state,invalid.code,invalid.message);return}}
        if(task["eventType"]==EvaluationCopies.EVENT){
            val invalid=EvaluationCopies.validate(task,copyAssets)
            if(invalid!=null){finish("hr_notification_task",id,invalid.state,invalid.code,invalid.message);return}
        }
        if(task["eventType"] in InterviewNotifications.events){
            val invalid=InterviewNotifications.validate(RecruitmentDb.db(),task)
            if(invalid!=null){finish("hr_notification_task",id,invalid.state,invalid.code,invalid.message);return}
        }
        if(task["eventType"]==InterviewInterestNotifications.EVENT){
            val invalid=InterviewInterestNotifications.validate(RecruitmentDb.db(),task)
            if(invalid!=null){finish("hr_notification_task",id,invalid.state,invalid.code,invalid.message);return}
        }
        if(task["eventType"]==AppointmentReminder.EVENT){
            val invalid=try{AppointmentReminder.validate(RecruitmentDb.db(),task)}catch(error:Exception){
                FailureLog.warn("appointment.reminder.validation.failed",error,"taskId" to id)
                NotificationDelivery.Result("blocked","REMINDER_VALIDATION_UNAVAILABLE","催办办理人暂时无法核对")
            }
            if(invalid!=null){finish("hr_notification_task",id,invalid.state,invalid.code,invalid.message);return}
        }
        if(task["offerId"]!=null){
            if(!Solon.cfg().getBool("hr.offer.enabled",true)){finish("hr_notification_task",id,"blocked","OFFER_PAUSED","Offer 流程暂时维护中");return}
            val offer=RecruitmentDb.row(RecruitmentDb.db(),"hr_offer",JobRules.positiveId(task["offerId"]),"id,state,current_version_id,application_record_id")
            if(task["eventType"]=="offer_sent"){
                val version=RecruitmentDb.row(RecruitmentDb.db(),"hr_offer_version",JobRules.positiveId(task["offerVersionId"]),"id,state,expires_at")
                if(offer["state"]!="sent"||offer["currentVersionId"]!=task["offerVersionId"]||app?.get("state")!="offer_sent"||com.zz.platform.sd.hr.offer.OfferRules.effective(version["state"],version["expiresAt"])!="sent"){finish("hr_notification_task",id,"cancelled","STALE_OFFER","Offer 已回复、过期或撤销");return}
            }
        }
        if(task["eventType"] in com.zz.platform.sd.hr.offer.OfferApprovalNotificationRules.events){
            val invalid=com.zz.platform.sd.hr.offer.OfferApprovalNotifications.validate(RecruitmentDb.db(),task)
            if(invalid!=null){finish("hr_notification_task",id,invalid.state,invalid.code,invalid.message);return}
        }
        val proposalId=task["proposalId"]?.toString()?.toLongOrNull()
        if(proposalId!=null&&task["eventType"]!=AppointmentReminder.EVENT){
            val proposal=RecruitmentDb.row(RecruitmentDb.db(),"hr_schedule_proposal",proposalId,"id,state,revision,expires_at")
            val target=if(task["eventType"]=="proposal_staff")"awaiting_interviewer"else"awaiting_candidate"
            if(proposal["state"]!=target||proposal["revision"].toString()!=task["proposalRevision"].toString()||RecruitmentDb.instant(proposal["expiresAt"])<=RecruitmentDb.now()){finish("hr_notification_task",id,"cancelled","STALE_PROPOSAL","排期方案已变化或过期");return}
        }
        val apptId=task["appointmentId"]?.toString()?.toLongOrNull()
        if(apptId!=null&&task["eventType"] !in setOf(MeetingArrangementDispatch.EVENT,AppointmentReminder.EVENT)){
            val appointment=RecruitmentDb.row(RecruitmentDb.db(),"hr_appointment",apptId,"id,application_record_id,state,revision,round_no,meeting_state,meeting_url,meeting_provider,meeting_mode,meeting_address,mode,start_at,end_at")
            if(task["recipientKind"]=="employee"&&!com.zz.platform.sd.hr.interviewer.InterviewParticipantService.active(RecruitmentDb.db(),apptId,JobRules.positiveId(task["recipientId"]))){finish("hr_notification_task",id,"cancelled","PARTICIPANT_CHANGED","面试官已退出本场");return}
            val invitation=task["eventType"]=="invitation"
            if(appointment["state"] !in (if(invitation)setOf("proposed","confirmed")else setOf("confirmed")) || (!invitation && appointment["revision"].toString()!=task["appointmentRevision"].toString())){finish("hr_notification_task",id,"cancelled","STALE_APPOINTMENT","预约已改期或取消");return}
            if(!invitation && task["eventType"].toString().startsWith("reminder") && (appointment["roundNo"].toString()=="2"||appointment["mode"]=="human") && !MeetingArrangements.ready(appointment)){finish("hr_notification_task",id,"blocked","MEETING_NOT_READY","会议安排尚未准备，不能发送正式提醒");return}
            if(appointment["meetingProvider"] in setOf("wecom","livekit")&&(task["eventType"]=="meeting_ready"||task["eventType"].toString().startsWith("reminder"))){
                val approved=MeetingDispatch.approvedTask(RecruitmentDb.db(),appointment)
                val payload=RecruitmentDb.jsonMap(task["payload"])
                if(approved==null||!meetingDispatch.authorized(RecruitmentDb.db(),appointment,approved)||payload["meetingTaskId"]!=null&&payload["meetingTaskId"].toString()!=approved["id"].toString()){
                    finish("hr_notification_task",id,"blocked","MEETING_SEND_NOT_CONFIRMED","会议发送尚未确认或预览已变化");return
                }
                val content=meetingDispatch.build(RecruitmentDb.db(),appointment,approved)
                if(task["recipientKind"]=="employee"){
                    val recipients=RecruitmentDb.jsonList(RecruitmentDb.encode(content["employees"]))
                    val recipient=recipients.firstOrNull{it["employeeId"].toString()==task["recipientId"].toString()}
                    if(recipient==null){finish("hr_notification_task",id,"cancelled","MEETING_RECIPIENT_CHANGED","面试官已变化");return}
                    val message=if(task["eventType"].toString().startsWith("reminder"))content["message"].toString().replaceFirst("面试会议已准备","面试即将开始")else content["message"]
                    deliveryTask=task+("payload" to RecruitmentDb.encode(payload+mapOf("meetingTaskId" to approved["id"].toString(),"message" to message,"meetingUrl" to if(appointment["meetingProvider"]=="livekit")content["entry"]else payload["meetingUrl"],"member" to recipient["member"],"connectionId" to content["connectionId"],"appId" to content["appId"])))
                }
            }
            if(RecruitmentDb.instant(appointment["endAt"])<RecruitmentDb.now()){finish("hr_notification_task",id,"cancelled","TOO_LATE","提醒已过时，不补发旧提醒");return}
        }
        if(task["eventType"]==MeetingArrangementDispatch.EVENT){
            val valid=try{MeetingArrangementDispatch.validateNotice(RecruitmentDb.db(),task)}catch(e:Exception){FailureLog.warn("arrangement.validate.failed",e,"taskId" to id);finish("hr_notification_task",id,"blocked","ARRANGEMENT_VALIDATION_UNAVAILABLE","安排或接收人校验未完成，请核查后处理");return}
            if(!valid){finish("hr_notification_task",id,"cancelled","ARRANGEMENT_CHANGED","面试安排、权限或接收人已变化");return}
        }
        if(task["eventType"]!=AppointmentReminder.EVENT)deliveryTask=NotificationContent.enrich(RecruitmentDb.db(),deliveryTask)
        if(task["channel"]=="in_app") {
            RecruitmentDb.tx{db->val current=RecruitmentDb.row(db,"hr_notification_task",id,"id,state",true);if(current["state"]=="running")RecruitmentDb.update(db,"hr_notification_task",id,mapOf("state" to "succeeded","payload" to deliveryTask["payload"],"acceptedAt" to RecruitmentDb.now(),"leaseUntil" to null),RecruitmentDb.system)}
        } else {
            val latest=RecruitmentDb.row(RecruitmentDb.db(),"hr_notification_task",id,"id,state")
            if(latest["state"]!="running")return
            val result=delivery.deliver(deliveryTask)
            if(result.state in setOf("blocked","failed","unknown"))FailureLog.state("notification.delivery.incomplete","taskId" to id,"channel" to task["channel"],"state" to result.state,"errorCode" to result.code)
            RecruitmentDb.tx{db->val current=RecruitmentDb.row(db,"hr_notification_task",id,"id,state,attempts",true)
                val changed=current["state"]!="running"
                if(current["attempts"].toString().toInt()!=task["attempts"].toString().toInt()+1){RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "notification","entityId" to id,"operation" to "late_external_result","reason" to "旧发送尝试返回，请核对外部受理状态","metadata" to RecruitmentDb.encode(mapOf("state" to result.state,"providerMessageId" to result.providerMessageId))),RecruitmentDb.system);return@tx}
                if(!changed || result.state in setOf("accepted","unknown"))RecruitmentDb.update(db,"hr_notification_task",id,mapOf("state" to if(changed && result.state=="accepted")"accepted_after_cancel" else result.state,"payload" to deliveryTask["payload"],"leaseUntil" to null,"acceptedAt" to if(result.state=="accepted")RecruitmentDb.now() else null,"providerMessageId" to result.providerMessageId,"errorCode" to if(changed)"LATE_EXTERNAL_RESULT" else result.code,"errorMessage" to if(changed)"业务已变化后返回外部结果，请核对通知记录" else result.message),RecruitmentDb.system)
            }
        }
    }
}
