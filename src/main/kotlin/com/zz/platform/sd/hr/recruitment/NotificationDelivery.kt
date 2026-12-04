package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.auth.dataset.messageconfig.MessageConfigRepository
import com.zz.platform.sd.auth.dataset.messageconfig.MessageSecretCodec
import com.zz.platform.sd.auth.dataset.messageconfig.MessageSender
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** Enterprise credentials and recipients come from the platform external connection. */
@Component
class NotificationDelivery(private val repository:MessageConfigRepository,private val codec:MessageSecretCodec,private val sender:MessageSender,private val wechat:WechatNotification,private val platformWecom:PlatformWecom,private val resumeShares:ResumeShareService){
    private val http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build()
    data class Result(val state:String,val code:String?=null,val message:String?=null,val providerMessageId:String?=null)
    fun wecomReady():Boolean=platformWecom.ready()&&runCatching{platformWecom.employeeEntry()}.isSuccess
    fun wecomCalendarReady():Boolean=platformWecom.ready("SCHEDULE")&&runCatching{platformWecom.employeeEntry()}.isSuccess
    private fun publicBase(key:String):String {
        val base=Solon.cfg().get(key).orEmpty().trimEnd('/');val uri=try{URI(base)}catch(e:Exception){JobRules.fail("通知入口域名未配置",503)}
        if(uri.scheme!="https"||uri.host==null||uri.userInfo!=null||uri.fragment!=null)JobRules.fail("正式通知需配置HTTPS入口",503)
        return base
    }
    fun deliver(task:Map<String,Any?>):Result {
        return try {when(task["channel"]){"sms"->sms(task);"wecom"->wecom(task);"wechat"->wechat.deliver(task);else->Result("blocked","CHANNEL_NOT_CONFIGURED","发送渠道尚未接通")}}
        catch(e:java.net.http.HttpTimeoutException){FailureLog.warn("notification.send.timeout",e,"taskId" to task["id"],"channel" to task["channel"]);Result("unknown","SEND_RESULT_UNKNOWN","外部发送超时，需先对账，不能盲目重发")}
        catch(e:java.io.IOException){FailureLog.warn("notification.send.io.failed",e,"taskId" to task["id"],"channel" to task["channel"]);Result("unknown","SEND_RESULT_UNKNOWN","外部发送结果未知，需人工对账")}
        catch(e:Exception){FailureLog.warn("notification.send.failed",e,"taskId" to task["id"],"channel" to task["channel"]);Result("blocked","CHANNEL_NOT_CONFIGURED","账户、模板、正式域名或接收人映射尚未就绪")}
    }
    private fun sms(task:Map<String,Any?>):Result {
        val template=Solon.cfg().get("hr.sms.notice-template").orEmpty()
        val channel=repository.loadChannel("sms")
        if(template.isBlank() || channel==null || channel["tested"].toString() !in setOf("true","1") || repository.loadConfig()?.get("sms_enabled").toString() !in setOf("true","1"))return Result("blocked","SMS_NOT_CONFIGURED","招聘业务短信通道或模板尚未接通")
        val base=publicBase("hr.notify.candidate-base-url")
        val phone=RecruitmentDb.query("select phone from hr_candidate where tenant_id=? and application_id=? and id=? and status='active'",RecruitmentDb.scope+JobRules.positiveId(task["recipientId"])).firstOrNull()?.get("phone")?.toString()?:return Result("cancelled","RECIPIENT_UNAVAILABLE","接收人已失效")
        val link=base+"/applications/"+task["applicationRecordId"]
        // Published vendor template maps {{code}} to this authenticated details link; no scores/resume text.
        val accepted=try{sender.sendSms(
            provider=channel["provider"]?.toString(),
            configJson=channel["config_json"]?.toString().orEmpty(),
            secret=codec.decrypt(channel["secret_cipher"]?.toString()),
            phone=phone,code=link,templateCode=template,expireMin=0
        ).ok}catch(e:Exception){FailureLog.warn("notification.sms.send.failed",e,"taskId" to task["id"]);return Result("unknown","SMS_RESULT_UNCONFIRMED","短信发送结果未知，须先对账")}
        return if(accepted)Result("accepted")else Result("unknown","SMS_RESULT_UNCONFIRMED","短信未获得明确受理结果，需先检查通道回执")
    }
    private fun parse(response:HttpResponse<java.io.InputStream>):Map<String,Any?> = ProviderHttp.json(response,65536,15)
    private fun wecom(task:Map<String,Any?>):Result {
        if(!platformWecom.ready())return Result("blocked","WECOM_NOT_CONFIGURED","企微企业应用尚未配置")
        val checkedTask=if(task["eventType"]==ResumeShareRules.EVENT)resumeShares.delivery(task)else task
        val app=platformWecom.application()
        val member=try{platformWecom.member(app,JobRules.positiveId(task["recipientId"]))}catch(e:Exception){FailureLog.warn("notification.wecom.member.failed",e,"taskId" to task["id"]);return Result("blocked","WECOM_MEMBER_UNMAPPED","请在平台关联有效的企业微信成员")}
        val approved=RecruitmentDb.jsonMap(task["payload"])
        if((task["eventType"]==com.zz.platform.sd.hr.digest.AiDigestRules.EVENT||approved["meetingTaskId"]!=null||approved["arrangementRole"]=="cc")&&(approved["member"]!=member||approved["connectionId"].toString()!=app.connectionId.toString()||approved["appId"].toString()!=app.appId.toString()))return Result("blocked","MEETING_RECIPIENT_CHANGED","企微连接或收件人关联已变化，请重新核对发送预览")
        val entry=try{platformWecom.employeeEntry(app)}catch(e:com.zz.platform.sd.core.exception.ZZException){FailureLog.warn("notification.wecom.prepare.failed",e,"taskId" to task["id"]);return Result("blocked","WECOM_ENTRY_INVALID",e.message)}
        val body=try{WecomMessageRules.body(checkedTask,entry,member,app.agentId)}catch(e:com.zz.platform.sd.core.exception.ZZException){FailureLog.warn("notification.wecom.prepare.failed",e,"taskId" to task["id"]);return Result("blocked","WECOM_ENTRY_INVALID",e.message)}
        val authorization=try{platformWecom.token(app)}catch(e:Exception){FailureLog.warn("notification.wecom.auth.failed",e,"taskId" to task["id"]);return Result("blocked","WECOM_AUTH_UNAVAILABLE","企微鉴权服务尚未就绪，未提交业务消息")}
        val request=HttpRequest.newBuilder(URI("https://qyapi.weixin.qq.com/cgi-bin/message/send?access_token="+URLEncoder.encode(authorization,"UTF-8"))).timeout(Duration.ofSeconds(12)).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(RecruitmentDb.encode(body))).build()
        val result=try{parse(http.send(request,HttpResponse.BodyHandlers.ofInputStream()))}catch(e:Exception){FailureLog.warn("notification.wecom.send.failed",e,"taskId" to task["id"]);return Result("unknown","WECOM_RESULT_UNCONFIRMED","企微发送结果未知，须先对账")}
        if(result["errcode"]?.toString()?.toLongOrNull()!=0L)FailureLog.state("notification.wecom.rejected","taskId" to task["id"],"providerCode" to result["errcode"]?.toString()?.toLongOrNull())
        return WecomMessageRules.result(result)
    }
}

internal object WecomMessageRules {
    fun body(task:Map<String,Any?>,entry:String,member:String,agentId:Long):Map<String,Any?> =
        // Normal cards show their content in the conversation, without a confidential-message interstitial.
        mapOf("touser" to member,"msgtype" to "textcard","agentid" to agentId,"safe" to 0,
            "enable_duplicate_check" to 1,"duplicate_check_interval" to 1800,"textcard" to card(task,entry))

    fun card(task:Map<String,Any?>,entry:String):Map<String,Any?> {
        if(task["eventType"] in com.zz.platform.sd.hr.offer.OfferApprovalNotificationRules.events)
            return com.zz.platform.sd.hr.offer.OfferApprovalNotificationRules.card(task,entry)
        val payload=RecruitmentDb.jsonMap(task["payload"])
        val link=EmployeeNotificationLinks.link(task,entry)
        val title=payload["title"]?.toString()?.takeIf{it.isNotBlank()}?:"招聘系统通知"
        val text=if(payload.containsKey("noticeDetails"))NotificationContent.text(payload)
        else if(payload["meetingTaskId"]!=null&&payload["message"] is String)
            payload["message"].toString().removePrefix("$title\n").removeSuffix("\n查看面试任务：\n$link").removeSuffix("\n面试任务 查看详情 > $link")
        else payload["text"]?.toString().orEmpty()+(payload["meetingUrl"]?.toString()?.let{"\n进入会议：\n"+RecruitmentRules.meetingInvitationLink(it)}?:"")
        return mapOf("title" to limitedText(title,128,false),
            "description" to description(if(payload["arrangementSendId"]!=null)"发送编号："+payload["arrangementSendId"]+"\n"+text else text),
            "url" to link,"btntxt" to "查看详情")
    }

    fun description(text:String):String {
        val prefix="<div class=\"normal\">";val suffix="</div>"
        val lines=text.lines().filter{it.isNotBlank()}
        if(lines.isEmpty())return prefix+suffix
        if(lines.size>6)return prefix+limitedText(text,1024-(prefix+suffix).toByteArray(Charsets.UTF_8).size,true)+suffix
        val budget=1024-(prefix+suffix).toByteArray(Charsets.UTF_8).size-4*(lines.size-1)
        // Reserve space for every populated field, even when the description or address is long.
        val quota=(budget/lines.size).coerceAtLeast(3)
        return prefix+lines.joinToString("<br>"){limitedText(it,quota,true)}+suffix
    }

    /** WeCom limits UTF-8 bytes. Escape before counting so entities and HTML remain whole. */
    private fun limitedText(value:String,maxBytes:Int,html:Boolean):String {
        val parts=value.replace("\r\n","\n").replace('\r','\n').codePoints().toArray().map { point->
            val part=String(Character.toChars(point))
            if(html)when(part){"&"->"&amp;";"<"->"&lt;";">"->"&gt;";"\""->"&quot;";"'"->"&#39;";"\n"->"<br>";else->part}else part
        }
        if(parts.sumOf{it.toByteArray(Charsets.UTF_8).size}<=maxBytes)return parts.joinToString("")
        val result=StringBuilder();var bytes=0
        for(part in parts){val size=part.toByteArray(Charsets.UTF_8).size;if(bytes+size>maxBytes-3)break;result.append(part);bytes+=size}
        return result.append('…').toString()
    }

    fun message(task:Map<String,Any?>,link:String):String {
        val payload=RecruitmentDb.jsonMap(task["payload"])
        if(payload.containsKey("noticeDetails"))return NotificationContent.text(payload)+"\n查看详情 > $link"
        if(payload["meetingTaskId"]!=null&&payload["message"] is String)return payload["message"].toString()
        return payload["title"]?.toString().orEmpty().take(80)+"\n"+
            payload["text"]?.toString().orEmpty().take(500)+(payload["meetingUrl"]?.toString()?.let{"\n进入会议：\n"+RecruitmentRules.meetingInvitationLink(it)}?:"")+"\n通知编号："+task["id"]+
            "\n请登录工作台查看详情：\n"+link
    }
    fun result(response:Map<String,Any?>):NotificationDelivery.Result {
        val code=response["errcode"]?.toString()?.toLongOrNull()
            ?:return NotificationDelivery.Result("unknown","WECOM_RESULT_UNCONFIRMED","企微未返回明确结果，须先对账")
        if(code==0L&&response["invaliduser"].toString() in setOf("null",""))
            return NotificationDelivery.Result("accepted",providerMessageId=response["msgid"]?.toString()?.take(200))
        // Persist numeric provider evidence, without tokens, raw response text or employee identifiers.
        return NotificationDelivery.Result("failed","WECOM_REJECTED","企微拒绝消息（errcode=$code"+
            (if(response["invaliduser"].toString() !in setOf("null",""))"，接收成员无效"else"")+
            "），请核对应用权限、可见范围与服务器IP白名单")
    }
}
