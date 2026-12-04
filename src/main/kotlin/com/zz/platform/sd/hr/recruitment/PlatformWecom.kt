package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.auth.ext.model.ExternalIdentityAccount
import com.zz.platform.sd.auth.ext.repo.ExternalConnectionRepo
import com.zz.platform.sd.auth.ext.repo.ExternalIdentityAccountRepo
import com.zz.platform.sd.auth.ext.service.ExternalConnectionRuntimeService
import com.zz.platform.sd.auth.ext.provider.wecom.WeComTokenService
import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.db.configs
import com.zz.platform.sd.core.db.tables
import com.zz.platform.sd.core.processor.list
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component
import java.net.URI

/** Uses the tenant's platform connection, application credentials and verified identity bindings. */
@Component
class PlatformWecom(private val connections: ExternalConnectionRepo,
                    private val identities: ExternalIdentityAccountRepo,
                    private val runtime: ExternalConnectionRuntimeService) {
    data class Application(val connectionId: Long, val appId: Long, val agentId: Long, val entry: String)

    fun application(): Application {
        val tenant = JobAccess.TENANT
        val connection = connections.listConnections(tenant)
            .filter { it.enabled && it.tenantId == tenant && it.providerType == "wecom" }
            .singleOrNull() ?: JobRules.fail("当前租户须有唯一启用的企业微信连接",503)
        val app = connections.listAuthClients(connection.id,tenant)
            .filter { it.enabled && it.loginEnabled() && it.tenantId == tenant && it.connectionId == connection.id }
            .filter { it.clientCode == (org.noear.solon.Solon.cfg().get("hr.wecom.application-client-code") ?: "hr") }
            .singleOrNull() ?: JobRules.fail("企业微信连接缺少指定的HR应用",503)
        val agent = app.agentId.toLongOrNull()?.takeIf { it > 0 }
            ?: JobRules.fail("平台企微应用AgentID无效",503)
        return Application(connection.id,app.id,agent,PlatformWecomRules.entry(app.callbackUrl))
    }

    fun employeeEntry(app:Application=application()):String = EmployeeNotificationLinks.entry(
        org.noear.solon.Solon.cfg().get("hr.notify.employee-base-url").orEmpty(),app.entry)

    fun ready(capability: String = ""): Boolean = runCatching {
        WecomEnvironment.requireEnabled()
        val app = application()
        runtime.resolveForApi(app.connectionId,app.appId,capability)
    }.isSuccess

    fun requireApi(capability:String):Application {
        WecomEnvironment.requireEnabled()
        val app=application()
        val context=runtime.resolveForApi(app.connectionId,app.appId,capability)
        if(context.tenantId!=JobAccess.TENANT)JobRules.fail("企微连接租户不匹配",503)
        return app
    }

    fun token(app: Application = application(), capability: String = ""): String {
        WecomEnvironment.requireEnabled()
        // resolveForApi does not enforce tenant ownership; the trusted caller must do so.
        val current = application()
        if(current.connectionId != app.connectionId || current.appId != app.appId)
            JobRules.fail("平台企微连接已变化，请重新处理",503)
        val context = runtime.resolveForApi(app.connectionId,app.appId,capability)
        if(context.tenantId != JobAccess.TENANT) JobRules.fail("企微连接租户不匹配",503)
        return WeComTokenService.shared.get(context.externalTenantKey,context.credential("APPLICATION_SECRET"))
    }

    fun corpId(app: Application): String {
        val current = application()
        if (current != app) JobRules.fail("平台企微连接已变化", 503)
        val context = runtime.resolveForApi(app.connectionId, app.appId, "")
        if (context.tenantId != JobAccess.TENANT) JobRules.fail("企微连接租户不匹配", 503)
        return context.externalTenantKey
    }

    fun member(app: Application, userId: Long): String {
        val current = application()
        if(current.connectionId != app.connectionId || current.appId != app.appId)
            JobRules.fail("平台企微连接已变化，请重新处理",503)
        // The identity model omits providerType and link enablement. The connection
        // verifies the provider; check link enablement separately before resolving a recipient.
        val enabled = getSysDb().list(tables("zz_ext_identity_link") { columns("id") }, configs {
            and("connection_id",app.connectionId)
            and("tenant_id",JobAccess.TENANT)
            and("platform_user_id",userId)
            and("is_enabled",1)
        }).map { it["id"].toString().toLong() }.toSet()
        return PlatformWecomRules.member(identities.listByConnection(app.connectionId)
            .filter { it.id in enabled },JobAccess.TENANT,app.connectionId,userId)
    }
}

internal object PlatformWecomRules {
    fun entry(value: String): String {
        val uri = try { URI(value) } catch (_: Exception) { JobRules.fail("平台企微登录入口无效",503) }
        if(uri.scheme != "https" || uri.host == null || uri.userInfo != null || uri.query != null)
            JobRules.fail("平台企微应用须配置正式HTTPS登录回调入口",503)
        return value
    }
    fun member(accounts: List<ExternalIdentityAccount>,tenant: String,connection: Long,user: Long): String {
        val account = accounts.filter { it.tenantId == tenant && it.connectionId == connection &&
            it.platformUserId == user && user > 0 &&
            it.bindStatus == ExternalIdentityAccount.BIND_STATUS_BOUND &&
            it.syncStatus == ExternalIdentityAccount.SYNC_STATUS_ACTIVE && !it.sourceDeleted }.singleOrNull()
            ?: JobRules.fail("员工未唯一关联有效的企业微信成员",503)
        val member = account.externalUserId
        if(member.isBlank() || member.length > 64 || member == "@all" || member.contains('|') || member.any { it.isWhitespace() })
            JobRules.fail("平台关联的企业微信成员ID无效",503)
        return member
    }
}
