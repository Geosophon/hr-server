package com.zz.platform.sd.hr

import com.zz.platform.sd.auth.ext.model.ExternalAuthClient
import com.zz.platform.sd.auth.ext.model.ExternalConnection
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.PlatformWechatRules
import com.zz.platform.sd.hr.security.CandidateRoutes
import kotlin.test.*

class PlatformWechatRulesTest {
    private val connection=ExternalConnection(id=10,tenantId="zz",connectionCode="selected",connectionName="公众号",providerType="wechat-mp")
    private val client=ExternalAuthClient(id=20,connectionId=10,tenantId="zz",clientCode="account",clientName="公众号应用",appId="wxSynthetic123",scope="snsapi_base")

    @Test fun `account selection uses exact tenant provider and stable code rather than display name`() {
        val other=connection.copy(id=11,tenantId="other")
        assertEquals(connection,PlatformWechatRules.connection(listOf(other,connection),"zz","selected"))
        assertEquals(connection.copy(connectionName="已改名"),PlatformWechatRules.connection(listOf(connection.copy(connectionName="已改名")),"zz","selected"))
        for(rows in listOf(listOf(other),listOf(connection.copy(enabled=false)),listOf(connection.copy(providerType="wecom")),listOf(connection,connection.copy(id=12))))
            assertFailsWith<ZZException>{PlatformWechatRules.connection(rows,"zz","selected")}
    }

    @Test fun `application selection rejects foreign disabled ambiguous and non silent clients`() {
        assertEquals(client,PlatformWechatRules.client(listOf(client,client.copy(id=21,tenantId="other")),connection,"account"))
        for(rows in listOf(listOf(client.copy(connectionId=11)),listOf(client.copy(enabled=false)),listOf(client.copy(scope="snsapi_userinfo")),listOf(client.copy(authFlow="QR_CONNECT")),listOf(client,client.copy(id=21))))
            assertFailsWith<ZZException>{PlatformWechatRules.client(rows,connection,"account")}
    }

    @Test fun `deployment entry must be fixed https and candidate auth routes are delegated`() {
        assertEquals("https://example.com/hr/hr-h5",PlatformWechatRules.https("https://example.com/hr/hr-h5/"))
        for(value in listOf("http://localhost:1239","https://example.com/?next=evil","https://user@example.com","https://example.com/#bad","https://example.com/a/../b"))
            assertFailsWith<ZZException>{PlatformWechatRules.https(value)}
        for(method in listOf("methods","captcha","send","login"))assertTrue(CandidateRoutes.delegated("hr/h5/candidateAuth/$method"))
        assertTrue(CandidateRoutes.delegated("hr/h5/candidateAuth/wechatUrl"))
        assertTrue(CandidateRoutes.delegated("hr/h5/candidatePortal/claimOffline"))
    }
}
