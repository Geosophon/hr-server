package com.zz.platform.sd.hr.logging

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.security.SessionDecodeFailure
import org.noear.solon.annotation.Component
import org.noear.solon.core.handle.Action
import org.noear.solon.core.handle.Context
import org.noear.solon.core.handle.Handler
import org.noear.solon.core.route.RouterInterceptor
import org.noear.solon.core.route.RouterInterceptorChain
import java.util.UUID

/** Run inside PlatformInterceptor (index 0), before it turns exceptions into failure responses. */
@Component(index = 1)
class RequestFailureLogging : RouterInterceptor {
    override fun doIntercept(ctx: Context?, mainHandler: Handler?, chain: RouterInterceptorChain?) {
        val requestId = UUID.randomUUID().toString()
        ctx?.headerSet("X-Request-ID", requestId)
        try {
            chain?.doIntercept(ctx, mainHandler)
        } catch (failure: Throwable) {
            if (SessionDecodeFailure.matches(failure)) {
                FailureLog.warn("auth.session.unreadable", failure, "requestId" to requestId)
                throw ZZException(401, "登录状态已失效，请重新登录")
            }
            FailureLog.request("http.request.failed", failure,
                "requestId" to requestId,
                // The route template excludes OAuth codes, query strings and dynamic file names.
                "route" to (mainHandler as? Action)?.fullName())
            throw failure
        }
    }
}
