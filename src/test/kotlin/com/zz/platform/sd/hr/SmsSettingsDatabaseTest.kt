package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.settings.SmsSettingsService
import org.anyline.util.ConfigTable
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.noear.solon.Solon
import java.util.Base64
import kotlin.test.*

@EnabledIfSystemProperty(named="hr.integration",matches="true")
class SmsSettingsDatabaseTest {
    @Test fun `drafts encrypted credentials revisions and enable state survive database reload without sending`() {
        ConfigTable.IS_LOG_SQL_PARAM=false;ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR=false
        val master=Base64.getEncoder().encodeToString(ByteArray(32).also{java.security.SecureRandom().nextBytes(it)})
        Solon.start(HrServerApp::class.java,arrayOf("--server.port=38163","--dubbo.protocol.port=22363","--hr.worker.enabled=false",
            "--hr.agent-queue.enabled=false","--hr.mail-capture.enabled=false","--hr.offer.documents.enabled=false","--hr.meeting.enabled=false",
            "--solon.env=test","--zz.platform.sd.auth.ext-login.credential-key=$master"))
        try{IsolatedRecruitmentFixture().use{
            val ddl=javaClass.getResource("/db/sms_configuration_schema.sql")!!.readText()
            RecruitmentDb.execute(ddl,emptyList());RecruitmentDb.execute(ddl,emptyList())
            val service=Solon.context().getBean(SmsSettingsService::class.java)
            val actor=RecruitmentDb.Actor(0,"短信配置合成测试","employee")
            val input=mapOf("expectedRevision" to 0,"enabled" to false,"signName" to "","templateCode" to "SMS_482810189","codeParam" to "code","expireParam" to "")
            assertEquals(0,service.detail()["revision"])
            assertEquals(false,service.detail()["enabled"])
            assertEquals(false,service.detail()["accessKeySecretConfigured"])
            assertFailsWith<ZZException>{service.runtime().requireReady()}
            val draft=service.save(input,actor)
            assertEquals(false,draft["enabled"]);assertEquals(false,draft["accessKeySecretConfigured"])
            assertFailsWith<ZZException>{service.runtime().requireReady()}
            assertEquals(409,assertFailsWith<ZZException>{service.save(input,actor)}.code)
            assertFailsWith<ZZException>{service.save(input+mapOf("expectedRevision" to 1,"enabled" to true),actor)}
            assertFailsWith<ZZException>{service.save(input+mapOf("expectedRevision" to 1,"enabled" to true,"signName" to "合成签名"),actor)}
            val active=service.save(input+mapOf("expectedRevision" to 1,"enabled" to true,"signName" to "合成签名",
                "accessKeyId" to "synthetic-id","accessKeySecret" to "synthetic-secret"),actor)
            assertEquals(true,active["enabled"])
            service.save(input+mapOf("expectedRevision" to 2,"enabled" to true,"signName" to "合成签名"),actor)
            val reloaded=SmsSettingsService().runtime();reloaded.requireReady()
            assertEquals("synthetic-secret",reloaded.accessKeySecret)
            val stored=RecruitmentDb.query("select credential_cipher from hr_sms_configuration").single()["credentialCipher"].toString()
            assertFalse(stored.contains("synthetic-secret"));assertFalse(stored.contains("synthetic-id"))
            assertFalse(RecruitmentDb.encode(active).contains("synthetic-secret"))
            assertFailsWith<ZZException>{service.save(input+mapOf("expectedRevision" to 3,"accessKeyId" to "new-id"),actor)}
            service.save(input+mapOf("expectedRevision" to 3,"accessKeyId" to "new-id","accessKeySecret" to "new-secret"),actor)
            assertEquals("new-secret",SmsSettingsService().runtime().accessKeySecret)
            assertFailsWith<ZZException>{service.runtime().requireReady()}
            assertFalse(RecruitmentDb.encode(RecruitmentDb.query("select metadata from hr_audit where entity_type='sms_configuration'")).contains("synthetic-secret"))
        }}finally{Solon.stopBlock()}
    }
}
