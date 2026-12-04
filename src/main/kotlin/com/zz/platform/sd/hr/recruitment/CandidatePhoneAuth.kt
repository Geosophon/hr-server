package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component
import org.noear.solon.core.handle.Context
import org.redisson.api.RedissonClient
import org.redisson.client.codec.StringCodec
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Duration

object CandidatePhoneAuthRules {
    fun phone(value:String):String=value.also{if(!Regex("1[3-9][0-9]{9}").matches(it))JobRules.fail("请输入正确的手机号",400)}
    fun challenge(value:String):String=value.also{if(!Regex("[A-Za-z0-9_-]{43}").matches(it))JobRules.fail("验证码请求无效",400)}
    fun code(value:String):String=value.also{if(!Regex("[0-9]{6}").matches(it))JobRules.fail("验证码格式错误",400)}
}

@Component
class CandidatePhoneAuth(private val auth:CandidateAuth,private val captcha:CandidateCaptcha,private val redis:RedissonClient,private val sms:AliyunSms){
    private val rng=SecureRandom()
    private fun phone(input:Map<String,Any?>):String=CandidatePhoneAuthRules.phone(RecruitmentRules.text(input,"phone",11,true))
    private fun check(ctx:Context){CandidateAuthMode.requireProvider("phone_sms");auth.origin(ctx);ctx.headerSet("Cache-Control","no-store")}
    private fun key(value:String)="hr:${RecruitmentDb.scope.joinToString(":")}:phone-auth:${auth.hash(value)}"
    fun captcha(input:Map<String,Any?>,ctx:Context):Any{check(ctx);JobRules.rejectUnknown(input,setOf("phone"));return captcha.issue(phone(input),ctx)}
    private fun limit(value:String,max:Long,seconds:Long){
        val count=redis.getAtomicLong(key(value));val n=count.incrementAndGet();if(n==1L)count.expire(Duration.ofSeconds(seconds))
        if(n>max)JobRules.fail("验证码请求过于频繁，请稍后重试",429)
    }
    fun send(input:Map<String,Any?>,ctx:Context):Any{
        check(ctx);JobRules.rejectUnknown(input,setOf("phone","captchaId","captchaTrack"));val phone=phone(input)
        captcha.verify(input,phone,ctx)
        sms.requireLoginConfigured()
        limit("cooldown:$phone",1,60);limit("phone:$phone",10,3600);limit("ip:${ctx.realIp()}",30,3600)
        val challenge=auth.secret();val code="%06d".format(rng.nextInt(1000000));val bucket=redis.getBucket<String>(key("otp:$challenge"),StringCodec.INSTANCE)
        val digest=auth.hmac("otp:$phone:$challenge:$code")
        // Store only a keyed digest. A challenge is valid only after explicit provider acceptance.
        if(!sms.sendLogin(phone,code,5))JobRules.fail("验证码发送未确认，请稍后重试",502)
        redis.getBucket<String>(key("latest:$phone"),StringCodec.INSTANCE).set(challenge,Duration.ofMinutes(5))
        bucket.set(digest,Duration.ofMinutes(5))
        return mapOf("challengeId" to challenge,"expiresIn" to 300,"retryAfter" to 60)
    }
    fun login(input:Map<String,Any?>,ctx:Context):Any{
        check(ctx);JobRules.rejectUnknown(input,setOf("phone","challengeId","code"));val phone=phone(input)
        val challenge=CandidatePhoneAuthRules.challenge(RecruitmentRules.text(input,"challengeId",43,true));val code=CandidatePhoneAuthRules.code(RecruitmentRules.text(input,"code",6,true))
        val lock=redis.getLock(key("lock:$challenge"));lock.lock()
        try{
            val bucket=redis.getBucket<String>(key("otp:$challenge"),StringCodec.INSTANCE)
            val digest=bucket.get();val latest=redis.getBucket<String>(key("latest:$phone"),StringCodec.INSTANCE).get()
            if(digest==null||latest!=challenge)JobRules.fail("验证码已过期，请重新获取",400)
            limit("attempt:$challenge",5,300)
            if(!MessageDigest.isEqual(digest.toByteArray(),auth.hmac("otp:$phone:$challenge:$code").toByteArray()))JobRules.fail("验证码错误",400)
            bucket.delete()
        }finally{lock.unlock()}
        val id=RecruitmentDb.tx{db->
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf(key("candidate:$phone")))
            val existing=RecruitmentDb.query(db,"select candidate_id from hr_candidate_identity where tenant_id=? and application_id=? and provider='phone_sms' and appid='phone' and openid=?",RecruitmentDb.scope+auth.hash(phone)).firstOrNull()
            if(existing!=null)return@tx JobRules.positiveId(existing["candidateId"])
            // Contact numbers on a WeChat resume are not proof of phone identity; never merge by contact phone.
            val candidate=RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to null,"contactPhone" to phone,"name" to "","profile" to "{}","revision" to 1,"status" to "active"),RecruitmentDb.system)
            RecruitmentDb.insert(db,"hr_candidate_identity",mapOf("candidateId" to candidate,"provider" to "phone_sms","appid" to "phone","openid" to auth.hash(phone)),RecruitmentDb.system);candidate
        }
        return auth.establish(id,"phone",ctx,"phone_sms")
    }
}
