package com.zz.platform.sd.hr.mail

import com.zz.platform.sd.core.db.getSysDb
import com.zz.platform.sd.core.util.AesGcmUtil
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.HrAccess
import org.anyline.service.AnylineService
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import java.util.Base64
import java.util.UUID

internal object MailDb {
    const val CONNECTION="id,name,provider,email,host,port,folder,credential_ref,owner_id,enabled,scope_version,capture_mode,since_at,interval_seconds,rules_config::text as rules_config,rules_revision,uid_validity,history_upper_uid,scan_uid,initialized,next_sync_at,last_sync_at,tested_revision,health,error_code,lease_token,lease_until,revision"
    const val MESSAGE="id,connection_id,scope_version,uid_validity,uid,message_id_header,subject,sender,internal_date,header_snapshot::text as header_snapshot,rule_snapshot::text as rule_snapshot,title_decision,body_decision,classification_result::text as classification_result,decision,reason,phase,state,body_storage_key,body_hash,truncated,active_call_id,attempt,read_attempts,error_code,available_at,lease_token,lease_until,transfer_manifest::text as transfer_manifest,revision,found_time"
    const val PART="id,message_id,part_path,file_name,content_id,disposition,mime_type,declared_size,byte_size,sha256,storage_key,state,error_code,linked_asset_id"
    fun connection(id:Long,db:AnylineService<*> = RecruitmentDb.db(),lock:Boolean=false)=RecruitmentDb.row(db,"hr_mail_connection",id,CONNECTION,lock)
    fun message(id:Long,db:AnylineService<*> = RecruitmentDb.db(),lock:Boolean=false)=RecruitmentDb.row(db,"hr_mail_message",id,MESSAGE,lock)
    fun parts(id:Long)=RecruitmentDb.query("select $PART from hr_mail_part where tenant_id=? and application_id=? and message_id=? order by id",RecruitmentDb.scope+id)
    fun event(db:AnylineService<*>,connection:Long,message:Long?,type:String,reason:String,actor:RecruitmentDb.Actor,payload:Map<String,Any?> = emptyMap()) {
        RecruitmentDb.insert(db,"hr_mail_event",mapOf("connectionId" to connection,"messageId" to message,"eventType" to type,"reason" to reason.take(1000),"payload" to RecruitmentDb.encode(payload)),actor)
    }
    fun publicConnection(row:Map<String,Any?>)=row.filterKeys{it !in setOf("credentialRef","leaseToken","leaseUntil")}+mapOf("configured" to !row["credentialRef"].toString().let{it=="null"||it.isBlank()},"rulesConfig" to RecruitmentDb.jsonMap(row["rulesConfig"]))
}

object MailAccess {
    fun owner(connection:Map<String,Any?>):RecruitmentDb.Actor {
        val id=JobRules.positiveId(connection["ownerId"])
        val user=RecruitmentDb.query(getSysDb(),"select id,name from zz_user where id=? and status=1",listOf(id)).singleOrNull()?:JobRules.fail("采集负责人已失效",403)
        return RecruitmentDb.Actor(id,user["name"].toString(),"employee").also{if(!HrAccess.hasButton(it,"mailCaptureList","search"))JobRules.fail("采集负责人缺少采集按钮权限",403)}
    }
    fun require(connection:Map<String,Any?>,actor:RecruitmentDb.Actor) {
        HrAccess.requireEmployee(actor)
        if(!HrAccess.root(actor)&&actor.id.toString()!=connection["ownerId"].toString())JobRules.fail("无权查看此邮箱采集资料",403)
    }
    internal fun sourceCurrent(db:AnylineService<*>,call:Map<String,Any?>):Boolean {
        if(!Solon.cfg().getBool("hr.mail-capture.enabled",false)||!Solon.cfg().getBool("hr.recruitment.enabled",false))return false
        val source=MailDb.message(JobRules.positiveId(call["sourceId"]),db)
        val connection=MailDb.connection(JobRules.positiveId(source["connectionId"]),db)
        if(connection["enabled"]!=true||source["scopeVersion"]!=connection["scopeVersion"]||source["revision"].toString()!=call["sourceRevision"].toString()||source["attempt"].toString()!=call["attempt"].toString()||source["state"] !in setOf("running","pending","retry_wait"))return false
        return try{owner(connection);true}catch(_:com.zz.platform.sd.core.exception.ZZException){false}
    }
}

@Component
class MailSecrets {
    private val keyId get()=Solon.cfg().get("zz.platform.sd.auth.ext-login.credential-key-id","env-v1")
    private fun key():String {val value=Solon.cfg().get("zz.platform.sd.auth.ext-login.credential-key","");if(runCatching{Base64.getDecoder().decode(value).size}.getOrNull()!=32)JobRules.fail("邮箱凭据加密主密钥未配置",503);return value}
    fun store(db:AnylineService<*>,connectionId:Long,value:String,actor:RecruitmentDb.Actor):String {
        if(value.isBlank()||value.length>4096||value.any{it.code<32})JobRules.fail("邮箱授权凭据格式无效",400)
        val reference=UUID.randomUUID().toString()
        val payload=RecruitmentDb.encode(mapOf("scope" to RecruitmentDb.scope,"purpose" to "mail_capture","connectionId" to connectionId.toString(),"reference" to reference,"secret" to value))
        RecruitmentDb.insert(db,"hr_mail_credential",mapOf("connectionId" to connectionId,"reference" to reference,"cipherText" to AesGcmUtil.encrypt(payload,key()),"keyId" to keyId,"encryptionFormat" to "mail-aes-gcm-v1"),actor)
        return reference
    }
    fun get(connection:Map<String,Any?>):String {
        val id=JobRules.positiveId(connection["id"]);val ref=connection["credentialRef"] as? String?:JobRules.fail("请配置邮箱客户端授权凭据",503)
        val row=RecruitmentDb.query("select cipher_text,key_id,encryption_format from hr_mail_credential where tenant_id=? and application_id=? and connection_id=? and reference=?",RecruitmentDb.scope+listOf(id,ref)).singleOrNull()?:JobRules.fail("邮箱凭据不存在",503)
        if(row["keyId"]!=keyId||row["encryptionFormat"]!="mail-aes-gcm-v1")JobRules.fail("邮箱凭据加密版本不匹配",503)
        val payload=try{RecruitmentDb.jsonMap(AesGcmUtil.decrypt(row["cipherText"].toString(),key()))}catch(_:Exception){JobRules.fail("邮箱凭据解密失败，请检查环境密钥",503)}
        if(payload["scope"]!=RecruitmentDb.scope||payload["purpose"]!="mail_capture"||payload["connectionId"]!=id.toString()||payload["reference"]!=ref)JobRules.fail("邮箱凭据与当前连接不匹配",503)
        return payload["secret"] as? String?:JobRules.fail("邮箱凭据内容无效",503)
    }
}
