package com.zz.platform.sd.hr

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*
import org.noear.solon.config.yaml.PropertiesYaml

class WecomLoginConfigurationTest {
    @Test fun `resolved framework dependency supports the mobile callback allowlist`() {
        // 同名 SNAPSHOT 可能仍是旧包：检查 HR 实际依赖，而非相邻框架源码。
        val selector = try {
            Class.forName("com.zz.platform.sd.auth.ext.service.WeComCallbackUrls")
        } catch (cause: ClassNotFoundException) {
            throw AssertionError("HR 仍使用不支持多回调的 platform-sd-auth；请先安装新版框架再打包 HR", cause)
        }
        val desktop = "https://www.example.invalid/hr/hr-qw/#/login/wecom"
        val mobile = "https://www.example.invalid/hr/hr-mobile/#/login/wecom"
        val context = com.zz.platform.sd.auth.spi.ExternalProviderContext(
            connectionId = 1, authClientId = 2, tenantId = "zz", connectionCode = "hr", providerType = "wecom",
            externalTenantKey = "corp", applicationId = "", agentId = "1", callbackUrl = desktop,
            scope = "snsapi_base", authFlow = "OAUTH_REDIRECT", renderMode = "OAUTH_REDIRECT", trustScope = "TENANT",
            clientConfig = mapOf("allowedCallbackUrls" to listOf(mobile)))
        val instance = selector.getField("INSTANCE").get(null)
        val select = selector.getMethod("select", context.javaClass, Map::class.java)
        assertEquals(desktop, select.invoke(instance, context, emptyMap<String, Any?>()))
        assertEquals(mobile, select.invoke(instance, context, mapOf("redirectUri" to mobile)))
        val restored = selector.getMethod("restore", context.javaClass, String::class.java)
            .invoke(instance, context, mobile) as com.zz.platform.sd.auth.spi.ExternalProviderContext
        assertEquals(mobile, restored.callbackUrl)
        val rejected = assertFailsWith<java.lang.reflect.InvocationTargetException> {
            select.invoke(instance, context, mapOf("redirectUri" to "https://other.example/callback"))
        }
        assertEquals(400, (rejected.cause as com.zz.platform.sd.core.exception.ZZException).code)
    }

    @Test fun `current identity is available without menu grants but always requires an employee session`() {
        for ((name, config) in listOf("app.yml" to properties("app.yml")) + EnvironmentConfigurationFixtures.configurations()) {
            assertTrue("userProfile/detail" in list(config, "zz.platform.sd.auth.auth-config.excludes"), name)
            val anonymous = list(config, "zz.platform.sd.auth.sso-config.excludes")
            assertFalse(anonymous.any { it.contains("userProfile") }, name)
        }
        assertFalse(com.zz.platform.sd.hr.security.EmployeeLoginRoutes.isPublic("hr/qw/userProfile/detail"))
        val mapping = properties("mappings/hr/hr-qw.yml")
        assertEquals("bean.detail", mapping.getProperty("userProfile.detail.datasets[0].userProfile.detail"))
    }

    @Test fun `HR entry guard permits only precise employee prelogin routes`() {
        for (app in listOf("hr", "default")) for (client in listOf("qw", "pc")) {
            for (button in listOf("extLoginPrepare", "extLoginCallback", "extLoginPoll", "extLoginMethods")) {
                assertTrue(com.zz.platform.sd.hr.security.EmployeeLoginRoutes.isPublic("$app/$client/sso/$button"))
            }
            for (button in listOf("checkSession", "extBind", "extUnbind", "modify")) {
                assertFalse(com.zz.platform.sd.hr.security.EmployeeLoginRoutes.isPublic("$app/$client/sso/$button"))
            }
        }
        for (path in listOf("hr/h5/sso/extLoginCallback", "other/qw/sso/extLoginPrepare", "hr/qw/sso/extLoginPrepare/extra", "hr/qw/sso/unknown")) {
            assertFalse(com.zz.platform.sd.hr.security.EmployeeLoginRoutes.isPublic(path))
        }
    }
    private fun properties(name: String): PropertiesYaml = PropertiesYaml().also { config ->
        Files.newInputStream(Path.of("src/main/resources", name)).use(config::loadYml)
    }

    private fun list(config: PropertiesYaml, key: String): List<String> =
        generateSequence(0) { it + 1 }.map { config.getProperty("$key[$it]") }
            .takeWhile { it != null }.filterNotNull().toList()

    @Test fun `login routes are normalized and packaged`() {
        val routes = list(properties("app.yml"), "zz.platform.sd.mapping.default-routes.routes")
        val mapping = Files.readString(Path.of("src/main/resources/mappings/default-pc.yml"))
        for (button in listOf("checkSession", "extLoginPrepare", "extLoginCallback", "extLoginMethods", "extLoginPoll", "extBind", "extUnbind", "modify")) {
            assertTrue("sso.$button" in routes, button)
            assertTrue(mapping.contains("\nsso.$button:"), button)
        }
        // 检查本机实际依赖，而非只根据相同 SNAPSHOT 版本名推断能力。
        assertTrue(com.zz.platform.sd.auth.dataset.sso.AuthDataset::class.java.methods.any { it.name == "checkSession" })
        assertTrue(com.zz.platform.sd.auth.ext.dataset.ExternalLoginDataset::class.java.methods.any { it.name == "extLoginMethods" })
    }

    @Test fun `only prelogin external operations bypass session validation`() {
        for ((name, config) in EnvironmentConfigurationFixtures.configurations()) {
            val anonymous = list(config, "zz.platform.sd.auth.sso-config.excludes")
            val sessionOnly = list(config, "zz.platform.sd.auth.auth-config.excludes")
            for (button in listOf("extLoginPrepare", "extLoginCallback", "extLoginPoll", "extLoginMethods")) {
                assertTrue("**/sso/$button" in anonymous, "$name $button")
            }
            for (button in listOf("checkSession", "extBind", "extUnbind", "modify")) {
                assertFalse(anonymous.any { it.endsWith("/sso/$button") }, "$name must require Session for $button")
                assertTrue("sso/$button" in sessionOnly, "$name $button")
            }
            assertFalse(anonymous.any { it == "**/sso/**" || it == "/**" })
        }
    }
}
