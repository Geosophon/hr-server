package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.settings.SmsSettingsRules
import com.zz.platform.sd.hr.settings.SmsRuntime
import com.zz.platform.sd.hr.security.HrAccess
import com.zz.platform.sd.hr.security.HrPermissionPolicy
import kotlin.test.*

class SmsSettingsTest {
    @Test fun `SMS configuration belongs to settings capability only`() {
        assertTrue(HrPermissionPolicy.allows(HrAccess.SETTINGS,"smsSettings","save"))
        assertFalse(HrPermissionPolicy.allows(HrAccess.RECRUITER,"smsSettings","save"))
        assertFalse(HrPermissionPolicy.allows(HrAccess.OPERATOR,"smsSettings","search"))
    }
    private val draft=mapOf("enabled" to false,"signName" to "","templateCode" to "SMS_482810189","codeParam" to "code","expireParam" to "")
    @Test fun `incomplete drafts can be saved but cannot be enabled`() {
        assertEquals(false,SmsSettingsRules.values(draft)["enabled"])
        assertEquals(false,SmsSettingsRules.values(draft+mapOf("templateCode" to "","codeParam" to ""))["enabled"])
        assertFailsWith<ZZException>{SmsSettingsRules.values(draft+("enabled" to true))}
        assertEquals(true,SmsSettingsRules.values(draft+mapOf("enabled" to true,"signName" to "测试签名"))["enabled"])
        assertFailsWith<ZZException>{SmsSettingsRules.values(draft+("enabled" to "true"))}
    }
    @Test fun `malformed templates variables and unexpected fields are rejected`() {
        for(change in listOf(mapOf("templateCode" to "482810189"),mapOf("codeParam" to "code","expireParam" to "code"),
            mapOf("codeParam" to "{{code}}"),mapOf("signName" to "bad\nvalue"),mapOf("credentialCipher" to "injected")))
            assertFailsWith<ZZException>{SmsSettingsRules.values(draft+change)}
    }
    @Test fun `public response excludes both credential values and encrypted storage`() {
        val response=SmsSettingsRules.public(draft+mapOf("accessKeyId" to "sensitive-id","accessKeySecret" to "sensitive-secret",
            "credentialCipher" to "cipher","keyId" to "version","revision" to 1),true,true)
        assertTrue(response["accessKeyIdConfigured"]==true)
        assertFalse(response.values.any{it in listOf("sensitive-id","sensitive-secret","cipher","version")})
        assertFalse(response.keys.any{it in setOf("accessKeyId","accessKeySecret","credentialCipher","keyId")})
    }
    @Test fun `disabled and incomplete runtime settings block sending`() {
        assertFailsWith<ZZException>{SmsRuntime(false,"id","secret","签名","SMS_1","code","").requireReady()}
        assertFailsWith<ZZException>{SmsRuntime(true,"id","","签名","SMS_1","code","").requireReady()}
        assertFailsWith<ZZException>{SmsRuntime(true,"id","secret","","SMS_1","code","").requireReady()}
        SmsRuntime(true,"id","secret","签名","SMS_1","code","").requireReady()
    }
}
