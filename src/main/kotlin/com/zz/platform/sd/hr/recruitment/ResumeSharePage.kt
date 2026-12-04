package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.logging.FailureLog
import org.noear.solon.annotation.Component
import org.noear.solon.annotation.Controller
import org.noear.solon.annotation.Mapping
import org.noear.solon.core.handle.Context
import org.redisson.api.RedissonClient
import org.redisson.client.codec.StringCodec
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant

@Component
class ResumeShareMenus(private val wecom: PlatformWecom, private val redis: RedissonClient) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    companion object {
        fun signature(ticket: String, nonce: String, timestamp: Long, url: String): String = MessageDigest.getInstance("SHA-1").digest("jsapi_ticket=$ticket&noncestr=$nonce&timestamp=$timestamp&url=${url.substringBefore('#')}".toByteArray()).joinToString("") { "%02x".format(it) }
    }
    private fun ticket(app: PlatformWecom.Application): String {
        val cacheKey = "hr:${RecruitmentDb.scope.joinToString(":")}:resume-share:corp-ticket:${app.connectionId}:${app.appId}:${wecom.corpId(app)}"
        val bucket = redis.getBucket<String>(cacheKey, StringCodec.INSTANCE)
        bucket.get()?.let { return it }
        val lock = redis.getLock("$cacheKey:lock")
        if (!lock.tryLock(5, 15, java.util.concurrent.TimeUnit.SECONDS)) JobRules.fail("企微菜单签名暂时繁忙", 503)
        try {
            bucket.get()?.let { return it }
            val authorization = URLEncoder.encode(wecom.token(app), "UTF-8")
            val response = http.send(HttpRequest.newBuilder(URI("https://qyapi.weixin.qq.com/cgi-bin/get_jsapi_ticket?access_token=$authorization")).timeout(Duration.ofSeconds(7)).GET().build(), HttpResponse.BodyHandlers.ofInputStream())
            val data = ProviderHttp.json(response, 8192, 7)
            val value = data["ticket"]?.toString().orEmpty()
            val ttl = data["expires_in"]?.toString()?.toLongOrNull()
            if (data["errcode"].toString() != "0" || value.isBlank() || value.length > 512 || ttl == null || ttl <= 120) JobRules.fail("企微页面菜单签名暂不可用", 503)
            bucket.set(value, Duration.ofSeconds((ttl - 120).coerceAtMost(7080)))
            return value
        } finally { if (lock.isHeldByCurrentThread) lock.unlock() }
    }
    fun script(url: String, nonce: String): String {
        val app = wecom.application(); val timestamp = Instant.now().epochSecond
        val signing = ResumeShareRules.token()
        val data = RecruitmentDb.encode(mapOf("corpId" to wecom.corpId(app), "timestamp" to timestamp, "nonceStr" to signing, "signature" to signature(ticket(app), signing, timestamp, url), "url" to url)).replace("<", "\\u003c").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        return """<script nonce="$nonce">
(function(){var panel=document.getElementById('snapshot'),error=document.getElementById('menu-error');panel.hidden=true;
var done=false,timer=setTimeout(failed,10000);function failed(){if(done)return;done=true;clearTimeout(timer);panel.hidden=true;error.style.display='block';}
var script=document.createElement('script');script.src='https://wwcdn.weixin.qq.com/node/wework/wwopen/js/wecom-jssdk-2.4.0.js';script.onerror=failed;
script.onload=function(){try{var c=$data;ww.register({corpId:c.corpId,jsApiList:['hideAllNonBaseMenuItem'],getConfigSignature:function(url){if(url.split('#')[0]!==c.url)throw Error('页面地址已变化');return {timestamp:c.timestamp,nonceStr:c.nonceStr,signature:c.signature};}});
ww.hideAllNonBaseMenuItem().then(function(result){if(result.errMsg!=='hideAllNonBaseMenuItem:ok'){failed();return;}if(done)return;done=true;clearTimeout(timer);panel.hidden=false;}).catch(failed);}catch(e){failed();}};
document.head.appendChild(script);})();</script>"""
    }
}

@Controller
@Mapping("/resume-shares")
class ResumeSharePage(private val shares: ResumeShareService, private val menus: ResumeShareMenus, private val redis: RedissonClient) {
    @Mapping("/{token}")
    fun view(token: String) {
        val ctx = Context.current()
        ctx.headerSet("Cache-Control", "no-store, private, max-age=0")
        ctx.headerSet("Referrer-Policy", "no-referrer")
        ctx.headerSet("X-Content-Type-Options", "nosniff")
        ctx.headerSet("X-Robots-Tag", "noindex, nofollow, noarchive")
        ctx.headerSet("X-Frame-Options", "DENY")
        ctx.contentType("text/html; charset=utf-8")
        val nonce = ResumeShareRules.token()
        ctx.headerSet("Content-Security-Policy", "default-src 'none'; style-src 'nonce-$nonce'; script-src 'nonce-$nonce' https://wwcdn.weixin.qq.com; base-uri 'none'; form-action 'none'; frame-ancestors 'none'")
        if (ctx.method() !in setOf("GET", "HEAD")) { ctx.status(405); return }
        try {
            if (!ResumeShareRules.validToken(token)) { unavailable(ctx); return }
            val bucket = redis.getAtomicLong("hr:${RecruitmentDb.scope.joinToString(":")}:resume-share:rate:${ResumeShareRules.hash(ctx.realIp().orEmpty())}:${Instant.now().epochSecond / 60}")
            if (bucket.incrementAndGet() == 1L) bucket.expire(Duration.ofSeconds(90))
            if (bucket.get() > 120) { ctx.status(429); ctx.headerSet("Retry-After", "60"); return }
            val row = shares.read(token) ?: run { unavailable(ctx); return }
            if (ctx.method() == "HEAD") return
            val wecom = ctx.userAgent().orEmpty().contains("wxwork", ignoreCase = true)
            val query = ctx.queryString().orEmpty()
            if (query.length > 2048) { unavailable(ctx); return }
            val url = shares.publicBase() + "/resume-shares/" + token + if (query.isEmpty()) "" else "?$query"
            val script = if (wecom) menus.script(url, nonce) else ""
            val document = ResumeShareHtml.document(row["snapshotHtml"].toString(), row["foundTime"], row["expiresAt"], nonce, script)
            ctx.output(if (wecom) document.replace("<main id=\"snapshot\">", "<main id=\"snapshot\" hidden>") else document)
        } catch (e: Exception) {
            FailureLog.request("resume.share.page.failed", e)
            ctx.status(if (e is ZZException && e.code == 429) 429 else 503)
            if (ctx.method() != "HEAD") ctx.output("<!doctype html><meta charset=\"utf-8\"><p>简历分享暂时不可用，请稍后刷新重试。</p>")
        }
    }
    private fun unavailable(ctx: Context) { ctx.status(404); if (ctx.method() != "HEAD") ctx.output(ResumeShareHtml.unavailable()) }
}
