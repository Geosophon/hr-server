package com.zz.platform.sd.hr.mail

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.core.model.R
import com.zz.platform.sd.auth.request.RequestAuthorizationCommand
import com.zz.platform.sd.auth.request.RequestAuthorizationService
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.*
import org.noear.solon.core.handle.Context

@Controller
@Mapping("/mail-capture")
class MailCaptureFileController(private val service:MailCaptureService,private val authorization:RequestAuthorizationService) {
    @Get @Mapping("/content")
    fun content():Any=try{
        val c=Context.current();c.headerSet("Cache-Control","private, no-store");c.headerSet("X-Content-Type-Options","nosniff")
        val authorized=authorization.authorize(RequestAuthorizationCommand(sessionId=c.header("sessionId").orEmpty(),applicationId="hr",clientId="qw",menuId="mailCaptureList",buttonId="download",verifyPermission=true)).session
        if(authorized.tenant?.tenantId!=JobAccess.TENANT||authorized.application?.applicationId!="hr")JobRules.fail("采集附件会话作用域无效",403)
        service.content(c.header("X-HR-Mail-Ticket").orEmpty(),c.header("sessionId").orEmpty())
    }catch(e:ZZException){FailureLog.request("asset.request.failed",e);R.fail(e.code,e.message)}catch(e:Exception){FailureLog.error("asset.request.failed",e);R.fail(500,"采集附件读取失败，请重新获取授权")}
}
