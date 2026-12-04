package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.mail.MailClassificationContract as Contract
import org.junit.jupiter.api.Test
import kotlin.test.*

class MailClassificationContractTest {
    private val result=mapOf("decision" to "resume","reason" to "明确求职，附件为简历","evidence" to listOf("body:1"),"suggestedJobText" to "研发工程师")
    @Test fun `decision evidence and suggestions are controlled by a strict output contract`() {
        assertEquals("resume",Contract.validate(result,Contract.sample)["decision"])
        assertFails{Contract.validate(result+("decision" to "delete_mail"),Contract.sample)}
        assertFails{Contract.validate(result+("evidence" to listOf("other-mail:1")),Contract.sample)}
        assertFails{Contract.validate(result+("evidence" to emptyList<String>()),Contract.sample)}
        assertFails{Contract.validate(result+("url" to "https://example.test/"),Contract.sample)}
    }
    @Test fun `a negative classification of truncated content requires human review`() {
        val output=Contract.validate(result+("decision" to "non_resume"),Contract.input("资料","部分正文",true))
        assertEquals("uncertain",output["decision"])
        assertTrue(Contract.prompt.contains("不访问链接"))
        assertEquals(true,Contract.input("资料","长".repeat(1001),false)["truncated"])
        assertEquals(true,Contract.input("资料",List(501){"一行"}.joinToString("\n"),false)["truncated"])
    }
}
