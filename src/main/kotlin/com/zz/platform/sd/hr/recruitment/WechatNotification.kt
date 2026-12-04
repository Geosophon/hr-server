package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object WechatTemplateRules {
    fun body(template:Map<String,Any?>,openid:String,url:String,taskId:String,values:Map<String,String>):Map<String,Any?> {
        val id=template["templateId"]?.toString().orEmpty()
        if(!Regex("[A-Za-z0-9_-]{10,200}").matches(id))JobRules.fail("公众号通知模板尚未配置",503)
        val fields=RecruitmentDb.jsonMap(template["fields"])
        if(fields.isEmpty()||fields.size>10)JobRules.fail("公众号模板字段尚未配置",503)
        val data=fields.mapValues{(key,source)->
            if(!Regex("(thing|time|date|character_string|number|phrase)[0-9]+").matches(key)||source !in setOf("title","time","reference"))JobRules.fail("公众号模板字段映射无效",503)
            val value=values[source]?.takeIf{it.isNotBlank()}?:JobRules.fail("本通知缺少模板所需字段",503)
            val limit=when{key.startsWith("thing")->20;key.startsWith("phrase")->5;else->32}
            if(value.codePointCount(0,value.length)>limit)JobRules.fail("公众号模板字段超出限制",503)
            mapOf("value" to value)
        }
        return mapOf("touser" to openid,"template_id" to id,"url" to url,"data" to data,"client_msg_id" to taskId)
    }
}

/** Stable token + official template send. No fake delivery receipt or automatic resend on unknown. */
@Component
class WechatNotification(private val platform:PlatformWechat) {
    private val http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build()
    private var token="";private var tokenApp="";private var tokenExpires=Instant.EPOCH
    private fun templatesReady():Boolean=Solon.cfg().getBool("hr.wechat.message.enabled",false)&&Solon.cfg().get("hr.wechat.message.templates-json").orEmpty().let{it.isNotBlank()&&it!="{}"}
    fun ready():Boolean=templatesReady()&&platform.ready()
    private fun endpoint(operation:String):URI {
        val override=Solon.cfg().get("hr.wechat.message.test-base-url").orEmpty()
        if(override.isNotBlank()){
            val test=URI(override)
            if(Solon.cfg().get("solon.env")!="test"||test.scheme!="http"||test.host!="127.0.0.1"||test.userInfo!=null||test.query!=null)JobRules.fail("公众号测试端点无效",503)
            return URI(override.trimEnd('/')+"/cgi-bin/$operation")
        }
        return URI("https://api.weixin.qq.com/cgi-bin/$operation")
    }
    @Synchronized private fun accessToken(account:PlatformWechat.Account):String {
        val app=account.appid
        if(token.isNotBlank()&&tokenApp==app&&tokenExpires>Instant.now())return token
        val body=mapOf("grant_type" to "client_credential","appid" to app,"secret" to account.secret,"force_refresh" to false)
        val request=HttpRequest.newBuilder(endpoint("stable_token")).timeout(Duration.ofSeconds(12)).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(RecruitmentDb.encode(body))).build()
        val data=ProviderHttp.json(http.send(request,HttpResponse.BodyHandlers.ofInputStream()),65536,15)
        if(data["errcode"]?.toString() !in setOf(null,"0"))JobRules.fail("公众号鉴权暂未通过",503)
        val value=data["access_token"]?.toString()?.takeIf{it.length in 10..2048}?:JobRules.fail("公众号鉴权返回无效",503)
        val expires=data["expires_in"]?.toString()?.toLongOrNull()?.takeIf{it in 1..7200}?:JobRules.fail("公众号鉴权有效期无效",503)
        token=value;tokenApp=app;tokenExpires=Instant.now().plusSeconds((expires-120).coerceAtLeast(1));return value
    }
    fun deliver(task:Map<String,Any?>):NotificationDelivery.Result {
        if(!templatesReady())return NotificationDelivery.Result("blocked","WECHAT_NOT_CONFIGURED","公众号通知参数与模板尚未配置")
        val account=try{platform.account()}catch(_:Exception){return NotificationDelivery.Result("blocked","WECHAT_NOT_CONFIGURED","平台公众号账号尚未配置")}
        val base=try{platform.webBase()}catch(_:Exception){return NotificationDelivery.Result("blocked","WECHAT_ENTRY_INVALID","公众号通知入口需要可信HTTPS地址")}
        return deliver(task,account,base)
    }
    /** Explicit synthetic account/entry for isolated protocol tests; never selected by request input. */
    internal fun deliver(task:Map<String,Any?>,account:PlatformWechat.Account,base:String):NotificationDelivery.Result {
        val recipient=JobRules.positiveId(task["recipientId"]);val appid=account.appid
        val identity=RecruitmentDb.query("select i.openid from hr_candidate_identity i join hr_candidate c on c.id=i.candidate_id and c.tenant_id=i.tenant_id and c.application_id=i.application_id where i.tenant_id=? and i.application_id=? and i.candidate_id=? and i.provider='wechat_mp' and i.appid=? and c.status='active'",RecruitmentDb.scope+listOf(recipient,appid)).singleOrNull()?:return NotificationDelivery.Result("blocked","WECHAT_IDENTITY_UNBOUND","应聘者尚未关联本公众号身份")
        val templates=try{RecruitmentDb.jsonMap(Solon.cfg().get("hr.wechat.message.templates-json"))}catch(e:Exception){FailureLog.warn("notification.wechat.template.failed",e,"taskId" to task["id"]);return NotificationDelivery.Result("blocked","WECHAT_TEMPLATE_INVALID","公众号模板字段配置无效")}
        val template=RecruitmentDb.jsonMap(templates[if(task["eventType"]==MeetingArrangementDispatch.EVENT)"meeting_ready"else task["eventType"]?.toString()]?:templates["default"])
        val uri=URI(base)
        if(uri.scheme!="https"||uri.host==null||uri.userInfo!=null||uri.query!=null||uri.fragment!=null)return NotificationDelivery.Result("blocked","WECHAT_ENTRY_INVALID","公众号通知入口需要可信HTTPS地址")
        val appId=JobRules.positiveId(task["applicationRecordId"])
        if(RecruitmentDb.query("select id from hr_application where tenant_id=? and application_id=? and id=? and candidate_id=?",RecruitmentDb.scope+listOf(appId,recipient)).isEmpty())return NotificationDelivery.Result("cancelled","RECIPIENT_CHANGED","投递归属已变化，不向旧接收人发送")
        val appointment=task["appointmentId"]?.let{RecruitmentDb.row(RecruitmentDb.db(),"hr_appointment",JobRules.positiveId(it),"id,start_at")}
        val noticeTime=appointment?.get("startAt")?:task["offerVersionId"]?.let{RecruitmentDb.row(RecruitmentDb.db(),"hr_offer_version",JobRules.positiveId(it),"id,expires_at")["expiresAt"]}
        val time=noticeTime?.let{RecruitmentDb.instant(it).atOffset(java.time.ZoneOffset.UTC).atZoneSameInstant(ZoneId.of("Asia/Shanghai")).format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))}.orEmpty()
        val title=RecruitmentDb.jsonMap(task["payload"])["title"]?.toString().orEmpty().let{if(it.codePointCount(0,it.length)>20)it.substring(0,it.offsetByCodePoints(0,20))else it}
        val body=try{WechatTemplateRules.body(template,identity["openid"].toString(),"$base/applications/$appId",task["id"].toString(),mapOf("title" to title,"time" to time,"reference" to task["id"].toString()))}catch(e:Exception){FailureLog.warn("notification.wechat.template.failed",e,"taskId" to task["id"]);return NotificationDelivery.Result("blocked","WECHAT_TEMPLATE_INVALID","本通知的模板或必需字段未就绪")}
        val authorization=try{accessToken(account)}catch(e:Exception){FailureLog.warn("notification.wechat.auth.failed",e,"taskId" to task["id"]);return NotificationDelivery.Result("blocked","WECHAT_AUTH_UNAVAILABLE","公众号鉴权未就绪，未提交消息")}
        val request=HttpRequest.newBuilder(URI(endpoint("message/template/send").toString()+"?access_token="+URLEncoder.encode(authorization,"UTF-8"))).timeout(Duration.ofSeconds(12)).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(RecruitmentDb.encode(body))).build()
        val result=try{ProviderHttp.json(http.send(request,HttpResponse.BodyHandlers.ofInputStream()),65536,15)}catch(e:Exception){FailureLog.warn("notification.wechat.send.failed",e,"taskId" to task["id"]);return NotificationDelivery.Result("unknown","WECHAT_RESULT_UNKNOWN","公众号发送结果未知，请先核查，不自动重发")}
        if(result["errcode"]?.toString()?.toLongOrNull()!=0L)FailureLog.state("notification.wechat.rejected","taskId" to task["id"],"providerCode" to result["errcode"]?.toString()?.toLongOrNull())
        return if(result["errcode"].toString()=="0"&&result["msgid"]!=null)NotificationDelivery.Result("accepted",providerMessageId=result["msgid"].toString().take(200))else NotificationDelivery.Result("failed","WECHAT_REJECTED","公众号未接受消息，请核查关注状态、模板权限与配置")
    }
}
