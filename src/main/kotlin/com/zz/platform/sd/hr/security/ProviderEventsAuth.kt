package com.zz.platform.sd.hr.security

import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.Solon
import org.noear.solon.core.handle.Context
import java.security.MessageDigest
import java.time.Instant
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object ProviderEventsAuth {
    const val PATH="hr/service/interviewProvider/events"
    fun verify(ctx:Context){
        val key=Solon.cfg().get("hr.media.callback-key").orEmpty();if(key.length<32)JobRules.fail("数字人回调未配置",503)
        val timestamp=ctx.header("X-HR-Timestamp")?.toLongOrNull()?:JobRules.fail("回调时间无效",401)
        val current=Instant.now().epochSecond
        if(timestamp<current-300 || timestamp>current+300)JobRules.fail("回调已过期",401)
        val body=ctx.body();if(body.toByteArray(Charsets.UTF_8).size>1024*1024)JobRules.fail("回调内容超限",413)
        val expected=sign(key,timestamp,body)
        if(!MessageDigest.isEqual(expected.toByteArray(),ctx.header("X-HR-Signature").orEmpty().toByteArray()))JobRules.fail("回调签名无效",401)
        ctx.attrSet("hr.provider.verified",true)
    }
    fun sign(key:String,timestamp:Long,body:String):String=Mac.getInstance("HmacSHA256").run{init(SecretKeySpec(key.toByteArray(),"HmacSHA256"));doFinal("$timestamp\n$PATH\n$body".toByteArray()).joinToString(""){"%02x".format(it)}}
}
