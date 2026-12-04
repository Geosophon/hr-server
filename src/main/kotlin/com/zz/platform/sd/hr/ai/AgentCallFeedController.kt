package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.auth.request.RequestAuthorizationCommand
import com.zz.platform.sd.auth.request.RequestAuthorizationService
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.JobAccess
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.noear.solon.annotation.*
import org.noear.solon.core.handle.Context

@Controller
class AgentCallFeedController(private val feed:AgentCallFeed,private val authorization:RequestAuthorizationService) {
    @Post @Mapping("/agent-calls/stream")
    fun stream(@Body input:Map<String,Any?>) {
        val ctx=Context.current();val scope=input["scope"]?.toString()
        val actor=run{
            val menu=when(scope){"ai_digest"->"aiDigestList";"agent"->"agentList";"application","offline","resume"->"applicationList";"interview"->"interviewList";"interview_questions"->"interviewTaskList";else->JobRules.fail("调用记录来源无效",400)}
            val button = if(scope=="ai_digest") "progress" else if(scope=="interview_questions") "questions" else if (scope in setOf("offline", "resume")) "offlineDetail" else "detail"
            val session=authorization.authorize(RequestAuthorizationCommand(sessionId=ctx.header("sessionId").orEmpty(),applicationId="hr",clientId="qw",menuId=menu,buttonId=button,verifyPermission=true)).session
            if(session.tenant?.tenantId!=JobAccess.TENANT||session.application?.applicationId!="hr")JobRules.fail("调用记录会话作用域无效",403)
            RecruitmentDb.Actor(session.user.id?:JobRules.fail("会话无效",401),session.user.name.orEmpty(),"employee").also{if(scope!="agent")HrAccess.requireEmployee(it)}
        }
        var snapshot=feed.snapshot(input,actor)
        ctx.contentType("text/event-stream;charset=UTF-8");ctx.headerSet("Cache-Control","private, no-store");ctx.headerSet("X-Accel-Buffering","no");ctx.headerSet("X-Content-Type-Options","nosniff")
        fun emit(event:Map<String,Any?>){ctx.outputStream().write(("data: "+RecruitmentDb.encode(event)+"\n\n").toByteArray(Charsets.UTF_8));ctx.rendered=true;ctx.outputStream().flush()}
        val cursor=AgentCallFeedCursor();val deadline=System.nanoTime()+180000000000L
        try{emit(mapOf("type" to "start"));while(true){cursor.events(snapshot).forEach(::emit);if(scope=="ai_digest"&&snapshot["state"] !in setOf("queued","collecting","generating")){emit(mapOf("type" to "done"));break};if(System.nanoTime()>=deadline){emit(mapOf("type" to "done","reconnect" to true));break};Thread.sleep(1000);snapshot=feed.snapshot(input,actor)}}
        catch(_:java.io.IOException){/* Viewing is independent of the model call. */}
        catch(_:InterruptedException){Thread.currentThread().interrupt()}
        catch(e:Exception){try{emit(mapOf("type" to "error","message" to ((e as? ZZException)?.message?:"调用记录连接中断，请重新展开")))}catch(_:Exception){}}
    }
}
