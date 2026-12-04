package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.auth.ext.config.ExtLoginProp
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import org.noear.solon.annotation.Init
import org.slf4j.LoggerFactory

/** Instance-local policy; never disable the shared database's connection or application. */
object WecomEnvironment {
    fun enabled(): Boolean {
        val configured = Solon.cfg().get("hr.wecom.api-enabled").orEmpty().trim()
        if (configured.isBlank()) return Solon.cfg().get("solon.env", "dev").trim() != "dev"
        return configured.toBooleanStrictOrNull()
            ?: throw IllegalArgumentException("hr.wecom.api-enabled must be true or false")
    }

    fun requireEnabled() {
        if (!enabled()) JobRules.fail("当前环境已停用企业微信 API，请在服务器环境操作", 503)
    }
}

/** The platform catalog installs providers at @Init(index = 2). Apply policy first. */
@Component
class WecomEnvironmentConfiguration(private val externalLogin: ExtLoginProp) {
    @Init(index = -1000)
    fun initialize() {
        if (!WecomEnvironment.enabled()) {
            externalLogin.providers["wecom"]?.enabled = false
            LoggerFactory.getLogger(javaClass).info("当前环境已停用企业微信：登录、通讯录、业务API及后台企微任务")
        }
    }
}
