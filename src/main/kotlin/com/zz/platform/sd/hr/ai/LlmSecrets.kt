package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.core.util.AesGcmUtil
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import org.anyline.service.AnylineService
import org.noear.solon.annotation.Component
import org.noear.solon.Solon
import java.util.Base64
import java.util.UUID

/** Shared encrypted storage; immutable references keep queued requests and historical snapshots stable. */
@Component
class LlmSecrets {
    private val cache=LinkedHashMap<List<String>,String>(16,0.75f,true)
    /** Clear only after a successful model-save commit; serialize with loads to prevent stale refill. */
    @Synchronized fun clearCache(){cache.clear()}
    // Read the canonical properties directly, matching the migration rather than a separately bound bean.
    private val keyId get()=Solon.cfg().get("zz.platform.sd.auth.ext-login.credential-key-id","env-v1").ifBlank{"env-v1"}
    private fun key():String {
        val value=Solon.cfg().get("zz.platform.sd.auth.ext-login.credential-key","").trim()
        if(value.isBlank()||Base64.getDecoder().decode(value).size!=32)JobRules.fail("模型密钥加密配置无效",503)
        return value
    }
    @Synchronized fun get(reference:String?,db:AnylineService<*>?=null):String? {
        if(reference.isNullOrBlank())return null
        val ref=LlmCredentialPayload.reference(reference)
        val scope=RecruitmentDb.scope
        val cacheKey=scope+listOf(ref,keyId)
        cache[cacheKey]?.let{return it}
        val row=RecruitmentDb.query(db?:RecruitmentDb.db(),"select cipher_text,key_id,encryption_format from hr_llm_credential where tenant_id=? and application_id=? and reference=?",scope+ref).singleOrNull()?:return null
        if(row["encryptionFormat"]!=LlmCredentialPayload.FORMAT)JobRules.fail("模型密钥加密格式不受支持",503)
        if(row["keyId"]!=keyId)JobRules.fail("模型密钥加密版本与当前服务配置不一致，请检查 credential-key-id",503)
        val plaintext=try{AesGcmUtil.decrypt(row["cipherText"].toString(),key())}catch(_:Exception){JobRules.fail("模型密钥解密失败，请检查服务端 credential-key 配置；无需重新填写模型密钥",503)}
        val secret=LlmCredentialPayload.decode(ref,plaintext,scope)
        cache[cacheKey]=secret
        if(cache.size>256){val oldest=cache.keys.iterator();oldest.next();oldest.remove()}
        return secret
    }
    fun configured(reference:String?,db:AnylineService<*>?=null):Boolean {
        if(reference.isNullOrBlank())return false
        val ref=LlmCredentialPayload.reference(reference)
        val scope=RecruitmentDb.scope
        synchronized(this){if(cache.containsKey(scope+listOf(ref,keyId)))return true}
        return RecruitmentDb.query(db?:RecruitmentDb.db(),"select id from hr_llm_credential where tenant_id=? and application_id=? and reference=?",scope+ref).isNotEmpty()
    }
    fun store(value:String):String=RecruitmentDb.tx{db->store(value,db)}
    fun store(value:String,db:AnylineService<*>,actor:RecruitmentDb.Actor=RecruitmentDb.system):String {
        val ref=UUID.randomUUID().toString()
        val payload=LlmCredentialPayload.encode(ref,value)
        val version=keyId
        if(version.length>120)JobRules.fail("模型密钥加密版本配置无效",503)
        val ciphertext=try{AesGcmUtil.encrypt(payload,key())}catch(_:Exception){JobRules.fail("模型密钥无法加密保存，请检查服务端 credential-key 配置",503)}
        RecruitmentDb.insert(db,"hr_llm_credential",mapOf("reference" to ref,"cipherText" to ciphertext,"keyId" to version,"encryptionFormat" to LlmCredentialPayload.FORMAT),actor)
        return ref
    }
}
