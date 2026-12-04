package com.zz.platform.sd.hr.mail

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.service.AnylineService
import org.noear.solon.Solon
import org.noear.solon.core.event.AppLoadEndEvent
import org.noear.solon.core.event.EventListener
import org.noear.solon.annotation.*
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.*

/** Database leases fence every write; mailbox I/O never holds a database transaction. */
// Anyline registers its default service in AppLoadEndEvent at index 0.
@Component(index = 1000)
class MailCaptureWorker(private val imap:MailImapClient,private val agents:AgentService,private val router:AgentModelRouter,private val calls:AgentCallService,private val queue:AgentQueueService) : EventListener<AppLoadEndEvent> {
    private val clock=Executors.newSingleThreadScheduledExecutor{Thread(it,"hr-mail-clock").apply{isDaemon=true}}
    private val workers=Executors.newFixedThreadPool(2){Thread(it,"hr-mail-reader").apply{isDaemon=true}}
    private val slots=Semaphore(2)
    private fun enabled()=Solon.cfg().getBool("hr.mail-capture.enabled",false)&&Solon.cfg().getBool("hr.recruitment.enabled",false)
    override fun onEvent(event:AppLoadEndEvent){
        val interval=Solon.cfg().get("hr.mail-capture.interval-seconds","10").toLongOrNull()
        require(interval!=null&&interval>0){"hr.mail-capture.interval-seconds must be a positive integer"}
        clock.scheduleWithFixedDelay({if(enabled())try{runOnce()}catch(e:Exception){FailureLog.warn("mail.capture.poll.failed",e)}},10,interval,TimeUnit.SECONDS)
    }
    @Destroy fun close(){clock.shutdownNow();workers.shutdownNow()}
    fun runOnce(){
        if(!enabled())return
        val due=RecruitmentDb.query("select id from hr_mail_connection where tenant_id=? and application_id=? and enabled=true and next_sync_at<=? and (lease_until is null or lease_until<=?) order by next_sync_at,id limit 4",RecruitmentDb.scope+listOf(RecruitmentDb.now(),RecruitmentDb.now()))
        for(item in due){if(!slots.tryAcquire())break
            val connection=try{claim(JobRules.positiveId(item["id"]))}catch(e:Exception){slots.release();throw e}
            if(connection==null){slots.release();continue}
            workers.execute{try{CandidateHolder.clear();PlatformHolder.clear();runConnection(connection)}catch(e:Exception){FailureLog.error("mail.capture.worker.failed",e,"connectionId" to connection["id"])}finally{CandidateHolder.clear();PlatformHolder.clear();slots.release()}}
        }
    }
    internal fun claim(id:Long):Map<String,Any?>?=RecruitmentDb.tx{db->
        val row=RecruitmentDb.query(db,"select ${MailDb.CONNECTION} from hr_mail_connection where tenant_id=? and application_id=? and id=? and enabled=true and (lease_until is null or lease_until<=?) for update skip locked",RecruitmentDb.scope+listOf(id,RecruitmentDb.now())).firstOrNull()?:return@tx null
        val token=UUID.randomUUID().toString();RecruitmentDb.update(db,"hr_mail_connection",id,mapOf("leaseToken" to token,"leaseUntil" to RecruitmentDb.now().plusSeconds(90)),RecruitmentDb.system)
        row+mapOf("leaseToken" to token)
    }
    private fun current(db:AnylineService<*>,connection:Map<String,Any?>):Map<String,Any?> {
        val row=MailDb.connection(JobRules.positiveId(connection["id"]),db,true)
        if(!enabled()||row["enabled"]!=true||row["leaseToken"]!=connection["leaseToken"]||row["scopeVersion"]!=connection["scopeVersion"]||row["leaseUntil"]==null||RecruitmentDb.instant(row["leaseUntil"])<=RecruitmentDb.now())JobRules.fail("采集连接状态或租约已变化",409)
        return row
    }
    private fun runConnection(connection:Map<String,Any?>) {
        val id=JobRules.positiveId(connection["id"])
        val heartbeat=clock.scheduleWithFixedDelay({try{RecruitmentDb.tx{db->val row=current(db,connection);RecruitmentDb.update(db,"hr_mail_connection",id,mapOf("leaseUntil" to RecruitmentDb.now().plusSeconds(90)),RecruitmentDb.system)}}catch(e:Exception){FailureLog.warn("mail.capture.heartbeat.failed",e,"connectionId" to id)}},15,15,TimeUnit.SECONDS)
        var error:String?=null
        try{MailAccess.owner(connection);imap.open(connection).use{session->
            discover(connection,session)
            val pending=RecruitmentDb.query("select ${MailDb.MESSAGE} from hr_mail_message where tenant_id=? and application_id=? and connection_id=? and scope_version=? and state in ('pending','running','retry_wait') and available_at<=? order by id limit 10",RecruitmentDb.scope+listOf(id,connection["scopeVersion"],RecruitmentDb.now()))
            for(message in pending){
                RecruitmentDb.tx{current(it,connection)}
                try{process(connection,message,session)}catch(e:Exception){
                    if(e is ZZException&&e.code==409)throw e
                    FailureLog.warn("mail.message.process.failed",e,"connectionId" to id,"messageId" to message["id"])
                    val network=e is jakarta.mail.MessagingException||e is java.io.IOException
                    val readAttempt=(message["readAttempts"]?.toString()?.toIntOrNull()?:0)+1
                    val retry=network&&readAttempt<=3
                    val limited=e is ZZException&&e.code==413
                    write(connection,message,mapOf("state" to if(limited)"needs_review"else if(retry)"retry_wait"else"failed","readAttempts" to readAttempt,"availableAt" to RecruitmentDb.now().plusSeconds(if(retry)listOf(60L,300L,900L)[readAttempt-1]else 0),"errorCode" to if(limited)"MAIL_LIMIT"else if(network)"MAIL_READ_FAILED"else"MAIL_CONTENT_INVALID","reason" to if(retry)"邮件读取暂未完成，将按退避时间重试"else"本封邮件处理未完成，可核对后重试"))
                }
            }
        }}catch(e:Exception){FailureLog.warn("mail.connection.capture.failed",e,"connectionId" to id);error=when{e is jakarta.mail.AuthenticationFailedException->"AUTHENTICATION_FAILED";e is ZZException&&e.code==503->"CREDENTIAL_UNAVAILABLE";e is ZZException&&e.code==403->"OWNER_UNAVAILABLE";e is ZZException&&e.code==409->"CONNECTION_CHANGED";else->"MAIL_CONNECTION_FAILED"}}
        finally{heartbeat.cancel(false);RecruitmentDb.tx{db->val row=MailDb.connection(id,db,true)
            if(row["leaseToken"]==connection["leaseToken"]){val pending=RecruitmentDb.query(db,"select id from hr_mail_message where tenant_id=? and application_id=? and connection_id=? and state in ('pending','running','retry_wait') limit 1",RecruitmentDb.scope+id).isNotEmpty()
                RecruitmentDb.update(db,"hr_mail_connection",id,mapOf("leaseToken" to null,"leaseUntil" to null,"lastSyncAt" to RecruitmentDb.now(),"nextSyncAt" to RecruitmentDb.now().plusSeconds(if(pending&&error==null)10 else row["intervalSeconds"].toString().toLong()),"health" to (if(row["health"]=="resync_required")"resync_required"else error?:"ready"),"errorCode" to (if(row["health"]=="resync_required")row["errorCode"]else error))+(if(error in setOf("AUTHENTICATION_FAILED","OWNER_UNAVAILABLE","CREDENTIAL_UNAVAILABLE"))mapOf("enabled" to false)else emptyMap()),RecruitmentDb.system)
            }
        }}
    }
    internal fun discover(connection:Map<String,Any?>,session:MailImapSession) {
        val id=JobRules.positiveId(connection["id"])
        val row=RecruitmentDb.tx{current(it,connection)}
        if(row["initialized"]==true&&row["uidValidity"].toString()!=session.validity.toString()){
            RecruitmentDb.tx{db->current(db,connection);RecruitmentDb.update(db,"hr_mail_connection",id,mapOf("enabled" to false,"health" to "resync_required","errorCode" to "UIDVALIDITY_CHANGED"),RecruitmentDb.system)};JobRules.fail("邮箱UID有效期已变化，需要重建起点",409)
        }
        if(row["initialized"]!=true&&row["captureMode"]=="new_only"){
            RecruitmentDb.tx{db->current(db,connection);RecruitmentDb.update(db,"hr_mail_connection",id,mapOf("initialized" to true,"uidValidity" to session.validity,"historyUpperUid" to session.upperUid,"scanUid" to session.upperUid),RecruitmentDb.system)};return
        }
        val historyUpper=row["historyUpperUid"]?.toString()?.toLongOrNull()?:session.upperUid
        val start=row["scanUid"].toString().toLong()+1;val end=minOf(start+999,session.upperUid)
        if(start>end){RecruitmentDb.tx{db->current(db,connection);RecruitmentDb.update(db,"hr_mail_connection",id,mapOf("initialized" to true,"uidValidity" to session.validity,"historyUpperUid" to historyUpper),RecruitmentDb.system)};return}
        val headers=session.headers(start,end)
        RecruitmentDb.tx{db->current(db,connection)
            for(message in headers){
                val date=message.receivedDate?.toInstant()?.atOffset(ZoneOffset.UTC)?.toLocalDateTime()
                if(row["captureMode"]=="since"&&row["sinceAt"]!=null&&session.folder.getUID(message)<=historyUpper&&date!=null&&date<RecruitmentDb.instant(row["sinceAt"]))continue
                val uid=session.folder.getUID(message)
                val exists=RecruitmentDb.query(db,"select id from hr_mail_message where tenant_id=? and application_id=? and connection_id=? and scope_version=? and uid_validity=? and uid=?",RecruitmentDb.scope+listOf(id,row["scopeVersion"],session.validity,uid)).isNotEmpty()
                if(exists)continue
                val subject=message.subject.orEmpty().take(20000);val rules=RecruitmentDb.jsonMap(row["rulesConfig"]);val decision=MailTitleRules.judge(subject,rules)
                RecruitmentDb.insert(db,"hr_mail_message",mapOf("connectionId" to id,"scopeVersion" to row["scopeVersion"],"uidValidity" to session.validity,"uid" to uid,"messageIdHeader" to message.getHeader("Message-ID")?.firstOrNull()?.take(1000),"subject" to subject,"sender" to message.from?.joinToString()?.take(1000),"internalDate" to date,"headerSnapshot" to RecruitmentDb.encode(mapOf("mailbox" to mapOf("email" to row["email"],"folder" to row["folder"],"scopeVersion" to row["scopeVersion"]),"size" to message.size,"ruleId" to decision.ruleId,"reason" to decision.reason,"normalizedSubject" to MailTitleRules.normalized(subject))),"ruleSnapshot" to RecruitmentDb.encode(rules),"titleDecision" to decision.decision,"decision" to decision.decision,"reason" to decision.reason,"state" to if(decision.decision=="non_resume")"skipped"else"pending"),RecruitmentDb.system)
            }
            RecruitmentDb.update(db,"hr_mail_connection",id,mapOf("initialized" to true,"uidValidity" to session.validity,"historyUpperUid" to historyUpper,"scanUid" to end),RecruitmentDb.system)
        }
    }
    private fun write(connection:Map<String,Any?>,message:Map<String,Any?>,values:Map<String,Any?>,afterWrite:((AnylineService<*>)->Unit)?=null) {
        RecruitmentDb.tx{db->current(db,connection);val row=MailDb.message(JobRules.positiveId(message["id"]),db,true)
            if(row["revision"]!=message["revision"])JobRules.fail("邮件处理修订已变化",409)
            RecruitmentDb.update(db,"hr_mail_message",JobRules.positiveId(row["id"]),values,RecruitmentDb.system)
            afterWrite?.invoke(db)
            if(values["state"]!=null&&values["state"]!=row["state"]||values["decision"]!=null&&values["decision"]!=row["decision"])MailDb.event(db,JobRules.positiveId(connection["id"]),JobRules.positiveId(row["id"]),"processing_state",values["reason"]?.toString()?:"邮件处理状态更新",RecruitmentDb.system,mapOf("state" to values["state"],"decision" to values["decision"]))
        }
    }
    private fun process(connection:Map<String,Any?>,original:Map<String,Any?>,session:MailImapSession) {
        var message=original;val id=JobRules.positiveId(message["id"])
        if(message["decision"]=="non_resume"){write(connection,message,mapOf("state" to "skipped"));return}
        if(message["decision"]=="uncertain"){
            if(message["activeCallId"]==null){
                if(message["bodyStorageKey"]==null){
                    val source=session.message(message["uid"].toString().toLong())?:return write(connection,message,mapOf("state" to "source_missing","errorCode" to "SOURCE_MISSING"))
                    val body=MailMime.body(source);if(body.text.isBlank()){write(connection,message,mapOf("state" to "needs_review","reason" to "正文为空或无法确定，请人工判断"));return}
                    val key=MailFileStore.put(body.text.toByteArray());try{write(connection,message,mapOf("bodyStorageKey" to key,"bodyHash" to MailMime.hash(body.text.toByteArray()),"truncated" to body.truncated,"phase" to "classify"))}catch(e:Exception){MailFileStore.remove(key);throw e}
                    message=MailDb.message(id)
                }
                if(!agents.ready("mail_classify")){write(connection,message,mapOf("state" to "blocked","errorCode" to "MAIL_AGENT_NOT_READY","reason" to "请配置并发布邮件简历识别智能体，再重试"));return}
                val version=agents.current("mail_classify")?:JobRules.fail("邮件识别智能体未发布",503)
                val input=MailClassificationContract.input(message["subject"].toString(),MailFileStore.read(message["bodyStorageKey"].toString(),1024*1024).decodeToString(),message["truncated"]==true)
                val model=router.published(version,"mail:$id:${message["revision"]}:${message["attempt"]}")
                val prompt=AgentContracts.instructions("mail_classify",version["prompt"].toString())
                RecruitmentDb.tx{db->current(db,connection);val live=MailDb.message(id,db,true);if(live["revision"]!=message["revision"]||live["activeCallId"]!=null)JobRules.fail("邮件分类已变化",409)
                    val call=calls.start(JobRules.positiveId(version["agentId"]),JobRules.positiveId(version["id"]),"mail_classify","mail_message",id,message["revision"].toString().toInt(),message["attempt"].toString().toInt(),prompt=prompt,input=input,model=model,requestKey="mail:$id:${message["revision"]}:${message["attempt"]}",transactionDb=db)
                    queue.enqueue(call,model,LlmRules.request(model,prompt,input),transactionDb=db)
                    RecruitmentDb.update(db,"hr_mail_message",id,mapOf("activeCallId" to call,"state" to "pending","phase" to "classify"),RecruitmentDb.system)
                };return
            }
            val call=RecruitmentDb.row(RecruitmentDb.db(),"hr_agent_step_execution",JobRules.positiveId(message["activeCallId"]),"id,state,input::text as input,output::text as output")
            if(call["state"] in setOf("queued","running"))return
            if(call["state"] !in setOf("result_ready","succeeded")){write(connection,message,mapOf("state" to if(call["state"] in setOf("unknown","timeout"))"unknown"else"failed","errorCode" to "MAIL_CLASSIFICATION_FAILED","reason" to "正文分类未完成，请核查调用后明确重试"));return}
            val result=MailClassificationContract.validate(RecruitmentDb.jsonMap(call["output"]),RecruitmentDb.jsonMap(call["input"]))
            val decision=result["decision"].toString()
            write(connection,message,mapOf("bodyDecision" to decision,"classificationResult" to RecruitmentDb.encode(result),"decision" to decision,"reason" to result["reason"],"state" to when(decision){"non_resume"->"skipped";"uncertain"->"needs_review";else->"pending"},"phase" to "attachment")){db->calls.finish(JobRules.positiveId(call["id"]),"succeeded",output=result,transactionDb=db)}
            if(decision!="resume")return
            message=MailDb.message(id)
        }
        val source=session.message(message["uid"].toString().toLong())?:return write(connection,message,mapOf("state" to "source_missing","errorCode" to "SOURCE_MISSING"))
        if(session.validity.toString()!=message["uidValidity"].toString())JobRules.fail("邮件来源有效期变化",409)
        val attachments=MailMime.attachments(source)
        if(attachments.isEmpty()){write(connection,message,mapOf("state" to "needs_supplement","reason" to "未找到支持的简历附件，请补充或人工处理"));return}
        var total=MailDb.parts(id).sumOf{it["byteSize"]?.toString()?.toLongOrNull()?:0L};var failed=false;var review=false
        for(file in attachments){
            val existing=MailDb.parts(id).firstOrNull{it["partPath"]==file.path};if(existing?.get("storageKey")!=null){review=review||existing["state"]=="needs_review";continue}
            try{
                val(bytes,mime)=MailMime.bytes(file);if(total+bytes.size>50L*1024*1024)JobRules.fail("本封附件合计超过50MiB",413)
                val key=MailFileStore.put(bytes)
                try{RecruitmentDb.tx{db->current(db,connection);if(MailDb.message(id,db,true)["revision"]!=message["revision"])JobRules.fail("邮件处理已变化",409)
                    val values=mapOf("messageId" to id,"partPath" to file.path,"fileName" to file.name,"mimeType" to mime,"byteSize" to bytes.size.toLong(),"sha256" to MailMime.hash(bytes),"storageKey" to key,"state" to if(file.needsReview)"needs_review"else"saved","errorCode" to null)
                    if(existing==null)RecruitmentDb.insert(db,"hr_mail_part",values,RecruitmentDb.system)else RecruitmentDb.update(db,"hr_mail_part",JobRules.positiveId(existing["id"]),values,RecruitmentDb.system)
                }}catch(e:Exception){MailFileStore.remove(key);throw e}
                total+=bytes.size;review=review||file.needsReview
            }catch(e:Exception){if(e is ZZException&&e.code==409)throw e;FailureLog.warn("mail.attachment.capture.failed",e,"connectionId" to connection["id"],"messageId" to id);failed=true
                RecruitmentDb.tx{db->current(db,connection);val values=mapOf("messageId" to id,"partPath" to file.path,"fileName" to file.name,"state" to "failed","errorCode" to "ATTACHMENT_UNAVAILABLE")
                    if(existing==null)RecruitmentDb.insert(db,"hr_mail_part",values,RecruitmentDb.system)else RecruitmentDb.update(db,"hr_mail_part",JobRules.positiveId(existing["id"]),values,RecruitmentDb.system)}
            }
        }
        write(connection,message,mapOf("state" to if(failed)"partial"else if(review)"needs_review"else"captured","phase" to "attachment","reason" to if(failed)"部分附件未取得，请核对后重试"else"附件已保存，请确认分组和岗位后转入收录","errorCode" to if(failed)"PARTIAL_ATTACHMENTS"else null))
    }
}
