package com.zz.platform.sd.hr.settings

import com.zz.platform.sd.core.annotation.*
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.core.util.AesGcmUtil
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import org.anyline.service.AnylineService
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import java.util.Base64

internal object SmsSettingsRules {
    val fields=setOf("expectedRevision","enabled","accessKeyId","accessKeySecret","signName","templateCode","codeParam","expireParam")
    fun values(input:Map<String,Any?>):Map<String,Any?> {
        JobRules.rejectUnknown(input,fields)
        val enabled=input["enabled"] as? Boolean?:JobRules.fail("启用状态无效",400)
        fun text(key:String,max:Int)=RecruitmentRules.text(input,key,max).also{if(it.any{c->c.code<32})JobRules.fail("配置字段格式无效",400)}
        val sign=text("signName",100);val template=text("templateCode",64);val code=text("codeParam",64);val expiry=text("expireParam",64)
        if(template.isNotEmpty()&&!Regex("SMS_[0-9]+").matches(template))JobRules.fail("模板号应为 SMS_ 加数字",400)
        if(code.isNotEmpty()){
            val name=Regex("[A-Za-z_][A-Za-z0-9_]{0,63}")
            if(!name.matches(code)||(expiry.isNotEmpty()&&(!name.matches(expiry)||expiry==code)))JobRules.fail("短信模板变量名无效",400)
        }
        else if(expiry.isNotEmpty())JobRules.fail("请先填写验证码变量名",400)
        if(enabled&&(sign.isBlank()||template.isBlank()||code.isBlank()))JobRules.fail("启用前请补齐短信签名、模板号及验证码变量名",400)
        return mapOf("enabled" to enabled,"signName" to sign,"templateCode" to template,"codeParam" to code,"expireParam" to expiry)
    }
    fun public(row:Map<String,Any?>,keyIdConfigured:Boolean,secretConfigured:Boolean):Map<String,Any?> =
        row.filterKeys{it in setOf("enabled","signName","templateCode","codeParam","expireParam","revision")}+
            mapOf("provider" to "aliyun","accessKeyIdConfigured" to keyIdConfigured,"accessKeySecretConfigured" to secretConfigured)
}

/** No data-class toString: this value contains decrypted credentials. */
internal class SmsRuntime(val enabled:Boolean,val accessKeyId:String,val accessKeySecret:String,val signName:String,
                          val templateCode:String,val codeParam:String,val expireParam:String) {
    fun requireReady() {
        if(!enabled)JobRules.fail("短信验证尚未启用，请联系管理员",503)
        if(accessKeyId.isBlank()||accessKeySecret.isBlank()||signName.isBlank()||!Regex("SMS_[0-9]+").matches(templateCode))
            JobRules.fail("阿里云短信凭据、签名或登录模板尚未配置",503)
        AliyunSmsProtocol.loginVariables("000000",5,codeParam,expireParam)
    }
}

@Component
class SmsSettingsService {
    private val columns="id,enabled,sign_name,template_code,code_param,expire_param,credential_cipher,key_id,revision"
    private fun row(db:AnylineService<*> = RecruitmentDb.db())=RecruitmentDb.query(db,
        "select $columns from hr_sms_configuration where tenant_id=? and application_id=?",RecruitmentDb.scope).singleOrNull()
    private fun unconfigured()=SmsRuntime(false,"","","","","code","")
    private fun keyId()=Solon.cfg().get("zz.platform.sd.auth.ext-login.credential-key-id","env-v1")
    private fun key():String {
        val value=Solon.cfg().get("zz.platform.sd.auth.ext-login.credential-key","")
        if(runCatching{Base64.getDecoder().decode(value).size}.getOrNull()!=32)JobRules.fail("短信凭据加密主密钥未配置",503)
        return value
    }
    private fun credentials(row:Map<String,Any?>):Map<String,Any?> {
        if(row["credentialCipher"]==null)return emptyMap()
        if(row["keyId"]!=keyId())JobRules.fail("短信凭据加密版本不匹配",503)
        val payload=try{RecruitmentDb.jsonMap(AesGcmUtil.decrypt(row["credentialCipher"].toString(),key()))}
            catch(_:Exception){JobRules.fail("短信凭据解密失败，请检查服务端加密配置",503)}
        if(payload["scope"]!=RecruitmentDb.scope||payload["purpose"]!="hr_sms_v1"||payload["id"]!=row["id"].toString())
            JobRules.fail("短信凭据与当前配置不匹配",503)
        return payload
    }
    internal fun runtime():SmsRuntime {
        val row=row()?:return unconfigured()
        val secret=credentials(row)
        return SmsRuntime(row["enabled"]==true,secret["accessKeyId"]?.toString().orEmpty(),secret["accessKeySecret"]?.toString().orEmpty(),
            row["signName"].toString(),row["templateCode"].toString(),row["codeParam"].toString(),row["expireParam"].toString())
    }
    fun detail():Map<String,Any?> {
        val row=row()
        if(row==null)return SmsSettingsRules.public(mapOf("enabled" to false,"signName" to "",
            "templateCode" to "","codeParam" to "code","expireParam" to "","revision" to 0),false,false)
        val secret=credentials(row)
        return SmsSettingsRules.public(row,!secret["accessKeyId"]?.toString().isNullOrBlank(),!secret["accessKeySecret"]?.toString().isNullOrBlank())
    }
    fun save(input:Map<String,Any?>,actor:RecruitmentDb.Actor):Map<String,Any?> {
        val values=SmsSettingsRules.values(input)
        fun credential(name:String)=RecruitmentRules.text(input,name,256).also{if(it.any{c->c.isWhitespace()||c.code<32})JobRules.fail("密钥格式无效",400)}
        val newId=credential("accessKeyId");val newSecret=credential("accessKeySecret")
        RecruitmentDb.tx{db->
            RecruitmentDb.query(db,"select pg_advisory_xact_lock(hashtext(?))",listOf("sms-config:${RecruitmentDb.scope}"))
            val old=row(db);val revision=old?.get("revision")?.toString()?.toInt()?:0
            if(input["expectedRevision"]?.toString()!=revision.toString())JobRules.fail("短信配置已变化，请刷新后重试",409)
            val previous=old?.let(::credentials).orEmpty()
            val oldId=previous["accessKeyId"]?.toString().orEmpty()
            val oldSecret=previous["accessKeySecret"]?.toString().orEmpty()
            if(newId.isNotBlank()&&newId!=oldId&&oldSecret.isNotBlank()&&newSecret.isBlank())JobRules.fail("更换 AccessKey ID 时请同时填写对应的 Secret",400)
            val accessKeyId=newId.ifBlank{oldId};val accessKeySecret=newSecret.ifBlank{oldSecret}
            if(values["enabled"]==true&&(accessKeyId.isBlank()||accessKeySecret.isBlank()))JobRules.fail("启用前请补齐 AccessKey ID 和 Secret",400)
            val id=old?.get("id")?.let{JobRules.positiveId(it)}?:RecruitmentDb.id()
            val cipher=if(accessKeyId.isBlank()&&accessKeySecret.isBlank())null else AesGcmUtil.encrypt(RecruitmentDb.encode(mapOf(
                "scope" to RecruitmentDb.scope,"purpose" to "hr_sms_v1","id" to id.toString(),"accessKeyId" to accessKeyId,"accessKeySecret" to accessKeySecret)),key())
            val data=values+mapOf("credentialCipher" to cipher,"keyId" to if(cipher==null)null else keyId(),"revision" to revision+1)
            if(old==null)RecruitmentDb.insert(db,"hr_sms_configuration",data,actor,id)else RecruitmentDb.update(db,"hr_sms_configuration",id,data,actor)
            RecruitmentDb.insert(db,"hr_audit",mapOf("entityType" to "sms_configuration","entityId" to id,"operation" to "save",
                "reason" to "更新短信配置","metadata" to RecruitmentDb.encode(mapOf("enabled" to values["enabled"],"revision" to revision+1))),actor)
        }
        return detail()
    }
}

@Dataset(type=DatasetType.BEAN,applicationId="hr",modelId="smsSettings",datasetIds=["detail","save"])
@Component
class SmsSettingsDataset(private val service:SmsSettingsService):BeanDataset(){
    private fun actor(c:Context):RecruitmentDb.Actor {
        if(c.zzUrl.menuId!="smsSettings")JobRules.fail("短信配置入口无效",403)
        return SettingsAccess.actor(c)
    }
    fun detail(c:Context):Any{actor(c);JobRules.rejectUnknown(c.getParam("smsSettings","detail").orEmpty(),emptySet());return mapOf("data" to service.detail())}
    fun save(c:Context):Any=mapOf("data" to service.save(c.getParam("smsSettings","save").orEmpty(),actor(c)))
}
