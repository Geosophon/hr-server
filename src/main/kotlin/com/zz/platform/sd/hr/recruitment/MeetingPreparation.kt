package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.core.exception.ZZException

internal data class MeetingPreparation(val context:Map<String,Any?>,val errorMessage:String?) {
    val ready get()=context.isNotEmpty()&&errorMessage==null
}

internal object MeetingPreparationRules {
    fun check(enabled:Boolean,context:()->Map<String,Any?>):MeetingPreparation {
        if(!enabled)return MeetingPreparation(emptyMap(),"自动会议服务未启用，请在运行服务设置 HR_MEETING_ENABLED=true 后重启服务")
        return try {
            val value=context()
            if(value.isEmpty())MeetingPreparation(emptyMap(),"会议创建者的企业微信身份尚未就绪，请核对有效成员关联")
            else MeetingPreparation(value,null)
        }catch(e:ZZException){
            FailureLog.warn("meeting.prepare.failed",e)
            MeetingPreparation(emptyMap(),e.message?.takeIf{it.isNotBlank()}?:"平台企微会议配置未就绪，请核对连接、应用和创建者身份")
        }catch(e:Exception){
            FailureLog.warn("meeting.prepare.failed",e)
            MeetingPreparation(emptyMap(),"平台企微会议配置校验失败，请管理员检查应用凭据及服务配置")
        }
    }
}
