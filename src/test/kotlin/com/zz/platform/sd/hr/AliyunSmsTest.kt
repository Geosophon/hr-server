package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.AliyunSmsProtocol
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import java.time.Instant
import kotlin.test.*

class AliyunSmsTest {
    @Test fun `signature matches published Aliyun RPC example`() {
        val parameters=mapOf("Timestamp" to "2016-02-23T12:46:24Z","Format" to "XML","AccessKeyId" to "testid",
            "Action" to "DescribeRegions","SignatureMethod" to "HMAC-SHA1",
            "SignatureNonce" to "3ee8c1b8-83d3-44af-a94f-4e0ad82fd6cf","Version" to "2014-05-26","SignatureVersion" to "1.0")
        assertEquals("OLeaidS1JvxuMvnyHOwuJ+uX5qY=",AliyunSmsProtocol.signature(parameters,"testsecret","GET"))
        assertNotEquals(AliyunSmsProtocol.signature(parameters,"testsecret","GET"),AliyunSmsProtocol.signature(parameters,"testsecret"))
    }

    @Test fun `UTF8 signatures and template JSON survive special characters`() {
        assertEquals("%20%2B%2A~%2F",AliyunSmsProtocol.encode(" +*~/"))
        val params=AliyunSmsProtocol.parameters("test-id","测试签名","SMS_482810189","13800000000",
            mapOf("code" to "001234"),Instant.parse("2026-10-23T01:02:03.456Z"),"test-nonce")
        assertEquals("2026-10-23T01:02:03Z",params["Timestamp"])
        assertEquals("001234",RecruitmentDb.jsonMap(params["TemplateParam"])["code"])
        assertEquals("SMS_482810189",params["TemplateCode"])
        val canonical=AliyunSmsProtocol.canonical(params)
        assertTrue(canonical.contains("SignName=%E6%B5%8B%E8%AF%95%E7%AD%BE%E5%90%8D"))
        assertTrue(canonical.contains("TemplateParam=%7B%22code%22%3A%22001234%22%7D"))
        assertNotEquals(params["SignatureNonce"],AliyunSmsProtocol.parameters("id","签名","SMS_1","13800000000",emptyMap())["SignatureNonce"])
    }

    @Test fun `only configured template variables are sent and invalid mappings fail closed`() {
        assertEquals(mapOf("code" to "001234"),AliyunSmsProtocol.loginVariables("001234",5,"code",""))
        assertEquals(mapOf("number" to "001234","minutes" to "5"),AliyunSmsProtocol.loginVariables("001234",5,"number","minutes"))
        for((codeName,expiryName) in listOf("" to "","code" to "code","code" to "{{expire}}","code&" to ""))
            assertFailsWith<ZZException>{AliyunSmsProtocol.loginVariables("001234",5,codeName,expiryName)}
        assertFailsWith<ZZException>{AliyunSmsProtocol.loginVariables("12345",5,"code","")}
    }

    @Test fun `HTTP success alone never establishes provider acceptance`() {
        val accepted=AliyunSmsProtocol.result(200,mapOf("Code" to "OK","RequestId" to "request-1","BizId" to "biz-1"))
        assertTrue(accepted.accepted)
        assertEquals("biz-1",accepted.bizId)
        for((status,body) in listOf(200 to emptyMap(),200 to mapOf("Code" to "isv.BUSINESS_LIMIT_CONTROL"),
            200 to mapOf("Code" to "ok"),500 to mapOf("Code" to "OK"),200 to mapOf("Message" to "OK")))
            assertFalse(AliyunSmsProtocol.result(status,body).accepted)
        assertNull(AliyunSmsProtocol.result(200,mapOf("Code" to "a secret\nbody")).code)
    }

    @Test fun `credentials and OTP are submitted in a bounded POST to the fixed HTTPS endpoint`() {
        val parameters=AliyunSmsProtocol.parameters("test-id","测试签名","SMS_482810189","13800000000",mapOf("code" to "001234"))
        val request=AliyunSmsProtocol.request(parameters,"test-secret")
        assertEquals("https://dysmsapi.aliyuncs.com/",request.uri().toString())
        assertEquals("POST",request.method())
        assertEquals(java.time.Duration.ofSeconds(12),request.timeout().get())
        assertTrue(request.headers().firstValue("Content-Type").get().startsWith("application/x-www-form-urlencoded"))
        val result=java.util.concurrent.CompletableFuture<String>()
        request.bodyPublisher().get().subscribe(object:java.util.concurrent.Flow.Subscriber<java.nio.ByteBuffer>{
            private val bytes=java.io.ByteArrayOutputStream()
            override fun onSubscribe(subscription:java.util.concurrent.Flow.Subscription){subscription.request(Long.MAX_VALUE)}
            override fun onNext(item:java.nio.ByteBuffer){val chunk=ByteArray(item.remaining());item.get(chunk);bytes.write(chunk)}
            override fun onError(failure:Throwable){result.completeExceptionally(failure)}
            override fun onComplete(){result.complete(bytes.toString("UTF-8"))}
        })
        val form=result.get(1,java.util.concurrent.TimeUnit.SECONDS).split('&').associate{part->
            val pair=part.split('=',limit=2);java.net.URLDecoder.decode(pair[0],"UTF-8") to java.net.URLDecoder.decode(pair[1],"UTF-8")}
        assertEquals(parameters,form-"Signature")
        assertEquals(AliyunSmsProtocol.signature(parameters,"test-secret"),form["Signature"])
        assertFalse(form.values.any{it.contains("test-secret")})
    }
}
