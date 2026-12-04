package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.Solon
import java.time.Duration

object CandidateAuthMode {
    fun parse(value:String):String=when(value){
        "openid"->"wechat_mp"
        "sms"->"phone_sms"
        else->JobRules.fail("hr.candidate.auth-mode 仅支持 openid 或 sms",503)
    }
    fun sessionLifetime(provider:String):Duration=when(provider){
        "phone_sms"->Duration.ofDays(30)
        "wechat_mp"->Duration.ofHours(8)
        else->JobRules.fail("身份验证方式无效",401)
    }
    fun provider()=parse(Solon.cfg().get("hr.candidate.auth-mode","openid"))
    fun requireProvider(value:String,selected:String=provider()){if(value!=selected)JobRules.fail("身份验证方式已变更，请重新验证",401)}
}
