package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.logging.FailureLog
import com.zz.platform.sd.hr.settings.SmsSettingsService
import org.noear.solon.annotation.Component
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Aliyun RPC 2017-05-25. Signed parameters stay in the POST body, never in URLs or logs. */
internal object AliyunSmsProtocol {
    fun encode(value:String):String=URLEncoder.encode(value,"UTF-8").replace("+","%20").replace("*","%2A").replace("%7E","~")
    fun canonical(parameters:Map<String,String>):String=parameters.toSortedMap().entries.joinToString("&"){encode(it.key)+"="+encode(it.value)}
    fun signature(parameters:Map<String,String>,secret:String,method:String="POST"):String {
        val mac=Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec((secret+"&").toByteArray(Charsets.UTF_8),"HmacSHA1"))
        return Base64.getEncoder().encodeToString(mac.doFinal((method+"&%2F&"+encode(canonical(parameters))).toByteArray(Charsets.UTF_8)))
    }
    fun parameters(accessKey:String,signName:String,template:String,phone:String,variables:Map<String,String>,
                   timestamp:Instant=Instant.now(),nonce:String=UUID.randomUUID().toString()):Map<String,String> = linkedMapOf(
        "AccessKeyId" to accessKey,"Action" to "SendSms","Version" to "2017-05-25","Format" to "JSON",
        "RegionId" to "cn-hangzhou","SignatureMethod" to "HMAC-SHA1","SignatureVersion" to "1.0",
        "SignatureNonce" to nonce,"Timestamp" to timestamp.truncatedTo(ChronoUnit.SECONDS).toString(),
        "PhoneNumbers" to phone,"SignName" to signName,"TemplateCode" to template,
        "TemplateParam" to RecruitmentDb.encode(variables))

    fun request(parameters:Map<String,String>,secret:String):HttpRequest {
        val body=canonical(parameters+mapOf("Signature" to signature(parameters,secret)))
        return HttpRequest.newBuilder(URI("https://dysmsapi.aliyuncs.com/"))
            .timeout(Duration.ofSeconds(12)).header("Content-Type","application/x-www-form-urlencoded; charset=UTF-8")
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
    }

    fun loginVariables(code:String,expireMin:Int,codeName:String,expireName:String):Map<String,String> {
        if(!Regex("[A-Za-z_][A-Za-z0-9_]{0,63}").matches(codeName) ||
            (expireName.isNotBlank() && (!Regex("[A-Za-z_][A-Za-z0-9_]{0,63}").matches(expireName)||expireName==codeName)))
            JobRules.fail("阿里云短信模板变量配置无效",503)
        return linkedMapOf(codeName to CandidatePhoneAuthRules.code(code)).apply{if(expireName.isNotBlank())put(expireName,expireMin.toString())}
    }

    data class Result(val accepted:Boolean,val code:String?,val requestId:String?,val bizId:String?)
    fun result(status:Int,body:Map<String,Any?>):Result {
        fun safe(name:String)=body[name]?.toString()?.takeIf{Regex("[A-Za-z0-9_.-]{1,160}").matches(it)}
        return Result(status in 200..299 && body["Code"]=="OK",safe("Code"),safe("RequestId"),safe("BizId"))
    }
}

@Component
class AliyunSms(private val settings:SmsSettingsService) {
    private val http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER).build()
    fun requireLoginConfigured() {
        settings.runtime().requireReady()
    }
    fun sendLogin(phone:String,code:String,expireMin:Int):Boolean {
        val config=settings.runtime().also{it.requireReady()}
        val parameters=AliyunSmsProtocol.parameters(config.accessKeyId,config.signName,
            config.templateCode,CandidatePhoneAuthRules.phone(phone),
            AliyunSmsProtocol.loginVariables(code,expireMin,config.codeParam,config.expireParam))
        val request=AliyunSmsProtocol.request(parameters,config.accessKeySecret)
        // SendSms is not idempotent: never retry an ambiguous request automatically.
        return try {
            val response=http.send(request,HttpResponse.BodyHandlers.ofInputStream())
            val result=AliyunSmsProtocol.result(response.statusCode(),ProviderHttp.json(response,65536,12))
            if(!result.accepted)FailureLog.state("sms.aliyun.rejected","providerCode" to result.code,"requestId" to result.requestId)
            result.accepted
        }catch(e:InterruptedException){Thread.currentThread().interrupt();FailureLog.warn("sms.aliyun.interrupted",e);false}
        catch(e:Exception){FailureLog.warn("sms.aliyun.unconfirmed",e);false}
    }
}
