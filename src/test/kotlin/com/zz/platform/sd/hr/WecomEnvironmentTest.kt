package com.zz.platform.sd.hr

import com.zz.platform.sd.auth.ext.config.ExtLoginProp
import com.zz.platform.sd.auth.ext.config.ExtLoginProviderProp
import com.zz.platform.sd.auth.ext.service.ExternalDirectoryAdapterRegistry
import com.zz.platform.sd.auth.ext.service.ExternalProviderCatalog
import com.zz.platform.sd.auth.ext.repo.ExternalConnectionRepo
import com.zz.platform.sd.auth.ext.repo.ExternalIdentityAccountRepo
import com.zz.platform.sd.auth.ext.service.ExternalConnectionRuntimeService
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.WecomEnvironment
import com.zz.platform.sd.hr.recruitment.WecomEnvironmentConfiguration
import com.zz.platform.sd.hr.recruitment.PlatformWecom
import org.noear.solon.Solon
import org.noear.solon.SolonApp
import org.noear.solon.core.util.MultiMap
import java.lang.reflect.Proxy
import kotlin.test.*

class WecomEnvironmentTest {
    private class BareApp : SolonApp(WecomEnvironmentTest::class.java, MultiMap<String>())
    private class Runtime : Solon() {
        companion object { fun install(app: SolonApp?) = appSet(app) }
    }

    @Test fun `dev disables platform providers before their catalog initializes in either bean order`() {
        for (policyFirst in listOf(false, true)) fixture("dev", policyFirst = policyFirst) { app, catalog, prop ->
            assertFalse(WecomEnvironment.enabled())
            assertFalse(prop.providers.getValue("wecom").enabled)
            assertFalse(catalog.isAvailable("wecom"))
            assertNull(catalog.find("wecom")!!.capabilities.login)
            assertNull(catalog.find("wecom")!!.capabilities.fullDirectory)
            // The real manual directory entry refuses the provider, without fetching a token.
            val directory = app.context().beanMake(ExternalDirectoryAdapterRegistry::class.java).raw<ExternalDirectoryAdapterRegistry>()
            assertFailsWith<ZZException> { directory.requireAdapter("wecom") }
            assertEquals(503, assertFailsWith<ZZException> { WecomEnvironment.requireEnabled() }.code)
            assertTrue(catalog.isAvailable("wechat-mp"), "The public WeChat account is independent")
            // HR readiness and direct API/token entry points stop before touching credentials or DB.
            val platform = PlatformWecom(unused(ExternalConnectionRepo::class.java),
                unused(ExternalIdentityAccountRepo::class.java), ExternalConnectionRuntimeService())
            assertFalse(platform.ready())
            assertEquals(503, assertFailsWith<ZZException> { platform.requireApi("SCHEDULE") }.code)
            assertEquals(503, assertFailsWith<ZZException> {
                platform.token(PlatformWecom.Application(1, 2, 3, "https://example.invalid"))
            }.code)
        }
    }

    @Test fun `test and prod retain providers while dev may explicitly enable integration`() {
        for ((env, override) in listOf("test" to "", "prod" to "", "dev" to "true"))
            fixture(env, override) { _, catalog, _ ->
                assertTrue(WecomEnvironment.enabled())
                assertTrue(catalog.isAvailable("wecom"))
                assertNotNull(catalog.find("wecom")!!.capabilities.login)
                assertNotNull(catalog.find("wecom")!!.capabilities.fullDirectory)
            }
    }

    @Test fun `explicit disable also blocks server environments and invalid switches fail startup`() {
        fixture("prod", "false") { _, catalog, _ ->
            assertFalse(catalog.isAvailable("wecom"))
            assertFailsWith<ZZException> { WecomEnvironment.requireEnabled() }
        }
        assertFails { fixture("dev", "invalid") { _, _, _ -> fail("Invalid switch must stop initialization") } }
    }

    private fun fixture(env: String, override: String = "", policyFirst: Boolean = true,
                        check: (SolonApp, ExternalProviderCatalog, ExtLoginProp) -> Unit) {
        val previous = Solon.app()
        val app = BareApp()
        Runtime.install(app)
        app.cfg().put("solon.env", env)
        app.cfg().put("hr.wecom.api-enabled", override)
        val prop = ExtLoginProp().apply {
            enabled = true
            providers["wecom"] = ExtLoginProviderProp().apply { enabled = true }
            providers["wechat-mp"] = ExtLoginProviderProp().apply { enabled = true }
        }
        val context = app.context()
        context.wrapAndPut(ExtLoginProp::class.java, prop)
        try {
            if (policyFirst) context.beanMake(WecomEnvironmentConfiguration::class.java)
            val catalog = context.beanMake(ExternalProviderCatalog::class.java).raw<ExternalProviderCatalog>()
            if (!policyFirst) context.beanMake(WecomEnvironmentConfiguration::class.java)
            context.start()
            check(app, catalog, prop)
        } finally {
            context.stop()
            Runtime.install(previous)
        }
    }

    private fun <T> unused(type: Class<T>): T = type.cast(Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
        error("Disabled WeCom must not access ${type.simpleName}.${method.name}")
    })
}
