package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.security.CandidateRoutes
import com.zz.platform.sd.hr.security.PublicJobRoutes
import com.zz.platform.sd.core.exception.ZZException
import kotlin.test.*

class PhaseCompletionRulesTest {
    @Test fun `six digit claim codes preserve leading zeroes and accept unexpired legacy syntax`() {
        val codes=(1..100).map{ClaimRules.freshCode()}
        codes.forEach{assertTrue(Regex("[0-9]{6}").matches(it));assertEquals(it,ClaimRules.code(it))}
        assertEquals("+8619900000001",ClaimRules.phone("+86 (199) 0000-0001"))
        assertEquals("000001",ClaimRules.code(" 000001 "))
        assertEquals("23456789ABCDEFGH",ClaimRules.code("2345-6789-abcd-efgh"))
        for(value in listOf("12345","1234567","12A456","１２３４５６",""))assertFailsWith<ZZException>{ClaimRules.code(value)}
        assertFailsWith<ZZException>{ClaimRules.phone("not-a-phone")}
        assertTrue("hr/h5/candidatePortal/claimOffline" in CandidateRoutes.privatePaths)
        assertFalse("hr/h5/candidatePortal/claimOffline" in CandidateRoutes.publicPaths)
        assertTrue(PublicJobRoutes.isPublic("hr/h5/companyPortal/detail"))
    }
    @Test fun `duplicate short codes retry and exhaustion is bounded`() {
        val generated=ArrayDeque(listOf("000001","000001","000002"))
        val attempts=mutableListOf<String>()
        assertEquals("000002",ClaimRules.unusedCode(generate={generated.removeFirst()}){attempts+=it;it!="000001"})
        assertEquals(listOf("000001","000001","000002"),attempts)
        var count=0
        assertEquals(409,assertFailsWith<ZZException>{ClaimRules.unusedCode(generate={count++;"000001"}){false}}.code)
        assertEquals(20,count)
    }
    @Test fun `template fields are configurable and cannot expose scores or arbitrary payload keys`() {
        val template=mapOf("templateId" to "synthetic_template_id","fields" to mapOf("thing1" to "title","character_string2" to "reference"))
        val body=WechatTemplateRules.body(template,"synthetic_openid","https://example.invalid/applications/1","123",mapOf("title" to "面试安排更新","reference" to "123"))
        assertEquals("123",body["client_msg_id"]);assertEquals("synthetic_openid",body["touser"])
        assertFailsWith<ZZException>{WechatTemplateRules.body(template+("fields" to mapOf("thing1" to "score")),"id","url","id",mapOf("score" to "80"))}
        assertFailsWith<ZZException>{WechatTemplateRules.body(template,"id","url","id",mapOf("title" to "过长内容".repeat(20),"reference" to "123"))}
        assertFailsWith<ZZException>{WechatTemplateRules.body(template+("fields" to mapOf("time2" to "time")),"id","url","id",emptyMap())}
    }
}
