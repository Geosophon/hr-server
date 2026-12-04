package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobRules
import org.noear.solon.annotation.Component

@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="candidateAuth",datasetIds=["methods","captcha","send","login","wechatUrl","acceptPolicy","policy","session","logout"])
@Component
class CandidateAuthDataset(private val auth:CandidateAuth,private val wechat:WechatIdentity,private val phone:CandidatePhoneAuth):BeanDataset(){
    private fun input(context:Context,id:String):Map<String,Any?> {
        if(context.zzUrl.applicationId!="hr" || context.zzUrl.clientId!="h5" || context.zzUrl.menuId!="candidateAuth")JobRules.fail("登录入口无效",403)
        JobRules.rejectUnknown(context.param,setOf("candidateAuth.$id"));return context.getParam("candidateAuth",id).orEmpty()
    }
    fun methods(context:Context):Any{input(context,"methods");org.noear.solon.core.handle.Context.current().headerSet("Cache-Control","no-store");return mapOf("data" to mapOf("identityProvider" to CandidateAuthMode.provider()))}
    fun captcha(context:Context):Any=mapOf("data" to phone.captcha(input(context,"captcha"),org.noear.solon.core.handle.Context.current()))
    fun send(context:Context):Any=mapOf("data" to phone.send(input(context,"send"),org.noear.solon.core.handle.Context.current()))
    fun login(context:Context):Any=mapOf("data" to phone.login(input(context,"login"),org.noear.solon.core.handle.Context.current()))
    fun wechatUrl(context:Context):Any=mapOf("data" to wechat.begin(input(context,"wechatUrl"),org.noear.solon.core.handle.Context.current()))
    fun acceptPolicy(context:Context):Any=mapOf("data" to auth.acceptPrivacy(input(context,"acceptPolicy"),org.noear.solon.core.handle.Context.current()))
    fun policy(context:Context):Any{input(context,"policy");return mapOf("data" to auth.privacy().filterKeys{it in setOf("id","versionNo","title","content","developmentOnly")})}
    fun session(context:Context):Any{input(context,"session");return mapOf("data" to auth.session(org.noear.solon.core.handle.Context.current()))}
    fun logout(context:Context):Any{input(context,"logout");return auth.logout(org.noear.solon.core.handle.Context.current())}
}
