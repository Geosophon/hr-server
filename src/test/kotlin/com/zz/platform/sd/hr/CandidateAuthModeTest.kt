package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.CandidateAuthMode
import com.zz.platform.sd.hr.recruitment.CandidatePhoneAuthRules
import com.zz.platform.sd.hr.security.CandidateRoutes
import com.zz.platform.sd.core.exception.ZZException
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.core.JsonParser
import kotlin.test.*
import java.time.Duration
import java.time.LocalDateTime

class CandidateAuthModeTest {
    @Test fun `exactly one provider is selected and invalid configuration fails closed`(){
        assertEquals("wechat_mp",CandidateAuthMode.parse("openid"))
        assertEquals("phone_sms",CandidateAuthMode.parse("sms"))
        for(value in listOf("","both","phone","wechat_mp","OPENID","openid,sms"))assertFailsWith<ZZException>{CandidateAuthMode.parse(value)}
    }
    @Test fun `mode switch rejects the other provider and all legacy sessions`(){
        for(selected in listOf("wechat_mp","phone_sms")){
            CandidateAuthMode.requireProvider(selected,selected)
            for(value in listOf("wechat_mp","phone_sms","legacy_sms","unknown").filter{it!=selected})
                assertEquals(401,assertFailsWith<ZZException>{CandidateAuthMode.requireProvider(value,selected)}.code)
        }
    }
    @Test fun `SMS browser cookie and server session share a fixed thirty day lifetime`(){
        val lifetime=CandidateAuthMode.sessionLifetime("phone_sms")
        assertEquals(2592000,lifetime.seconds.toInt())
        val verifiedAt=LocalDateTime.of(2026,10,23,10,30)
        val expiresAt=verifiedAt.plusSeconds(lifetime.seconds)
        assertTrue(verifiedAt.plusDays(29).isBefore(expiresAt))
        assertTrue(expiresAt.minusNanos(1).isBefore(expiresAt))
        assertEquals(verifiedAt.plusDays(30),expiresAt)
        assertEquals(Duration.ofHours(8),CandidateAuthMode.sessionLifetime("wechat_mp"))
        assertFailsWith<ZZException>{CandidateAuthMode.sessionLifetime("legacy_sms")}
    }
    @Test fun `viewing application records always requires the selected candidate session`(){
        for(method in listOf("applications","detail","resumes")){
            val path="hr/h5/candidatePortal/$method"
            assertTrue(path in CandidateRoutes.privatePaths)
            assertFalse(path in CandidateRoutes.publicPaths)
        }
    }
    @Test fun `phone challenge and code reject ambiguous or oversized input`(){
        assertEquals("19900000000",CandidatePhoneAuthRules.phone("19900000000"))
        assertEquals("000001",CandidatePhoneAuthRules.code("000001"))
        assertEquals("a".repeat(43),CandidatePhoneAuthRules.challenge("a".repeat(43)))
        for(value in listOf("", "12345678901", "+8619900000000", "199000000000", "1990000000a"))assertFailsWith<ZZException>{CandidatePhoneAuthRules.phone(value)}
        for(value in listOf("12345","1234567","12 456","abcdef"))assertFailsWith<ZZException>{CandidatePhoneAuthRules.code(value)}
        for(value in listOf("a".repeat(42),"a".repeat(44),"/".repeat(43)))assertFailsWith<ZZException>{CandidatePhoneAuthRules.challenge(value)}
    }
    @Test fun `all auth endpoints have mapping and bypass only platform employee login`(){
        val mappings=javaClass.getResourceAsStream("/mappings/hr/hr-h5.yml")!!.use{ObjectMapper(YAMLFactory()).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(it)}
        for(method in listOf("methods","captcha","send","login")){
            val path="hr/h5/candidateAuth/$method"
            assertTrue(path in CandidateRoutes.publicPaths)
            assertFalse(path in CandidateRoutes.privatePaths)
            assertEquals("bean.$method",mappings["candidateAuth.$method"]["datasets"][0]["candidateAuth.$method"].asText())
            for((name,config) in EnvironmentConfigurationFixtures.configurations()){
                assertTrue(config.values.any{it=="/$path"},"$name must delegate $path")
            }
        }
    }
}
