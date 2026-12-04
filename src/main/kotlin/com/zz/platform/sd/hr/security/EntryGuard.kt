package com.zz.platform.sd.hr.security

import org.noear.solon.annotation.Component
import org.noear.solon.core.handle.Context
import org.noear.solon.core.handle.Handler
import org.noear.solon.core.route.PathRule
import org.noear.solon.core.route.RouterInterceptor
import org.noear.solon.core.route.RouterInterceptorChain

/** Fail closed for candidate APIs until independent candidate authentication is implemented. */
@Component(index = -1)
class EntryGuard(private val candidateAuth: com.zz.platform.sd.hr.recruitment.CandidateAuth, private val sharePages: com.zz.platform.sd.hr.recruitment.ResumeSharePage) : RouterInterceptor {
    override fun pathPatterns(): PathRule = PathRule().include("/**")

    override fun doIntercept(ctx: Context?, mainHandler: Handler?, chain: RouterInterceptorChain?) {
        val path = HttpPaths.relative(ctx?.pathNew().orEmpty())
        if (path.startsWith("resume-shares/")) {
            if (ctx?.method() !in setOf("GET", "HEAD")) { ctx?.status(405); return }
            if (!com.zz.platform.sd.hr.recruitment.ResumeShareRules.publicPath(path)) { ctx?.status(404); return }
            // This one public document is fully handled here; employee Dataset routes continue below.
            try { sharePages.view(path.removePrefix("resume-shares/")) }
            finally { com.zz.platform.sd.core.holder.PlatformHolder.clear() }
            return
        }
        val parts = path.split('/')
        val rtc=path in RtcProtocolAuth.paths
        if(rtc){try{RtcProtocolAuth.verify(requireNotNull(ctx),path)}catch(e:com.zz.platform.sd.core.exception.ZZException){ctx?.status(e.code);ctx?.render(com.zz.platform.sd.core.model.R.fail(e.code,e.message));return}}
        val provider=path==ProviderEventsAuth.PATH
        if((CandidateRoutes.delegated(path) || provider) && !org.noear.solon.Solon.cfg().getBool("hr.recruitment.enabled",false)){
            ctx?.status(503);ctx?.render(com.zz.platform.sd.core.model.R.fail(503,"招聘流程暂时维护中，职位仍可浏览"));return
        }
        if(parts.size>=3 && parts[2]=="interviewProvider" && !provider){ctx?.status(401);ctx?.output("""{"code":401,"msg":"回调入口无效","data":null}""");return}
        if(provider){
            if(ctx?.method()!="POST"){ctx?.status(405);return}
            try{ProviderEventsAuth.verify(ctx)}catch(e:com.zz.platform.sd.core.exception.ZZException){ctx.status(e.code);ctx.render(com.zz.platform.sd.core.model.R.fail(e.code,e.message));return}
        }
        val publicPortal = PublicJobRoutes.isPublic(path)
        val candidatePublic = path in CandidateRoutes.publicPaths
        val candidatePrivate = path in CandidateRoutes.privatePaths
        val assetTransfer = path in CandidateRoutes.assetPaths
        if(parts.size >= 3 && parts[2] in CandidateRoutes.menus && !CandidateRoutes.delegated(path)) {
            ctx?.status(401);ctx?.output("""{"code":401,"msg":"候选人入口无效","data":null}""");return
        }
        if(candidatePrivate && ctx?.method() != "OPTIONS") {
            try { ctx?.attrSet("hr.candidate.principal",candidateAuth.authenticate(ctx)) }
            catch(e: com.zz.platform.sd.core.exception.ZZException){ctx?.status(e.code);ctx?.render(com.zz.platform.sd.core.model.R.fail(e.code,e.message));return}
        }
        if(assetTransfer && ctx?.method() != "OPTIONS" && ctx?.header("X-HR-Asset-Ticket").isNullOrBlank()) {
            ctx?.status(401);ctx?.output("""{"code":401,"msg":"缺少文件授权","data":null}""");return
        }
        if(path in CandidateRoutes.oauthPaths && ctx?.method()!="GET"){ctx?.status(405);return}
        val delegated=path in CandidateRoutes.oauthPaths || publicPortal || candidatePublic || candidatePrivate || assetTransfer || provider || rtc
        val publicPlatform = path.endsWith("captcha/get") || EmployeeLoginRoutes.isPublic(path)
        if (parts.size >= 3 && parts[2] == "jobPortal" && !delegated) {
            ctx?.status(401)
            ctx?.output("""{"code":401,"msg":"公开职位入口无效","data":null}""")
            return
        }
        if ((publicPortal || candidatePublic || candidatePrivate) && ctx?.method() !in setOf("POST", "OPTIONS")) {
            ctx?.status(405)
            ctx?.output("""{"code":405,"msg":"请使用POST读取","data":null}""")
            return
        }
        if (parts.size >= 2 && parts[0] == "hr" && parts[1] == "h5" && !delegated) {
            ctx?.status(401)
            ctx?.contentType("application/json; charset=utf-8")
            ctx?.output("""{"code":401,"msg":"候选人认证尚未启用","data":null}""")
            return
        }
        if (!delegated && !publicPlatform && ctx?.method() != "OPTIONS" &&
            ctx?.header("sessionId").isNullOrBlank()) {
            ctx?.status(401)
            ctx?.contentType("application/json; charset=utf-8")
            ctx?.output("""{"code":401,"msg":"请先登录","data":null}""")
            return
        }
        chain?.doIntercept(ctx, mainHandler)
    }
}

/** 仅公开员工登录前操作；绑定、会话检查和改密仍需 Session。 */
internal object EmployeeLoginRoutes {
    fun isPublic(path: String): Boolean {
        val parts = path.split('/')
        return parts.size == 4 && parts[0] in setOf("hr", "default") &&
            parts[1] in setOf("qw", "pc") && parts[2] == "sso" &&
            parts[3] in setOf("login", "listTenants", "checkCode", "extLoginPrepare", "extLoginCallback", "extLoginPoll", "extLoginMethods")
    }
}
