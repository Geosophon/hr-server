package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

internal class MeetingRejected(val providerCode:String,reason:String=""):RuntimeException(WecomMeetingErrors.message(providerCode,reason))

internal object WecomMeetingErrors {
    // WeCom appends request hints, IP addresses and diagnostic URLs to errmsg.
    // Keep the short explanation only; credentials and member identifiers never leave this adapter.
    fun reason(value:Any?,sensitive:List<String> = emptyList()):String {
        var text=value?.toString().orEmpty().split(Regex("(?i),?\\s*(?:hint:|from ip:|more info at)",RegexOption.IGNORE_CASE),limit=2).first()
        sensitive.filter{it.isNotBlank()}.sortedByDescending{it.length}.forEach{text=text.replace(it,"[已隐藏]")}
        text=text.replace(Regex("(?i)https?://\\S+"),"[地址已隐藏]")
            .replace(Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"),"[邮箱已隐藏]")
            .replace(Regex("""(?i)["']?(access_token|secret|token|corp_?id|agent_?id|admin_userid|user_?id|open_?id)["']?\s*[:=]\s*["']?[^\s,;"'}]+["']?"""),"$1=[已隐藏]")
            .replace(Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b"),"[IP已隐藏]")
            .replace(Regex("(?i)(?<![a-z0-9])(?:[a-f0-9]{0,4}:){2,}[a-f0-9:.]*(?![a-z0-9])"),"[IP已隐藏]")
            .replace(Regex("\\b1[3-9]\\d{9}\\b"),"[手机号已隐藏]")
            .replace(Regex("[A-Za-z0-9_-]{32,}"),"[标识已隐藏]")
            .replace(Regex("[\\p{Cntrl}]")," ").trim().take(200)
        return text
    }
    fun message(code:String,reason:String):String {
        val next=when {
            reason.equals("admin_userid must in attendees",ignoreCase=true)->"会议管理员必须包含在参会人列表中；请维护人员核对创建请求，将admin_userid加入attendees.userid"
            code=="400034"->"企微拒绝了会议开始时间；请核对开始时间是否已过去、服务器时钟及生成版本，已开始面试需使用适配后的外部会议时段"
            code=="48002"->"请企微管理员检查会议API可调用应用及当前应用Secret"
            else->"具体原因请结合企微返回说明核对，不能仅凭错误码判断为权限或会议账号问题"
        }
        return "企微会议拒绝操作（errcode=$code）"+(if(reason.isBlank())"；未取得具体返回说明"else"；企微说明：$reason")+"；$next"
    }
}

internal object WecomMeetingRules {
    private fun validMember(value:String)=value.isNotBlank()&&value.length<=64&&value!="@all"&&!value.contains('|')&&!value.any{it.isWhitespace()}
    fun administrator(interviewerUserids:List<String>):String {
        if(interviewerUserids.isEmpty()||interviewerUserids.any{!validMember(it)})JobRules.fail("面试官企微身份未核实",503)
        return interviewerUserids.first()
    }
    fun creationContext(context:Map<String,Any?>,employeeId:Any?,member:String,organizerName:Any?):Map<String,Any?> {
        // Only requests without a CREATE receipt may adopt the new calendar audience.
        val organizer=if(context["calendarAudience"]=="organizer")emptyMap()else mapOf("organizerEmployeeId" to context["adminEmployeeId"],"organizerUserid" to context["adminUserid"],"organizerName" to organizerName,"calendarAudience" to "organizer")
        return context+organizer+mapOf("adminEmployeeId" to JobRules.positiveId(employeeId).toString(),"adminUserid" to member)
    }
    fun body(appointment:Map<String,Any?>,task:Map<String,Any?>,agentId:Long,interviewerUserids:List<String>):Map<String,Any?> {
        val context=RecruitmentDb.jsonMap(task["providerContext"])
        val admin=context["adminUserid"]?.toString()?.takeIf{validMember(it)}
            ?:JobRules.fail("会议管理员企微身份未核实",503)
        if(admin!=administrator(interviewerUserids))JobRules.fail("会议管理员必须为本次已确认面试官",409)
        val window=WecomMeetingWindows.expected(appointment,task)
        val content=MeetingContent.expected(task)
        if(content["title"].toString().isBlank()||content["title"]==null||content["description"]?.toString()?.lineSequence()?.none{it==MeetingContent.marker(task)}!=false)JobRules.fail("会议标题与说明尚未准备",409)
        return mapOf("admin_userid" to admin,"agentid" to agentId,"title" to content["title"],"description" to content["description"],
            "meeting_start" to window.start,
            "meeting_duration" to window.duration,
            "attendees" to mapOf("userid" to interviewerUserids.distinct()),
            "settings" to mapOf("remind_scope" to 1,"allow_external_user" to true,"allow_enter_before_host" to true))
    }
    fun externalId(value:Any?):String=value?.toString()?.takeIf{Regex("[A-Za-z0-9_-]{1,200}").matches(it)}
        ?:JobRules.fail("企微响应缺少有效会议ID，请核查外部结果",502)
    fun verify(meeting:Map<String,Any?>,task:Map<String,Any?>,appointment:Map<String,Any?>):String {
        // get_info can omit meetingid. Its request already uses this validated stored/queried ID.
        val requestedId=externalId(task["externalMeetingId"])
        if(meeting.containsKey("meetingid")&&externalId(meeting["meetingid"])!=requestedId)JobRules.fail("会议ID不匹配",409)
        val content=MeetingContent.expected(task)
        if(content.isEmpty()){
            // Receipts created by previous versions keep their original encoded title.
            if(meeting["title"]?.toString()!="面试 ${task["requestMarker"]}")JobRules.fail("会议业务标识不匹配",409)
        }else if(meeting["title"]!=content["title"]||meeting["description"]?.toString()?.lineSequence()?.none{it==MeetingContent.marker(task)}!=false)JobRules.fail("会议标题或业务关联不匹配",409)
        val window=WecomMeetingWindows.expected(appointment,task)
        val start=meeting["reserve_meeting_start"]?:meeting["meeting_start"]
        val duration=meeting["reserve_meeting_duration"]?:meeting["meeting_duration"]
        if(start?.toString()?.toLongOrNull()!=window.start||duration?.toString()?.toLongOrNull()!=window.duration)
            JobRules.fail("会议时段不匹配，请核查",409)
        if(meeting["status"]?.toString() in setOf("3","4","5"))JobRules.fail("会议已结束、取消或过期",409)
        return RecruitmentRules.meetingInvitationLink(meeting["meeting_link"]?.toString().orEmpty())
    }
}

@Component
open class WecomMeetings(private val platform:PlatformWecom) {
    private val http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build()
    fun ready()=platform.ready("MEETING")
    fun context(actor:RecruitmentDb.Actor):Map<String,Any?> {
        val app=platform.requireApi("MEETING")
        return mapOf("connectionId" to app.connectionId.toString(),"appId" to app.appId.toString(),"organizerEmployeeId" to actor.id.toString(),"organizerName" to actor.name,"organizerUserid" to platform.member(app,actor.id),"calendarAudience" to "organizer")
    }
    open fun call(operation:String,task:Map<String,Any?>,appointment:Map<String,Any?>):Map<String,Any?> {
        WecomEnvironment.requireEnabled()
        require(operation in setOf("create","get_info","cancel"))
        if(!org.noear.solon.Solon.cfg().getBool("hr.meeting.enabled",false))JobRules.fail("会议API已暂停",503)
        val app=platform.application();val context=RecruitmentDb.jsonMap(task["providerContext"])
        if(context["connectionId"].toString()!=app.connectionId.toString()||context["appId"].toString()!=app.appId.toString())JobRules.fail("企微会议所属连接已变化，请核查原应用",503)
        val people=if(operation=="create")RecruitmentDb.query(
            "select participant_id from hr_appointment_participant where tenant_id=? and application_id=? and appointment_id=? and kind='employee' and assignment_state='active' and confirmed=true order by participant_id",
            RecruitmentDb.scope+JobRules.positiveId(task["appointmentId"]))
            else emptyList()
        val interviewers=people.map{platform.member(app,JobRules.positiveId(it["participantId"]))}
        val creating=if(operation=="create"){
            val admin=WecomMeetingRules.administrator(interviewers)
            WecomMeetingRules.creationContext(context,people.first()["participantId"],admin,task["founderName"])
        }else context
        if(operation=="create"&&platform.member(app,JobRules.positiveId(creating["organizerEmployeeId"]))!=creating["organizerUserid"])JobRules.fail("安排HR的企微关联已变化，请重新生成会议",503)
        if(operation!="create"&&context["adminEmployeeId"]!=null&&platform.member(app,JobRules.positiveId(context["adminEmployeeId"]))!=context["adminUserid"])JobRules.fail("原会议管理员关联已变化",503)
        val body=if(operation=="create")WecomMeetingRules.body(appointment,task+("providerContext" to creating),app.agentId,interviewers)else mapOf("meetingid" to WecomMeetingRules.externalId(task["externalMeetingId"]))
        val token=platform.token(app,"MEETING")
        if(operation=="create")RecruitmentDb.tx{db->
            val changed=RecruitmentDb.updateWhere(db,"hr_meeting_task",mapOf("providerContext" to RecruitmentDb.encode(creating)),"id=? and state='running' and external_meeting_id is null",listOf(JobRules.positiveId(task["id"])),RecruitmentDb.system)
            if(changed!=1L)JobRules.fail("会议任务已变化，请刷新核查",409)
        }
        val request=HttpRequest.newBuilder(URI("https://qyapi.weixin.qq.com/cgi-bin/meeting/$operation?access_token="+URLEncoder.encode(token,"UTF-8")))
            .timeout(Duration.ofSeconds(15)).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(RecruitmentDb.encode(body))).build()
        val result=ProviderHttp.json(http.send(request,HttpResponse.BodyHandlers.ofInputStream()),262144,20)
        val code=result["errcode"]?.toString()?.toLongOrNull()?:JobRules.fail("企微会议未返回明确结果，请核查",502)
        if(code!=0L)throw MeetingRejected(code.toString(),WecomMeetingErrors.reason(result["errmsg"],listOf(token,context["adminUserid"]?.toString().orEmpty())+interviewers))
        return result
    }
}
