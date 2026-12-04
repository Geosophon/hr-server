package com.zz.platform.sd.hr.security

import com.zz.platform.sd.core.holder.PlatformHolder
import com.zz.platform.sd.hr.job.JobAccess
import org.noear.solon.annotation.Component
import org.noear.solon.core.handle.Context
import org.noear.solon.core.handle.Handler
import org.noear.solon.core.route.PathRule
import org.noear.solon.core.route.RouterInterceptor
import org.noear.solon.core.route.RouterInterceptorChain

object PublicJobRoutes {
    val paths = setOf("hr/h5/companyPortal/detail", "hr/h5/portal/search", "hr/h5/jobPortal/search", "hr/h5/jobPortal/detail")
    fun isPublic(path: String) = path in paths
}

/** Runs inside PlatformInterceptor's finally and after the precise employee-auth exclusion. */
@Component(index=2)
class PublicJobContext : RouterInterceptor {
    override fun pathPatterns(): PathRule = PathRule().include("/**")
    override fun doIntercept(ctx: Context?, mainHandler: Handler?, chain: RouterInterceptorChain?) {
        val path=HttpPaths.relative(ctx?.pathNew().orEmpty())
        if(PublicJobRoutes.isPublic(path) || CandidateRoutes.delegated(path) || path==ProviderEventsAuth.PATH || path in RtcProtocolAuth.paths) {
            PlatformHolder.setApplication(JobAccess.APPLICATION)
            PlatformHolder.setTenant(JobAccess.TENANT)
            PlatformHolder.setNoSession()
        }
        try {
            val principal=ctx?.attr<com.zz.platform.sd.hr.recruitment.CandidateHolder.Principal>("hr.candidate.principal")
            if(principal!=null)com.zz.platform.sd.hr.recruitment.CandidateHolder.set(principal)
            chain?.doIntercept(ctx,mainHandler)
        } finally { com.zz.platform.sd.hr.recruitment.CandidateHolder.clear() }
    }
}
