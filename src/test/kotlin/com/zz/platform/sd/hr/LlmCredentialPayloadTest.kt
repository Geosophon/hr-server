package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.core.util.AesGcmUtil
import com.zz.platform.sd.hr.ai.LlmCredentialPayload
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import java.util.Base64
import java.util.UUID
import kotlin.test.*

class LlmCredentialPayloadTest {
    private fun encode(ref:String,value:String)=LlmCredentialPayload.encode(ref,value,listOf("zz","hr"))
    private fun decode(ref:String,value:String)=LlmCredentialPayload.decode(ref,value,listOf("zz","hr"))
    private val ref=UUID.randomUUID().toString()
    @Test fun `credentials are bound to tenant application and immutable reference`() {
        val encoded=encode(ref," synthetic-secret ")
        assertEquals("synthetic-secret",decode(ref,encoded))
        val value=RecruitmentDb.jsonMap(encoded)
        for(change in listOf(mapOf("tenantId" to "other"),mapOf("applicationId" to "other"),mapOf("reference" to UUID.randomUUID().toString()),mapOf("secret" to 123),mapOf("extra" to "untrusted"))) {
            val error=assertFailsWith<ZZException>{decode(ref,RecruitmentDb.encode(value+change))}
            assertEquals(503,error.code);assertFalse(error.message.orEmpty().contains("synthetic-secret"))
        }
    }
    @Test fun `AES GCM encryption is randomized and detects wrong keys and modified ciphertext`() {
        val key=Base64.getEncoder().encodeToString(ByteArray(32){(it+1).toByte()})
        val plain=encode(ref,"synthetic-secret")
        val a=AesGcmUtil.encrypt(plain,key);val b=AesGcmUtil.encrypt(plain,key)
        assertNotEquals(a,b);assertFalse(a.contains("synthetic-secret"))
        assertEquals("synthetic-secret",decode(ref,AesGcmUtil.decrypt(a,key)))
        val changed=Base64.getDecoder().decode(a).also{it[it.lastIndex]=(it.last().toInt() xor 1).toByte()}
        assertFails{AesGcmUtil.decrypt(Base64.getEncoder().encodeToString(changed),key)}
        assertFails{AesGcmUtil.decrypt(a,Base64.getEncoder().encodeToString(ByteArray(32){42}))}
    }
    @Test fun `invalid references and secrets are rejected without echoing input`() {
        for(secret in listOf(" ","s".repeat(4097),"secret\nheader"))assertFailsWith<ZZException>{encode(ref,secret)}
        for(reference in listOf("../entries.json","other",ref.uppercase()))assertFailsWith<ZZException>{LlmCredentialPayload.reference(reference)}
        assertFailsWith<ZZException>{decode(ref,"not-json")}
    }
}
