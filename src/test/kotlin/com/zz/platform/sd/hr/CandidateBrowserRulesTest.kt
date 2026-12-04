package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.CandidateBrowserRules
import kotlin.test.*

class CandidateBrowserRulesTest {
    @Test fun `local desktop testing requires explicit flag and development environment`() {
        for(env in listOf("dev","test"))assertTrue(CandidateBrowserRules.allowed(env,true,"http://localhost:1239","127.0.0.1","Chrome"))
        assertTrue(CandidateBrowserRules.allowed("dev",true,"http://127.0.0.1:1239","::1","Safari"))
        for(env in listOf("production","prod",null))assertFalse(CandidateBrowserRules.allowed(env,true,"http://localhost:1239","127.0.0.1","Chrome"))
        assertFalse(CandidateBrowserRules.allowed("dev",false,"http://localhost:1239","127.0.0.1","Chrome"))
    }
    @Test fun `wechat and nonlocal requests cannot use browser test identities`() {
        for(origin in listOf(null,"http://other.example","http://localhost.evil:1239","http://evil@localhost:1239","http://localhost:1239/resume","http://localhost:1239?x=1"))assertFalse(CandidateBrowserRules.allowed("dev",true,origin,"127.0.0.1","Chrome"))
        assertFalse(CandidateBrowserRules.allowed("dev",true,"http://localhost:1239","192.168.250.20","Chrome"))
        assertFalse(CandidateBrowserRules.allowed("dev",true,"http://localhost:1239","127.0.0.1","Chrome MicroMessenger"))
    }
}
