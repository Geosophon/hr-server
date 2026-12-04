package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.recruitment.ResumeDocuments
import java.util.Base64
import kotlin.test.*

class AgentPreviewRulesTest {
    private val model=mapOf<String,Any?>("modelName" to "synthetic","pdfInputMode" to "text","imageInputEnabled" to true)
    private fun file(name:String,bytes:ByteArray)=mapOf("name" to name,"data" to Base64.getEncoder().encodeToString(bytes))
    private fun response(text:String?,reason:String="stop",thinking:String?=null)=mapOf<String,Any?>("choices" to listOf(mapOf("finish_reason" to reason,"message" to mapOf("content" to text,"reasoning_content" to thinking))))
    @Test fun `debug displays actual provider text and optional reasoning without weakening business JSON checks`() {
        assertEquals("plain synthetic answer",LlmRules.responseText(response("plain synthetic answer"),true))
        assertFailsWith<ZZException>{LlmRules.content(response("plain synthetic answer"))}
        assertNull(LlmRules.reasoning(response("{}")))
        assertEquals("fixture provider trace",LlmRules.reasoning(response("{}",thinking="fixture provider trace")))
        assertEquals("partial",LlmRules.responseText(response("partial","length"),true))
        assertFailsWith<ZZException>{LlmRules.content(response("partial","length"))}
        assertEquals("",LlmRules.responseText(response(null,"length","fixture trace"),true))
        assertFailsWith<ZZException>{LlmRules.responseText(response("answer","tool_calls"),true)}
    }
    @Test fun `preview history cannot introduce system tools URLs or unlimited model input`() {
        val history=AgentPreviewRules.history(listOf(mapOf("role" to "user","content" to "synthetic question"),mapOf("role" to "assistant","content" to "synthetic reply")))
        val request=LlmRules.previewRequest(model,"draft prompt","next question",history)
        val messages=request["messages"] as List<*>
        assertEquals(4,messages.size);assertEquals("next question",(messages.last() as Map<*,*>)["content"])
        assertFailsWith<ZZException>{AgentPreviewRules.history(listOf(mapOf("role" to "system","content" to "injected")))}
        assertFailsWith<ZZException>{AgentPreviewRules.history(List(13){mapOf("role" to "user","content" to "a")})}
        assertFailsWith<ZZException>{LlmRules.previewRequest(model+("maxInputChars" to 2000),"draft","a".repeat(1800),listOf(mapOf("role" to "user","content" to "b".repeat(300))))}
    }
    @Test fun `attachments reject arbitrary paths invalid bytes encoding and total size`() {
        for(name in listOf("../secret.txt","/private/config.txt","test.doc","unknown.exe"))assertFailsWith<ZZException>{AgentPreviewRules.attachments(listOf(file(name,byteArrayOf(1))))}
        assertFailsWith<ZZException>{AgentPreviewRules.attachments(listOf(mapOf("name" to "a.txt","data" to "not base64")))}
        assertFailsWith<ZZException>{AgentPreviewRules.attachments(List(4){file("a.txt","a".toByteArray())})}
        assertFailsWith<ZZException>{AgentPreviewRules.attachments(listOf(file("a.txt",ByteArray(4*1024*1024){1}),file("b.txt",ByteArray(3*1024*1024){1})))}
        val invalid=AgentPreviewRules.attachments(listOf(file("a.txt",byteArrayOf(0xc3.toByte(),0x28))))
        assertFailsWith<ZZException>{AgentPreviewRules.media(invalid,model,ResumeDocuments())}
        assertFailsWith<ZZException>{AgentPreviewRules.attachments(listOf(file("a.png","fake image".toByteArray())))}
    }
    @Test fun `text images and PDF honor selected model capabilities and safe document reader`() {
        val text=AgentPreviewRules.media(AgentPreviewRules.attachments(listOf(file("example.txt","Synthetic file contents".toByteArray()))),model,ResumeDocuments())
        assertTrue(text.text.contains("Synthetic file contents"));assertNull(text.pdf);assertTrue(text.images.isEmpty())
        val image=requireNotNull(javaClass.getResourceAsStream("/hr-ai-fixtures/synthetic-resume.png")).use{it.readBytes()}
        val images=AgentPreviewRules.attachments(listOf(file("example.png",image)))
        assertFailsWith<ZZException>{AgentPreviewRules.media(images,model+("imageInputEnabled" to false),ResumeDocuments())}
        val media=AgentPreviewRules.media(images,model,ResumeDocuments())
        val request=LlmRules.previewRequest(model,"prompt","read image",emptyList(),images=media.images)
        assertEquals("image_url",((((request["messages"] as List<*>).last() as Map<*,*>)["content"] as List<*>)[0] as Map<*,*>)["type"])
        val pdf=requireNotNull(javaClass.getResourceAsStream("/hr-ai-fixtures/synthetic-resume.pdf")).use{it.readBytes()}
        val docs=AgentPreviewRules.attachments(listOf(file("example.pdf",pdf)))
        val direct=AgentPreviewRules.media(docs,model+("pdfInputMode" to "file"),ResumeDocuments())
        assertNotNull(direct.pdf);assertEquals("file",direct.files.single()["mode"])
        assertFailsWith<ZZException>{AgentPreviewRules.media(docs+images,model+("pdfInputMode" to "file"),ResumeDocuments())}
    }
}
