package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.auth.ext.model.ExternalAuthClient
import com.zz.platform.sd.auth.ext.model.ExternalConnection
import com.zz.platform.sd.auth.ext.repo.ExternalConnectionRepo
import com.zz.platform.sd.auth.ext.service.ExternalConnectionRuntimeService
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.HttpPaths
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import java.net.URI

internal object PlatformWechatRules {
    fun connection(rows:List<ExternalConnection>,tenant:String,code:String):ExternalConnection =
        rows.filter{it.tenantId==tenant&&it.providerType=="wechat-mp"&&it.enabled&&it.connectionCode==code}
            .singleOrNull()?:JobRules.fail("请在平台启用指定的时空智子大数据公众号连接",503)

    fun client(rows:List<ExternalAuthClient>,connection:ExternalConnection,code:String):ExternalAuthClient =
        rows.filter{it.tenantId==connection.tenantId&&it.connectionId==connection.id&&it.enabled&&it.loginEnabled()&&it.clientCode==code}
            .singleOrNull()?.also{
                if(it.authFlow!="OAUTH_REDIRECT"||it.scope !in setOf("","snsapi_base"))JobRules.fail("公众号应用须使用静默网页授权",503)
                if(!Regex("wx[A-Za-z0-9]{8,62}").matches(it.appId))JobRules.fail("平台公众号AppID无效",503)
            }?:JobRules.fail("平台公众号缺少指定的启用应用",503)

    fun https(value:String):String {
        val uri=try{URI(value)}catch(_:Exception){JobRules.fail("公众号公网入口无效",503)}
        if(uri.scheme!="https"||uri.host==null||uri.userInfo!=null||uri.query!=null||uri.fragment!=null||uri.normalize()!=uri)
            JobRules.fail("公众号公网入口须为固定HTTPS地址",503)
        return value.trimEnd('/')
    }
}

/** Reads the existing platform account; candidates never become platform employees. */
@Component
class PlatformWechat(private val connections:ExternalConnectionRepo,private val runtime:ExternalConnectionRuntimeService) {
    // Deliberately no data-class toString: the decrypted credential must never be printed.
    class Account(val appid:String,val secret:String)

    fun account():Account {
        val tenant=JobAccess.TENANT
        val connection=PlatformWechatRules.connection(connections.listConnections(tenant),tenant,Solon.cfg().get("hr.wechat.connection-code").orEmpty())
        val client=PlatformWechatRules.client(connections.listAuthClients(connection.id,tenant),connection,Solon.cfg().get("hr.wechat.client-code").orEmpty())
        // The runtime also supports legacy connection credentials. HR requires the exact client scope.
        if(connections.listCredentials(connection.id).count{it.enabled&&it.tenantId==tenant&&it.connectionId==connection.id&&it.authClientId==client.id&&it.secretType=="LOGIN_SECRET"}!=1)
            JobRules.fail("平台公众号应用须配置唯一的登录凭证",503)
        val context=runtime.resolveForState(client.id,0)
        if(context.tenantId!=tenant||context.connectionId!=connection.id||context.providerType!="wechat-mp"||context.appId!=client.appId)
            JobRules.fail("平台公众号配置已变化，请重新进入",503)
        val secret=context.credential("LOGIN_SECRET")
        if(secret.isBlank())JobRules.fail("平台公众号凭证尚未配置",503)
        return Account(context.appId,secret)
    }

    fun webBase():String=PlatformWechatRules.https(Solon.cfg().get("hr.wechat.web-base-url").orEmpty())
    fun callbackUrl():String {
        val origin=PlatformWechatRules.https(Solon.cfg().get("hr.wechat.public-origin").orEmpty())
        if(URI(origin).path.orEmpty().isNotEmpty())JobRules.fail("公众号公网来源不能包含路径",503)
        return origin+HttpPaths.contextPath+"/wechat/callback"
    }
    fun ready():Boolean=runCatching{account();webBase();callbackUrl()}.isSuccess
}
