package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.*
import kotlin.test.*

class ResumeShareHtmlTest {
    private fun snapshot() = mapOf<String, Any?>("assetId" to "123", "files" to listOf("secret.pdf"), "internalSecret" to "不应分享的评价", "profile" to mapOf("name" to "合成应聘人"), "job" to mapOf("title" to "开发岗位"), "resumeData" to mapOf("baseInfo" to mapOf("name" to "合成应聘人", "phone" to "13812345678", "email" to "candidate@example.test", "weixin" to "cv_test_user", "website" to "https://private.example/cv", "address" to "秘密住址"), "workExperience" to listOf(mapOf("company" to "合成公司", "description" to "电话１３８-１２３４-５６７８；邮箱candidate@example.test；微信: cv_test_user。备注明细cv_test_user，网站https://private.example/cv", "startDate" to "2020-01-01")), "skills" to listOf("Kotlin"), "otherInfo" to mapOf("notes" to "<script>alert('xss')</script>")))
    @Test fun `contacts are absent from stored html including repeated free text and original metadata`() {
        val raw = snapshot(); val original = RecruitmentDb.encode(raw)
        val html = ResumeShareHtml.body(ResumeShareMasking.snapshot(raw))
        for (secret in listOf("13812345678", "１３８-１２３４-５６７８", "candidate@example.test", "cv_test_user", "private.example", "secret.pdf", "秘密住址", "不应分享的评价", "assetId", "files", "<script>")) assertFalse(html.contains(secret), secret)
        assertContains(html, "138****5678"); assertContains(html, "合成公司"); assertContains(html, "Kotlin"); assertContains(html, "2020-01-01"); assertContains(html, "&lt;script&gt;")
        assertEquals(original, RecruitmentDb.encode(raw))
    }
    @Test fun `legacy text is sanitised and freeze does not follow source mutations`() {
        val source = mutableMapOf<String, Any?>("resumeText" to "测试简历 电话: +86 138 1234 5678 Email: old@example.test <img src=x onerror=alert(1)>")
        val html = ResumeShareHtml.body(ResumeShareMasking.snapshot(source))
        source["resumeText"] = "changed 13998765432"
        for (value in listOf("138 1234 5678", "old@example.test", "<img", "13998765432", "changed")) assertFalse(html.contains(value))
        assertContains(html, "&lt;img")
    }
}
