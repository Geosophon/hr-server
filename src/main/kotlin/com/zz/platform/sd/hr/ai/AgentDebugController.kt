package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.auth.request.RequestAuthorizationCommand
import com.zz.platform.sd.auth.request.RequestAuthorizationService
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.security.HrAccess
import org.noear.solon.annotation.*
import org.noear.solon.core.handle.Context
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** SSE protocol exception; the platform test button is required. */
@Controller
class AgentDebugController(private val preview:AgentPreviewService,private val authorization:RequestAuthorizationService) {
    private val timers=Executors.newSingleThreadScheduledExecutor{r->Thread(r,"hr-debug-stream-heartbeat").apply{isDaemon=true}}
    @Destroy fun close(){timers.shutdownNow()}
    @Post @Mapping("/agent-debug/stream")
    fun stream(@Body input:Map<String,Any?>) {
        val ctx=Context.current()
        val session=authorization.authorize(RequestAuthorizationCommand(sessionId=ctx.header("sessionId").orEmpty(),applicationId="hr",clientId="qw",menuId="agentList",buttonId="test",verifyPermission=true)).session
        if(session.tenant?.tenantId!=JobAccess.TENANT||session.application?.applicationId!="hr")JobRules.fail("智能体调试会话作用域无效",403)
        val actor=RecruitmentDb.Actor(session.user.id?:JobRules.fail("会话无效",401),session.user.name.orEmpty(),"employee")
        HrAccess.requireEmployee(actor)
        ctx.contentType("text/event-stream;charset=UTF-8");ctx.headerSet("Cache-Control","private, no-store");ctx.headerSet("X-Accel-Buffering","no");ctx.headerSet("X-Content-Type-Options","nosniff")
        val stopped=AtomicBoolean(false);val lock=Any()
        fun write(text:String){synchronized(lock){if(stopped.get())throw java.util.concurrent.CancellationException("debug stopped")
            try{ctx.outputStream().write(text.toByteArray(Charsets.UTF_8));ctx.rendered=true;ctx.outputStream().flush()}
            catch(e:java.io.IOException){stopped.set(true);throw e}}}
        fun emit(value:Map<String,Any?>){write("data: "+LlmRules.json.writeValueAsString(value)+"\n\n")}
        var heartbeat:java.util.concurrent.ScheduledFuture<*>?=null
        try{emit(mapOf("type" to "start"));heartbeat=timers.scheduleAtFixedRate({try{write(": heartbeat\n\n")}catch(_:Exception){stopped.set(true)}},5,5,TimeUnit.SECONDS)
            preview.stream(input,::emit,stopped::get,actor)
        }catch(e:Exception){if(!stopped.get())FailureLog.request("agent.debug.stream.failed",e);if(!stopped.get())try{
            val known=e as? ZZException;emit(mapOf("type" to "error","code" to (known?.code?:502),"message" to (known?.message?:"模型连接超时或中断，已接收内容不完整，请重试")))
        }catch(_:Exception){stopped.set(true)}}
        finally{heartbeat?.cancel(false);stopped.set(true)}
    }
}
