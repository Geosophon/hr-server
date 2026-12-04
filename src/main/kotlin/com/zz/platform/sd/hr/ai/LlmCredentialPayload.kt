package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb

/** The authenticated encrypted payload also binds ciphertext to its tenant, application and reference. */
object LlmCredentialPayload {
    const val FORMAT="aes-256-gcm-v1"
    fun reference(value:String):String = value.takeIf{Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}").matches(it)}
        ?:JobRules.fail("模型凭据引用无效",503)
    fun secret(value:String):String {
        if(value.isBlank()||value.length>4096||value.any{it.code<32})JobRules.fail("模型密钥格式无效",400)
        return value.trim()
    }
    fun encode(ref:String,value:String,scope:List<String> = RecruitmentDb.scope):String=RecruitmentDb.encode(mapOf("tenantId" to scope[0],"applicationId" to scope[1],"reference" to reference(ref),"secret" to secret(value)))
    fun decode(ref:String,plaintext:String,scope:List<String> = RecruitmentDb.scope):String {
        val value=try{RecruitmentDb.jsonMap(plaintext)}catch(_:Exception){JobRules.fail("模型密钥数据损坏，无法解密使用",503)}
        if(value.keys!=setOf("tenantId","applicationId","reference","secret")||value["tenantId"]!=scope[0]||value["applicationId"]!=scope[1]||value["reference"]!=reference(ref))JobRules.fail("模型密钥与当前应用或引用不匹配",503)
        val rawSecret=value["secret"] as? String?:JobRules.fail("模型密钥数据损坏，无法解密使用",503)
        return try{secret(rawSecret)}catch(_:Exception){JobRules.fail("模型密钥数据损坏，无法解密使用",503)}
    }
}
