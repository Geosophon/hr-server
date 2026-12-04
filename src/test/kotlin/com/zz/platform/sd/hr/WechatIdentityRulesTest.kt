package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.WechatIdentityRules
import com.zz.platform.sd.core.exception.ZZException
import kotlin.test.*

class WechatIdentityRulesTest {
    @Test fun `accepted destinations are only own app paths`() {
        assertEquals("/resume?jobId=123",WechatIdentityRules.returnPath("/resume?jobId=123"))
        assertEquals("/resume?uploadId=123",WechatIdentityRules.returnPath("/resume?uploadId=123"))
        assertEquals("/resume?uploadId=123&jobId=456",WechatIdentityRules.returnPath("/resume?uploadId=123&jobId=456"))
        assertEquals("/me",WechatIdentityRules.returnPath(null))
        assertEquals("/applications/123",WechatIdentityRules.returnPath("/applications/123"))
        assertEquals("/live-interview/123",WechatIdentityRules.returnPath("/live-interview/123"))
    }
    @Test fun `foreign urls encoded delimiters and arbitrary query strings are rejected`() {
        for(path in listOf("https://other.example","//other.example","/resume?next=https://other.example","/resume%0d%0aLocation:other","/resume?jobId=123&openid=forged","/resume?uploadId=123&openid=forged","/resume?uploadId=123&next=https://other.example","/jobs/abc","/live-interview/abc","/live-interview/123?next=https://other.example"))assertFailsWith<ZZException>{WechatIdentityRules.returnPath(path)}
    }
}
