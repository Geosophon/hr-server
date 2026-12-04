package com.zz.platform.sd.hr.security

import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.Solon
import org.noear.solon.core.handle.Context
import java.security.MessageDigest
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object RtcProtocolAuth {
    val paths=setOf("rtc/internal/claim","rtc/internal/event","rtc/webhook")
    fun sign(key:String,time:Long,nonce:String,path:String,body:String):String=Mac.getInstance("HmacSHA256").run{init(SecretKeySpec(key.toByteArray(),"HmacSHA256"));doFinal("$time\n$nonce\n$path\n$body".toByteArray()).joinToString(""){"%02x".format(it)}}
    fun verify(c:Context,path:String) {
        if(!Solon.cfg().getBool("hr.livekit.enabled",false))JobRules.fail("媒体协议服务未启用",503)
        if(c.method()!="POST")JobRules.fail("请使用POST",405)
        if(c.body().toByteArray().size>131072)JobRules.fail("协议请求过大",413)
        if(path=="rtc/webhook")return // SDK verifies signature plus raw-body digest in the controller.
        val key=Solon.cfg().get("hr.rtcTranscription.callback-key").orEmpty();if(key.length<32)JobRules.fail("转写服务认证未配置",503)
        val time=c.header("X-HR-Timestamp")?.toLongOrNull()?:JobRules.fail("缺少协议时间",401)
        if(kotlin.math.abs(Instant.now().epochSecond-time)>60)JobRules.fail("协议请求已过期",401)
        val nonce=c.header("X-HR-Nonce").orEmpty();if(!Regex("[a-zA-Z0-9-]{16,100}").matches(nonce))JobRules.fail("协议nonce无效",401)
        val expected=sign(key,time,nonce,path,c.body())
        if(!MessageDigest.isEqual(expected.toByteArray(),c.header("X-HR-Signature").orEmpty().toByteArray()))JobRules.fail("协议签名无效",401)
        RecruitmentDb.tx{db->val exists=RecruitmentDb.query(db,"select id from hr_rtc_event where event_key=?",listOf("nonce-$nonce"))
            if(exists.isNotEmpty())JobRules.fail("协议请求已处理",409)
            RecruitmentDb.insert(db,"hr_rtc_event",mapOf("eventKey" to "nonce-$nonce","kind" to "nonce","payload" to "{}","expiresAt" to RecruitmentDb.now().plusMinutes(5)),RecruitmentDb.system)}
    }
}
