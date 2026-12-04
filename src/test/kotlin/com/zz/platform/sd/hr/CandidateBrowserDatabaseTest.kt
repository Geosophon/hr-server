package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.CandidateRoutes
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import org.noear.solon.core.handle.ContextEmpty
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.TimeUnit
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class CandidateBrowserDatabaseTest {
    @Test fun `retired sms endpoints reject requests and historical sms sessions cannot access candidate data`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38086","--server.context-path=/hr/hr-server-test","--dubbo.protocol.port=22227","--hr.worker.enabled=false","--hr.agent-queue.enabled=false","--solon.env=test"))
        val redis=Solon.context().getBean(org.redisson.api.RedissonClient::class.java)
        val auth=Solon.context().getBean(CandidateAuth::class.java)
        var candidate:Long?=null
        val stateHashes=mutableListOf<String>()
        try {
            val platform=Solon.context().getBean(PlatformWechat::class.java)
            val account=platform.account()
            assertTrue(account.appid.startsWith("wx"));assertTrue(account.secret.isNotBlank())
            assertEquals("https://www.example.invalid/hr/hr-h5-test",platform.webBase())
            assertEquals("https://www.example.invalid/hr/hr-server-test/wechat/callback",platform.callbackUrl())
            val browser=ContextEmpty();browser.headerMap().put("Origin","http://localhost:1239")
            val identity=Solon.context().getBean(WechatIdentity::class.java)
            val entry=URI(identity.begin(mapOf("returnTo" to "/resume?jobId=123"),browser)["url"].toString())
            val params=entry.rawQuery.split('&').associate{val pair=it.split('=',limit=2);pair[0] to java.net.URLDecoder.decode(pair[1],"UTF-8")}
            val state=requireNotNull(params["state"]);stateHashes+=auth.hash(state)
            assertEquals("open.weixin.qq.com",entry.host);assertEquals("/connect/oauth2/authorize",entry.path)
            assertEquals(account.appid,params["appid"]);assertEquals(platform.callbackUrl(),params["redirect_uri"]);assertEquals("snsapi_base",params["scope"])
            val browserToken=browser.headerOfResponse("Set-Cookie").substringAfter('=').substringBefore(';')
            assertEquals("/resume?jobId=123",identity.consumeState(account.appid,state,browserToken))
            assertFailsWith<ZZException>{identity.consumeState(account.appid,state,browserToken)}
            val client=HttpClient.newHttpClient()
            for(path in listOf("hr/h5/candidateAuth/captcha","hr/h5/candidateAuth/send","hr/h5/candidateAuth/login")){
                val request=HttpRequest.newBuilder(URI("http://127.0.0.1:38086/hr/hr-server-test/$path")).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString("{}")).build()
                val response=client.send(request,HttpResponse.BodyHandlers.ofString())
                assertEquals(401,response.statusCode(),path);assertTrue(response.body().contains("身份验证方式已变更"))
            }
            val token=auth.secret()
            candidate=RecruitmentDb.tx{db->
                val id=RecruitmentDb.insert(db,"hr_candidate",mapOf("name" to "合成历史短信会话","profile" to "{}","status" to "active","revision" to 1),RecruitmentDb.system)
                RecruitmentDb.insert(db,"hr_candidate_session",mapOf("candidateId" to id,"identityProvider" to "phone_sms","identityAppid" to "hr-h5-phone","tokenHash" to auth.hash(token),"csrfHash" to auth.hash("synthetic"),"expiresAt" to RecruitmentDb.now().plusHours(1)),RecruitmentDb.system)
                id
            }
            val ctx=ContextEmpty();ctx.cookieMap().put(CandidateAuth.COOKIE,token);ctx.headerMap().put("Origin","http://localhost:1239")
            assertEquals(401,assertFailsWith<ZZException>{auth.session(ctx)}.code)
            assertEquals(401,assertFailsWith<ZZException>{auth.authenticate(ctx)}.code)
        } finally {
            stateHashes.forEach{hash->RecruitmentDb.execute("delete from hr_wechat_oauth_state where tenant_id=? and application_id=? and state_hash=?",RecruitmentDb.scope+hash)}
            candidate?.let{id->RecruitmentDb.tx{db->
                RecruitmentDb.execute(db,"delete from hr_candidate_session where tenant_id=? and application_id=? and candidate_id=?",RecruitmentDb.scope+id)
                RecruitmentDb.execute(db,"delete from hr_candidate where tenant_id=? and application_id=? and id=?",RecruitmentDb.scope+id)
            }}
            try{Solon.stopBlock()}finally{redis?.shutdown(0,5,TimeUnit.SECONDS)}
        }
    }
}
