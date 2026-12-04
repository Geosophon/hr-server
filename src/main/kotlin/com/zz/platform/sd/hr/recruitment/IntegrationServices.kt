package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.auth.dataset.messageconfig.MessageConfigRepository
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

@Component
class RecruitmentSms(private val repository:MessageConfigRepository){
    fun ready(template:String=Solon.cfg().get("hr.sms.notice-template").orEmpty()):Boolean {
        if(template.isBlank())return false
        val enabled=repository.loadConfig()?.get("sms_enabled").toString() in setOf("1","true")
        val channel=repository.loadChannel("sms")?:return false
        return enabled && channel["tested"].toString() in setOf("1","true")
    }

}

/** HR's own server bridge contract. This is NOT a guessed direct Jiusi API protocol.
 * Disabled until the platform maintainer verifies a bridge endpoint and its exact contract.
 */
@Component
class AgentBridge {
    private val http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build()
    fun ready(kind:String):Boolean {
        if(kind !in setOf("screen","questions","score","media_bootstrap") || !Solon.cfg().getBool("hr.agent.verified-bridge-contract",false) || Solon.cfg().get("hr.agent.api-key").orEmpty().isBlank())return false
        val uri=try{URI(Solon.cfg().get("hr.agent.$kind-url").orEmpty())}catch(_:Exception){return false}
        return uri.scheme=="https" && uri.host=="llm.geosophon.com" && uri.userInfo==null && uri.port in setOf(-1,443)
    }
    fun execute(kind:String,id:String,input:Map<String,Any?>):Map<String,Any?> {
        if(!ready(kind))JobRules.fail("九思执行协议与账号Key尚未接通",503)
        val uri=URI(Solon.cfg().get("hr.agent.$kind-url"))
        if(uri.scheme!="https" || uri.host!="llm.geosophon.com" || uri.userInfo!=null)JobRules.fail("智能体桥接地址未获允许",503)
        val payload=RecruitmentDb.encode(mapOf("requestId" to id,"operation" to kind,"input" to input))
        val request=HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60)).header("Authorization","Bearer "+Solon.cfg().get("hr.agent.api-key")).header("Content-Type","application/json").header("Idempotency-Key",id).POST(HttpRequest.BodyPublishers.ofString(payload)).build()
        val response=http.send(request,HttpResponse.BodyHandlers.ofInputStream())
        return ProviderHttp.json(response,1024*1024,60)
    }
    fun mediaReady():Boolean {
        if(!ready("media_bootstrap") || !Solon.cfg().getBool("hr.media.verified-sdk-contract",false) || Solon.cfg().get("hr.media.callback-key").orEmpty().length<32)return false
        val uri=try{URI(Solon.cfg().get("hr.media.sdk-url").orEmpty())}catch(_:Exception){return false}
        return uri.scheme=="https" && uri.host=="llm.geosophon.com" && uri.userInfo==null && uri.port in setOf(-1,443)
    }
    fun status():Map<String,Any?> =mapOf("screen" to ready("screen"),"questions" to ready("questions"),"score" to ready("score"),"digitalHuman" to mediaReady(),"meetingMode" to "manual","wecom" to false,"note" to "未接通的能力不会返回模拟评分或假发送成功")
}
