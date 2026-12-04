package com.zz.platform.sd.hr.mail

import com.zz.platform.sd.core.tool.session
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.noear.solon.annotation.Component
import org.noear.solon.core.handle.DownloadedFile
import java.nio.file.Files
import java.util.UUID

@Component
class MailCaptureService(private val auth:CandidateAuth) {
    internal fun owned(id:Long,actor:RecruitmentDb.Actor):Pair<Map<String,Any?>,Map<String,Any?>> {val message=MailDb.message(id);val connection=MailDb.connection(JobRules.positiveId(message["connectionId"]));MailAccess.require(connection,actor);return message to connection}
    fun detail(id:Long,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val(message,connection)=owned(id,actor)
        val body=message["bodyStorageKey"]?.let{MailFileStore.read(it.toString(),1024*1024).decodeToString()}.orEmpty()
        val parts=MailDb.parts(id).map{it.filterKeys{key->key !in setOf("storageKey","contentId")}+("available" to (it["storageKey"]!=null))}
        val events=RecruitmentDb.query("select event_type,reason,founder_name,found_time from hr_mail_event where tenant_id=? and application_id=? and message_id=? order by id desc limit 30",RecruitmentDb.scope+id)
        return message.filterKeys{it !in setOf("bodyStorageKey","leaseToken","leaseUntil","headerSnapshot")}+mapOf("captureMailbox" to RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(message["headerSnapshot"])["mailbox"])["email"],"titleResult" to RecruitmentDb.jsonMap(message["headerSnapshot"]),"classificationResult" to RecruitmentDb.jsonMap(message["classificationResult"]),"connectionName" to connection["name"],"connectionEnabled" to connection["enabled"],"captureEnabled" to org.noear.solon.Solon.cfg().getBool("hr.mail-capture.enabled",false),"bodyText" to body,"parts" to parts,"events" to events,"transferManifest" to RecruitmentDb.jsonMap(message["transferManifest"]))
    }
    fun action(action:String,input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","expectedRevision","decision","reason","confirmed"));val id=JobRules.positiveId(input["id"]);val(_,connection)=owned(id,actor)
        RecruitmentDb.tx{db->val currentConnection=MailDb.connection(JobRules.positiveId(connection["id"]),db,true);MailAccess.require(currentConnection,actor);val row=MailDb.message(id,db,true);RecruitmentRules.checkRevision(row,input,"采集邮件")
            if(row["state"] in setOf("transferring","transferred")||RecruitmentDb.jsonMap(row["transferManifest"]).isNotEmpty())JobRules.fail("已开始转入收录，请从转入操作恢复原分组",409)
            row["activeCallId"]?.let{val call=RecruitmentDb.row(db,"hr_agent_step_execution",JobRules.positiveId(it),"state");if(call["state"] in setOf("queued","running"))JobRules.fail("正文分类仍在执行，请等待结束后处理",409)}
            val changes=if(action=="judge"){
                val decision=RecruitmentRules.text(input,"decision",20,true);if(decision !in setOf("resume","non_resume"))JobRules.fail("请选择人工判断结论",400)
                val reason=RecruitmentRules.text(input,"reason",500,true)
                mapOf("decision" to decision,"reason" to reason,"state" to if(decision=="non_resume")"skipped"else if(MailDb.parts(id).any{it["storageKey"]!=null})"captured"else"pending")
            }else{
                if(action!="retry")JobRules.fail("采集操作无效",400)
                if(row["scopeVersion"]!=currentConnection["scopeVersion"])JobRules.fail("邮箱采集范围已变化，此历史记录须人工处理，不会读取新账号相同UID",409)
                if(row["state"]=="unknown"&&input["confirmed"]!=true)JobRules.fail("请先核查未知调用，再明确确认新尝试",409)
                mapOf("state" to "pending","attempt" to row["attempt"].toString().toInt()+1,"activeCallId" to null,"reason" to "已明确发起新处理尝试")
            }
            RecruitmentDb.update(db,"hr_mail_message",id,changes+mapOf("revision" to row["revision"].toString().toInt()+1,"errorCode" to null,"readAttempts" to 0,"availableAt" to RecruitmentDb.now()),actor)
            MailDb.event(db,JobRules.positiveId(row["connectionId"]),id,action,changes["reason"].toString(),actor)
            RecruitmentDb.update(db,"hr_mail_connection",JobRules.positiveId(row["connectionId"]),mapOf("nextSyncAt" to RecruitmentDb.now()),actor)
        };return detail(id,actor)
    }
    fun jobs(actor:RecruitmentDb.Actor):List<Map<String,Any?>> {
        val ids=HrAccess.jobIds(actor,setOf(HrAccess.RECRUITER))
        return RecruitmentDb.query("select id as value,title as label from hr_job where tenant_id=? and application_id=? and status='published' and archived=false"+(if(ids==null)""else" and id in (${ids.ifEmpty{listOf(-1L)}.joinToString{"?"}})")+" order by title limit 2000",RecruitmentDb.scope+ids.orEmpty().let{if(ids!=null&&it.isEmpty())listOf(-1L)else it})
    }
    fun connections(actor:RecruitmentDb.Actor):List<Map<String,Any?>> {
        HrAccess.requireEmployee(actor)
        return RecruitmentDb.query("select id as value,name as label from hr_mail_connection where tenant_id=? and application_id=?"+(if(HrAccess.root(actor))""else" and owner_id=?")+" order by name limit 500",RecruitmentDb.scope+if(HrAccess.root(actor))emptyList()else listOf(actor.id))
    }
    fun download(input:Map<String,Any?>,actor:RecruitmentDb.Actor,sessionId:String):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("id","partId"));val id=JobRules.positiveId(input["id"]);owned(id,actor)
        val part=MailDb.parts(id).firstOrNull{it["id"].toString()==input["partId"].toString()&&it["storageKey"]!=null}?:JobRules.fail("采集附件不可用",404)
        if(sessionId.isBlank())JobRules.fail("缺少员工会话",401)
        val token=auth.secret()
        RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_mail_file_ticket",mapOf("messageId" to id,"partId" to JobRules.positiveId(part["id"]),"tokenHash" to auth.hash(token),"requesterId" to actor.id,"sessionBinding" to auth.hash(sessionId),"expiresAt" to RecruitmentDb.now().plusSeconds(60)),actor)}
        return mapOf("ticket" to token,"path" to "/mail-capture/content","fileName" to part["fileName"])
    }
    fun content(token:String,sessionId:String):DownloadedFile {
        if(token.isBlank()||sessionId.isBlank())JobRules.fail("缺少文件授权或员工会话",401)
        val user=session().getSessionUser()?:JobRules.fail("员工会话已过期",401)
        val actor=RecruitmentDb.Actor(user.id?:JobRules.fail("会话无效",401),user.name.orEmpty(),"employee")
        val ticket=RecruitmentDb.query("select message_id,part_id,requester_id,session_binding from hr_mail_file_ticket where tenant_id=? and application_id=? and token_hash=? and expires_at>? and revoked_at is null",RecruitmentDb.scope+listOf(auth.hash(token),RecruitmentDb.now())).singleOrNull()?:JobRules.fail("文件授权已过期",401)
        if(ticket["requesterId"].toString()!=actor.id.toString()||ticket["sessionBinding"]!=auth.hash(sessionId))JobRules.fail("文件授权不属于当前会话",403)
        val id=JobRules.positiveId(ticket["messageId"]);owned(id,actor)
        val part=MailDb.parts(id).firstOrNull{it["id"].toString()==ticket["partId"].toString()&&it["storageKey"]!=null}?:JobRules.fail("文件不存在",404)
        return DownloadedFile(part["mimeType"].toString(),Files.newInputStream(MailFileStore.path(part["storageKey"].toString())),RecruitmentRules.filename(part["fileName"].toString()))
    }
}
