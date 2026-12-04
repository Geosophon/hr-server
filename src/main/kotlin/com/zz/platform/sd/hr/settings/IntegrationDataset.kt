package com.zz.platform.sd.hr.settings

import com.zz.platform.sd.core.annotation.*
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.ai.AgentService
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.noear.solon.Solon
import org.noear.solon.annotation.Component

@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="integration",datasetIds=["status"])
@Component
class IntegrationDataset(private val livekit:LiveKitGateway,private val recruitment:RecruitmentService,private val wechat:WechatNotification,private val meetings:TencentMeetings,private val agents:AgentService,private val platformWechat:PlatformWechat):BeanDataset(){
    fun status(c:Context):Any {
        if(c.zzUrl.menuId!="integrationSettings")JobRules.fail("集成状态入口无效",403)
        val actor=SettingsAccess.actor(c)
        JobRules.rejectUnknown(c.getParam("integration","status").orEmpty(),emptySet())
        val runtime=recruitment.status() as Map<String,Any?>
        val identity=platformWechat.ready()
        val meeting=meetings.setup(actor)
        val purposes=linkedMapOf("parse" to "简历解析","screen" to "简历初筛","questions" to "面试出题","report" to "面试评分与报告").map { (kind,name)->mapOf("name" to name,"ready" to agents.ready(kind)) }
        fun channel(name:String,ready:Boolean,parameters:List<String>,note:String,blocker:String?=null):Map<String,Any?> {
            val guide=IntegrationGuidance.guides.getValue(name)
            return mapOf("name" to name,"ready" to ready,"statusLabel" to (if(ready)"本项配置检查通过，待实测"else"配置检查未通过"),
                "parameters" to parameters,"note" to note,"owner" to guide.owner,"checkScope" to guide.checkScope,
                "configuration" to guide.configuration,"verification" to guide.verification,"troubleshooting" to guide.troubleshooting,"blocker" to blocker)
        }
        val channels=listOf(
            channel("系统视频面试",livekit.ready(),listOf("HR_LIVEKIT_ENABLED","HR_LIVEKIT_URL / API_KEY / API_SECRET","三个前端HTTP或HTTPS入口","系统视频面试采集与转写告知"),"支持WS/WSS，推荐HTTPS/WSS；仅检查配置存在，不连接媒体或创建会议；原渠道保留。"),
            channel("系统面试文字转写",Solon.cfg().getBool("hr.rtcTranscription.enabled",false)&&Solon.cfg().get("hr.rtcTranscription.callback-key").orEmpty().length>=32,listOf("HR_RTC_TRANSCRIPTION_ENABLED","HR_RTC_TRANSCRIPTION_CALLBACK_KEY","独立转写worker与FunASR地址"),"仅检查服务端开关和认证配置，不验证模型、容量和识别质量。"),
            channel("邮箱简历采集",Solon.cfg().getBool("hr.mail-capture.enabled",true),listOf("HR_MAIL_CAPTURE_ENABLED","HR_MAIL_CAPTURE_ALLOWED_HOSTS","邮箱采集配置","邮件简历识别智能体"),"本项通过仅代表采集总开关已开启，各邮箱仍须单独配置与验收。"),
            channel("公众号身份",identity,listOf("平台公众号连接及应用凭证","hr.wechat.connection-code/client-code","hr.wechat.public-origin/web-base-url"),"配置存在不代表网页授权已通过。"),
            channel("简历解析/初筛/出题/评分",purposes.all{it["ready"]==true},listOf("大模型管理","智能体管理：按用途测试并发布"),"已检查："+purposes.joinToString("；"){"${it["name"]}：${if(it["ready"]==true)"配置通过"else"未就绪"}"}),
            channel("九思数字人",runtime["digitalHuman"]==true,listOf("hr.agent.verified-bridge-contract","hr.agent.media_bootstrap-url","hr.agent.api-key","hr.media.verified-sdk-contract","hr.media.sdk-url","hr.media.callback-key","hr.media.allowed-origins"),"真实SDK、停止会话、媒体和报告均须完整联调。"),
            channel("企业微信通知",runtime["wecom"]==true,listOf("平台企业微信连接、企微应用与Secret","通讯录与关联","hr.notify.employee-base-url"),"应用可见范围和每位收件人的状态须分别验证。"),
            channel("企业微信日程",runtime["wecomCalendar"]==true,listOf("平台连接业务接口API","企微应用SCHEDULE用途","hr.notify.employee-base-url"),"企微日程授权独立配置；创建结果未知时先核查。"),
            channel("公众号通知",wechat.ready(),listOf("hr.wechat.message.enabled","hr.wechat.message.templates-json","平台公众号应用凭证与hr.wechat.web-base-url"),"正式模板字段、应聘者关联和送达须另行验证。"),
            channel("企业微信会议自动创建",meeting["ready"]==true,listOf("hr.meeting.enabled / HR_MEETING_ENABLED","平台连接API、应用MEETING/SCHEDULE用途","企微后台可调用接口的应用","HR有效企微关联与四项会议按钮权限"),"当前查看人的创建前置检查不代表其他HR可用；会议、日程、通知须分别验收。",meeting["errorMessage"]?.toString()),
            channel("Offer文书",Solon.cfg().getBool("hr.recruitment.enabled",false)&&Solon.cfg().getBool("hr.offer.documents.enabled",true),listOf("hr.recruitment.enabled","hr.offer.documents.enabled","hr.offer.documents.soffice","服务器中文字体"),"功能开关通过不代表转换程序和字体可用。")
        )
        return mapOf("data" to mapOf("channels" to channels,"productionReady" to false,"checkMode" to "configuration_only",
            "configurationFile" to "实际运行后端及平台受控配置；密钥不在页面回显"))
    }
}
