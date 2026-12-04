package com.zz.platform.sd.hr

import com.zz.platform.sd.auth.ext.model.ExternalIdentityAccount
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.PlatformWecomRules
import kotlin.test.*

class PlatformWecomRulesTest {
    private val bound = ExternalIdentityAccount(connectionId=10,tenantId="zz",
        platformUserId=123,externalUserId="zhangsan",bindStatus="BOUND",syncStatus="ACTIVE")
    @Test fun `only unique active tenant binding may receive employee notifications`() {
        assertEquals("zhangsan",PlatformWecomRules.member(listOf(bound),"zz",10,123))
        for(accounts in listOf(emptyList(),listOf(bound,bound),listOf(bound.copy(tenantId="other")),
            listOf(bound.copy(connectionId=11)),listOf(bound.copy(platformUserId=124)),
            listOf(bound.copy(bindStatus="CONFLICT")),listOf(bound.copy(syncStatus="LEFT")),
            listOf(bound.copy(sourceDeleted=true)),listOf(bound.copy(externalUserId="@all")),
            listOf(bound.copy(externalUserId="a|b")))) {
            assertFailsWith<ZZException>{PlatformWecomRules.member(accounts,"zz",10,123)}
        }
    }
    @Test fun `official entry accepts hash login route but rejects credential urls and non https`() {
        val entry="https://www.example.invalid/sso/#/login/7GQQ9U"
        assertEquals(entry,PlatformWecomRules.entry(entry))
        for(url in listOf("http://localhost/login","https://user:pass@example.com/login","/login","https://example.com/login?secret=abc"))
            assertFailsWith<ZZException>{PlatformWecomRules.entry(url)}
    }
}
