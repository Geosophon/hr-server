package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.core.exception.ZZException
import java.time.LocalDateTime
import kotlin.test.*

class ResumeShareRulesTest {
    @Test fun `random links are bounded and cannot select other routes`() {
        val values = (1..100).map { ResumeShareRules.token() }
        assertEquals(100, values.distinct().size)
        values.forEach { assertTrue(ResumeShareRules.publicPath("resume-shares/$it")) }
        for (path in listOf("resume-shares/1", "resume-shares/" + values.first() + "/asset", "hr/qw/applicationList/detail", "candidate-assets/content", "resume-shares/../admin")) assertFalse(ResumeShareRules.publicPath(path))
        assertEquals(listOf(1L, 2L), ResumeShareRules.ids(listOf("2", "1", "2")))
        assertFailsWith<ZZException> { ResumeShareRules.ids(emptyList<String>()) }
        assertFailsWith<ZZException> { ResumeShareRules.ids((1..51).toList()) }
    }
    @Test fun `expiry and revocation are enforced at boundary`() {
        val now = LocalDateTime.of(2026, 10, 29, 3, 0)
        assertTrue(ResumeShareRules.active(mapOf("expiresAt" to now.plusSeconds(1).toString()+"Z"), now))
        assertFalse(ResumeShareRules.active(mapOf("expiresAt" to now.toString()+"Z"), now))
        assertFalse(ResumeShareRules.active(mapOf("expiresAt" to now.plusDays(7).toString()+"Z", "revokedAt" to now), now))
    }
    @Test fun `public backend origin cannot be selected by viewer`() {
        assertEquals("https://example.test/hr/hr-server-test", ResumeShareRules.base("https://example.test/hr/hr-server-test/"))
        for (url in listOf("", "http://example.test", "https://u:p@example.test", "https://example.test/?token=1", "https://example.test/#x", "https://example.test/../x")) assertFailsWith<ZZException> { ResumeShareRules.base(url) }
    }
    @Test fun `signature matches official enterprise example`() {
        assertEquals("0f9de62fce790f9a083d5c99e95740ceb90c27ed", ResumeShareMenus.signature("sM4AOVdWfPE4DxkXGEs8VMCPGGVi4C3VM0P37wVUCFvkVAy_90u5h9nbSlYy3-Sl-HhTdfl2fzFy1AOcHKP7qg", "Wm3WZYTPz0wzccnW", 1414587457, "http://mp.weixin.qq.com?params=value#ignored"))
    }
}
