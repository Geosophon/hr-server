package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HttpPaths
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import org.noear.solon.core.handle.Context
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Component
class CandidateAuth(private val platform:PlatformWechat) {
    private val rng=SecureRandom()
    fun secret(bytes:Int=32):String=ByteArray(bytes).also(rng::nextBytes).let{Base64.getUrlEncoder().withoutPadding().encodeToString(it)}
    fun hash(value:String)=MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString(""){"%02x".format(it)}
    internal fun hmac(value:String):String {
        val pepper=Solon.cfg().get("hr.candidate.otp-pepper")?.takeIf{it.length>=32 && !it.startsWith("REPLACE") }?:JobRules.fail("认证服务尚未配置",503)
        return Mac.getInstance("HmacSHA256").run{init(SecretKeySpec(pepper.toByteArray(),"HmacSHA256"));doFinal(value.toByteArray()).joinToString(""){"%02x".format(it)}}
    }
    private fun equal(a:String,b:String)=MessageDigest.isEqual(a.toByteArray(),b.toByteArray())
    fun origin(ctx:Context) {
        val origin=ctx.header("Origin")
        if(origin!=null && origin !in Solon.cfg().getList("hr.candidate.origins"))JobRules.fail("请求来源不允许",403)
    }
    fun privacy():Map<String,Any?> = RecruitmentDb.query("select id,version_no,snapshot::text as snapshot from hr_recruitment_policy where tenant_id=? and application_id=? and kind='privacy' and status='published' order by version_no desc limit 1",RecruitmentDb.scope).firstOrNull()?.let{it+RecruitmentDb.jsonMap(it["snapshot"])}?:JobRules.fail("招聘告知尚未发布",503)
    fun establish(candidateId:Long,appid:String,ctx:Context,provider:String="wechat_mp"):Map<String,Any?> {
        CandidateAuthMode.requireProvider(provider)
        val lifetime=CandidateAuthMode.sessionLifetime(provider)
        val token=secret();val tokenHash=hash(token);val csrf=hmac("csrf:$tokenHash")
        RecruitmentDb.tx{db->val candidate=RecruitmentDb.row(db,"hr_candidate",candidateId,"id,name,status",true);if(candidate["status"]!="active")JobRules.fail("应聘资料不可用",403)
            RecruitmentDb.insert(db,"hr_candidate_session",mapOf("identityProvider" to provider,"identityAppid" to appid,"candidateId" to candidateId,"tokenHash" to tokenHash,"csrfHash" to hash(csrf),"expiresAt" to RecruitmentDb.now().plusSeconds(lifetime.seconds)),RecruitmentDb.Actor(candidateId,candidate["name"].toString().ifBlank{"候选人"},"candidate"))}
        cookie(ctx,token,lifetime.seconds.toInt());return mapOf("candidateId" to candidateId.toString(),"csrf" to csrf,"identityProvider" to provider)
    }
    fun acceptPrivacy(input:Map<String,Any?>,ctx:Context):Map<String,Any?> {
        JobRules.rejectUnknown(input,setOf("privacyVersion","accepted"));val person=authenticate(ctx);val current=privacy()
        if(input["accepted"]!=true||input["privacyVersion"].toString()!=current["id"].toString())JobRules.fail("请核对并同意当前招聘资料告知",400)
        RecruitmentDb.tx{db->RecruitmentDb.row(db,"hr_candidate",person.id,"id",true)
            if(RecruitmentDb.query(db,"select id from hr_consent where tenant_id=? and application_id=? and candidate_id=? and policy_id=? and purpose='recruitment' and accepted=true",RecruitmentDb.scope+listOf(person.id,JobRules.positiveId(current["id"]))).isEmpty())RecruitmentDb.insert(db,"hr_consent",mapOf("candidateId" to person.id,"policyId" to JobRules.positiveId(current["id"]),"purpose" to "recruitment","accepted" to true),RecruitmentDb.Actor(person.id,person.name,"candidate"))}
        return mapOf("ok" to true)
    }
    fun authenticate(ctx:Context,requireCsrf:Boolean=true):CandidateHolder.Principal {
        origin(ctx);val token=ctx.cookie(COOKIE)?.takeIf{it.length in 40..100}?:JobRules.fail("请先验证本人身份",401)
        val row=RecruitmentDb.query("select s.id,s.candidate_id,s.csrf_hash,s.identity_provider,s.identity_appid,c.name from hr_candidate_session s join hr_candidate c on c.id=s.candidate_id and c.tenant_id=s.tenant_id and c.application_id=s.application_id where s.tenant_id=? and s.application_id=? and s.token_hash=? and s.revoked_at is null and s.expires_at>? and c.status='active'",RecruitmentDb.scope+listOf(hash(token),RecruitmentDb.now())).firstOrNull()?:JobRules.fail("身份已过期，请重新验证",401)
        CandidateAuthMode.requireProvider(row["identityProvider"].toString())
        if(row["identityProvider"]=="wechat_mp" && row["identityAppid"]!=platform.account().appid)JobRules.fail("微信身份来源已变化，请从公众号重新进入",401)
        if(row["identityProvider"]=="phone_sms" && row["identityAppid"]!="phone")JobRules.fail("手机号身份已过期，请重新验证",401)
        if(requireCsrf && !equal(row["csrfHash"].toString(),hash(ctx.header("X-HR-CSRF").orEmpty())))JobRules.fail("请求校验失败，请刷新登录状态",403)
        return CandidateHolder.Principal(JobRules.positiveId(row["candidateId"]),row["name"].toString().ifBlank{"候选人"},JobRules.positiveId(row["id"]),row["identityProvider"].toString())
    }
    fun session(ctx:Context):Map<String,Any?> {
        ctx.headerSet("Cache-Control","no-store")
        val person=authenticate(ctx,false)
        val tokenHash=hash(ctx.cookie(COOKIE))
        return mapOf("candidateId" to person.id.toString(),"csrf" to hmac("csrf:$tokenHash"),"identityProvider" to person.identityProvider,"developmentOnly" to false)
    }
    fun logout(ctx:Context):Any { val p=authenticate(ctx);RecruitmentDb.tx{db->RecruitmentDb.update(db,"hr_candidate_session",p.sessionId,mapOf("revokedAt" to RecruitmentDb.now()),RecruitmentDb.Actor(p.id,p.name,"candidate"))};cookie(ctx,"",0);return mapOf("ok" to true) }
    private fun cookie(ctx:Context,value:String,age:Int){ctx.headerAdd("Set-Cookie","$COOKIE=$value; Path=${HttpPaths.contextPath.ifEmpty { "/" }}; HttpOnly; SameSite=Lax; Max-Age=$age"+if(Solon.cfg().getBool("hr.candidate.cookie-secure",true))"; Secure" else "")}
    companion object { const val COOKIE="hr_candidate" }
}
