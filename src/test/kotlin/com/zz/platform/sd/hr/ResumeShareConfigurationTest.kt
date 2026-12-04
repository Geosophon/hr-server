package com.zz.platform.sd.hr

import kotlin.test.*
import org.yaml.snakeyaml.Yaml
import org.noear.solon.config.yaml.PropertiesYaml
import com.zz.platform.sd.hr.recruitment.ResumeShareRules
import java.net.URI

class ResumeShareConfigurationTest {
    @Test fun `each deployment config supplies an https share address matching its backend prefix`() {
        val common = PropertiesYaml().also { config -> javaClass.getResourceAsStream("/app.yml")!!.use(config::loadYml) }
        val prod = PropertiesYaml().also { config -> javaClass.getResourceAsStream("/app-prod.yml")!!.use(config::loadYml) }
        for ((name, config) in EnvironmentConfigurationFixtures.configurations() + ("app-prod.yml" to prod)) {
            val configured = assertNotNull(config.getProperty("hr.resume-share.public-base-url"), name)
            val address = configured.removePrefix("\${HR_RESUME_SHARE_PUBLIC_BASE_URL:").removeSuffix("}")
            val base = ResumeShareRules.base(address)
            val context = config.getProperty("server.context-path") ?: common.getProperty("server.context-path")
            assertEquals(context.trimEnd('/'), URI(base).path, name)
        }
    }
    @Test fun `all three sources bind the same share commands and management retains session`() {
        val mapping = javaClass.getResourceAsStream("/mappings/hr/hr-qw.yml")!!.bufferedReader().use { Yaml().load<Map<String,Any?>>(it) }
        for (menu in listOf("applicationList", "resumePool", "interviewTaskList")) {
            val config = mapping["$menu.shareResume"] as Map<*, *>
            val datasets = (config["datasets"] as List<*>).flatMap { (it as Map<*, *>).keys }.toSet()
            assertEquals(setOf("resumeShare.preview", "resumeShare.recipients", "resumeShare.create", "resumeShare.resend"), datasets)
        }
        val app = javaClass.getResourceAsStream("/app.yml")!!.bufferedReader().use { it.readText() }
        assertFalse(app.contains("- /resume-shares/*"))
        val anonymous = app.substringAfter("    sso-config:").substringBefore("    auth-config:")
        assertFalse(anonymous.contains("resumeShareView")); assertFalse(anonymous.contains("applicationList/shareResume"))
        assertContains(app, "HR_RESUME_SHARE_ENABLED:true")
        for ((name, config) in EnvironmentConfigurationFixtures.configurations()) {
            val excludes = config.stringPropertyNames().filter { it.startsWith("zz.platform.sd.auth.sso-config.excludes") }.map { config.getProperty(it) }
            assertFalse("/resume-shares/*" in excludes, "$name must not broadly exclude document directories from employee auth")
            val management = config.stringPropertyNames().filter { it.startsWith("zz.platform.sd.auth.auth-config.excludes") }.map { config.getProperty(it) }
            assertTrue("resumeShareView/mine" in management, "$name must allow authenticated owner history")
            assertTrue("resumeShareView/revoke" in management, "$name must allow authenticated owner revocation")
        }
        val ddl = javaClass.getResourceAsStream("/db/resume_share_schema.sql")!!.bufferedReader().use { it.readText() }
        for (column in listOf("id bigint", "founder bigint", "founder_name varchar", "found_time timestamp", "updater bigint", "updater_name varchar", "update_time timestamp")) assertContains(ddl, column)
    }
}
