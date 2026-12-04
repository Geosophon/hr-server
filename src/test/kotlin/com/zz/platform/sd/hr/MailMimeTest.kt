package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.mail.MailMime
import jakarta.mail.Session
import jakarta.mail.internet.MimeMessage
import java.util.Properties
import org.junit.jupiter.api.Test
import kotlin.test.*

class MailMimeTest {
    private fun message(html:String="<p>您好，简历见附件。</p>",file:String="resume.pdf",payload:String="JVBERi0xLjcKc3ludGhldGljCg==")=MimeMessage(Session.getInstance(Properties()),("MIME-Version: 1.0\r\nContent-Type: multipart/mixed; boundary=x\r\n\r\n--x\r\nContent-Type: text/html; charset=UTF-8\r\n\r\n$html\r\n--x\r\nContent-Type: application/pdf\r\nContent-Disposition: attachment; filename=\"$file\"\r\nContent-Transfer-Encoding: base64\r\n\r\n$payload\r\n--x--\r\n").byteInputStream())
    @Test fun `body extraction excludes active content and does not require a resume word in the subject`() {
        val body=MailMime.body(message("<script>fetch('https://example.test')</script><style>.x{}</style><p>您好，简历见附件。</p>"))
        assertTrue(body.text.contains("简历见附件"));assertFalse(body.text.contains("fetch("));assertFalse(body.truncated)
    }
    @Test fun `attachment bytes are checked independently from their claimed type and name`() {
        val files=MailMime.attachments(message(file="../../resume.pdf"))
        assertEquals("resume.pdf",files.single().name)
        val(bytes,mime)=MailMime.bytes(files.single());assertTrue(bytes.decodeToString().startsWith("%PDF-"));assertEquals("application/pdf",mime)
        assertFails{MailMime.bytes(MailMime.attachments(message(payload="bm90IGEgcmVzdW1l")).single())}
    }
    @Test fun `large or missing bodies do not become a certain negative`() {
        assertTrue(MailMime.body(message("x".repeat(21000))).truncated)
        assertEquals(1,MailMime.attachments(message()).size)
    }
    @Test fun `lossy charset decoding requires human review`() {
        val malformed=MimeMessage(Session.getInstance(Properties()),(("Content-Type: text/plain; charset=UTF-8\r\n\r\n").toByteArray()+byteArrayOf(0xc3.toByte(),0x28)).inputStream())
        assertTrue(MailMime.body(malformed).truncated)
        val unknown=MimeMessage(Session.getInstance(Properties()),"Content-Type: text/plain; charset=unknown-mail-charset\r\n\r\nsynthetic body".byteInputStream())
        assertTrue(MailMime.body(unknown).truncated)
    }
}
