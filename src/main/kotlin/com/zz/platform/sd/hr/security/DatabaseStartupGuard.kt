package com.zz.platform.sd.hr.security

import org.noear.solon.annotation.Component
import org.noear.solon.core.event.AppLoadEndEvent
import org.noear.solon.core.event.EventListener
import org.noear.solon.core.handle.Context
import org.noear.solon.core.handle.Handler
import org.noear.solon.core.route.PathRule
import org.noear.solon.core.route.RouterInterceptor
import org.noear.solon.core.route.RouterInterceptorChain

/** Anyline registers its default service in AppLoadEndEvent at index 0. */
@Component(index = Int.MAX_VALUE)
class DatabaseRequestReadiness : EventListener<AppLoadEndEvent> {
    @Volatile var ready = false
        private set

    override fun onEvent(event: AppLoadEndEvent) { ready = true }
}

/** HTTP may already listen while application-load listeners are still initializing. */
@Component(index = -2)
class DatabaseStartupGuard(private val readiness: DatabaseRequestReadiness) : RouterInterceptor {
    override fun pathPatterns(): PathRule = PathRule().include("/**")

    override fun doIntercept(ctx: Context?, mainHandler: Handler?, chain: RouterInterceptorChain?) {
        if (!readiness.ready) {
            ctx?.status(503)
            ctx?.headerSet("Retry-After", "2")
            ctx?.headerSet("Cache-Control", "no-store")
            ctx?.contentType("application/json; charset=utf-8")
            ctx?.output("""{"code":503,"msg":"服务正在启动，请稍后重试","data":null}""")
            return
        }
        chain?.doIntercept(ctx, mainHandler)
    }
}
