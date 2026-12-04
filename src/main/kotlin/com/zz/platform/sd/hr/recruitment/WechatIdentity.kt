package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HttpPaths
import org.noear.solon.annotation.*
import org.noear.solon.core.handle.Context
import com.zz.platform.sd.core.exception.ZZException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

object WechatIdentityRules {
    fun returnPath(value:Any?):String {
        val path=value?.toString()?.ifBlank{"/me"}?:"/me"
        if(path.length>300||!(Regex("/(me|resume|privacy|claim|jobs/[0-9]+|applications/[0-9]+|interview/[0-9]+|live-interview/[0-9]+)(\\?jobId=[0-9]+)?").matches(path)||Regex("/resume\\?(uploadId=[0-9]+(&jobId=[0-9]+)?|jobId=[0-9]+&uploadId=[0-9]+)").matches(path)))JobRules.fail("身份识别回跳入口无效",400)
        return path
    }
    fun identity(value:String,label:String):String=value.also{if(!Regex("[A-Za-z0-9_-]{1,128}").matches(it))JobRules.fail("$label 无效",502)}
}

@Component
class WechatIdentity(private val auth:CandidateAuth,private val platform:PlatformWechat){
    private val http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build()
    private fun configuration():Triple<String,String,String> {
        val account=platform.account()
        return Triple(account.appid,account.secret,platform.webBase())
    }
    private fun callbackUrl():String {
        return platform.callbackUrl()
    }
    fun begin(input:Map<String,Any?>,ctx:Context):Map<String,Any?> {
        CandidateAuthMode.requireProvider("wechat_mp");auth.origin(ctx);JobRules.rejectUnknown(input,setOf("returnTo"));val path=WechatIdentityRules.returnPath(input["returnTo"])
        val (appid,_,_)=configuration();val callback=callbackUrl();val state=auth.hash(auth.secret());val browser=auth.secret()
        RecruitmentDb.tx{db->RecruitmentDb.insert(db,"hr_wechat_oauth_state",mapOf("stateHash" to auth.hash(state),"browserHash" to auth.hash(browser),"appid" to appid,"returnPath" to path,"expiresAt" to RecruitmentDb.now().plusMinutes(10)),RecruitmentDb.system)}
        ctx.headerAdd("Set-Cookie","hr_wechat_state=$browser; Path=${HttpPaths.contextPath}/wechat; HttpOnly; Secure; SameSite=Lax; Max-Age=600")
        ctx.headerSet("Cache-Control","no-store")
        return mapOf("url" to "https://open.weixin.qq.com/connect/oauth2/authorize?appid=$appid&redirect_uri=${URLEncoder.encode(callback,"UTF-8")}&response_type=code&scope=snsapi_base&state=$state#wechat_redirect")
    }
    /** Trusted server-only mapping after the fixed WeChat HTTPS code exchange. No phone matching. */
    fun resolve(appid:String,openid:String,unionid:String?):Long {
        WechatIdentityRules.identity(appid,"AppID");WechatIdentityRules.identity(openid,"OpenID");unionid?.let{WechatIdentityRules.identity(it,"UnionID")}
        return RecruitmentDb.tx{db->
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("hr-wechat:"+auth.hash(appid+":"+openid)))
            val existing=RecruitmentDb.query(db,"select i.candidate_id,c.status from hr_candidate_identity i join hr_candidate c on c.id=i.candidate_id and c.tenant_id=i.tenant_id and c.application_id=i.application_id where i.tenant_id=? and i.application_id=? and i.provider='wechat_mp' and i.appid=? and i.openid=?",RecruitmentDb.scope+listOf(appid,openid)).firstOrNull()
            if(existing!=null){if(existing["status"]!="active")JobRules.fail("应聘资料当前不可用，请联系招聘人员",403);return@tx JobRules.positiveId(existing["candidateId"])}
            val id=RecruitmentDb.insert(db,"hr_candidate",mapOf("phone" to null,"name" to "","profile" to "{}","revision" to 1,"status" to "active"),RecruitmentDb.system)
            RecruitmentDb.insert(db,"hr_candidate_identity",mapOf("candidateId" to id,"provider" to "wechat_mp","appid" to appid,"openid" to openid,"unionid" to unionid),RecruitmentDb.system);id
        }
    }
    internal fun consumeState(appid:String,state:String,browser:String):String {
        return RecruitmentDb.tx{db->val row=RecruitmentDb.query(db,"select id,browser_hash,appid,return_path,expires_at,used_at from hr_wechat_oauth_state where tenant_id=? and application_id=? and state_hash=? for update",RecruitmentDb.scope+auth.hash(state)).firstOrNull()?:JobRules.fail("身份请求已失效",400)
            if(row["appid"]!=appid||row["browserHash"]!=auth.hash(browser)||row["usedAt"]!=null||RecruitmentDb.instant(row["expiresAt"])<=RecruitmentDb.now())JobRules.fail("身份请求已过期或已使用",400)
            RecruitmentDb.update(db,"hr_wechat_oauth_state",JobRules.positiveId(row["id"]),mapOf("usedAt" to RecruitmentDb.now()),RecruitmentDb.system);WechatIdentityRules.returnPath(row["returnPath"])}
    }
    fun callback(ctx:Context){
        CandidateAuthMode.requireProvider("wechat_mp")
        val (appid,secret,base)=configuration();val state=ctx.param("state").orEmpty();val browser=ctx.cookie("hr_wechat_state").orEmpty();val code=ctx.param("code").orEmpty()
        if(!Regex("[a-f0-9]{64}").matches(state)||browser.length !in 40..100||code.length !in 1..512||code.any{it.isWhitespace()})JobRules.fail("微信身份识别请求已失效，请重新进入投递",400)
        val path=consumeState(appid,state,browser)
        val uri=URI("https://api.weixin.qq.com/sns/oauth2/access_token?appid=$appid&secret=${URLEncoder.encode(secret,"UTF-8")}&code=${URLEncoder.encode(code,"UTF-8")}&grant_type=authorization_code")
        val response=try{ProviderHttp.json(http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(12)).GET().build(),HttpResponse.BodyHandlers.ofInputStream()),65536,15)}catch(e:Exception){JobRules.fail("微信身份尚未确认，请重新进入投递",502)}
        if(response["errcode"]?.toString() !in setOf(null,"0")||response["scope"]!="snsapi_base")JobRules.fail("微信身份校验未通过，请重新进入投递",502)
        val openid=response["openid"]?.toString()?:JobRules.fail("微信未返回身份",502)
        val id=resolve(appid,openid,response["unionid"]?.toString());auth.establish(id,appid,ctx)
        ctx.headerAdd("Set-Cookie","hr_wechat_state=; Path=${HttpPaths.contextPath}/wechat; HttpOnly; Secure; SameSite=Lax; Max-Age=0")
        ctx.headerSet("Cache-Control","no-store");ctx.headerSet("Referrer-Policy","no-referrer");ctx.redirect(base+path)
    }
}

@Controller
@Mapping("/wechat")
class WechatCallbackController(private val identity:WechatIdentity){
    @Get @Mapping("/callback")
    fun callback(){val ctx=Context.current();try{identity.callback(ctx)}catch(e:ZZException){FailureLog.request("wechat.identity.callback.failed",e);ctx.status(e.code);ctx.contentType("text/plain; charset=utf-8");ctx.output(e.message)}catch(e:Exception){FailureLog.error("wechat.identity.callback.failed",e);ctx.status(503);ctx.output("微信身份识别暂未完成，请重新进入投递")}}
}
