package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.LlmRules
import com.zz.platform.sd.hr.recruitment.ResumeImageGroups
import kotlin.test.*

class ResumeImageGroupsTest {
    private fun page(key:String,name:String="合成甲",phone:String="19900000001")=mapOf("key" to key,"name" to name,"phone" to phone,"email" to "")
    private fun group(keys:List<String>,basis:String="identity",reason:String="两页均显示本人相同联系电话")=mapOf("pageKeys" to keys,"label" to "合成简历","basis" to basis,"reason" to reason,"evidence" to keys.map{mapOf("key" to it,"quote" to "本人联系电话19900000001")})
    private fun output(pages:List<Map<String,String>> = listOf(page("a"),page("b")),groups:List<Map<String,Any>> = listOf(group(listOf("b","a"))),unassigned:List<String> = emptyList())=mapOf("pages" to pages,"groups" to groups,"unassigned" to unassigned)
    @Test fun `shared contact proposes document order and never confirms a candidate`() {
        val checked=ResumeImageGroups.validate(output(),listOf("a","b"))
        assertEquals(listOf("b","a"),((checked["groups"] as List<*>).single() as Map<*,*>)["pageKeys"])
        assertEquals(true,checked["requiresHumanReview"])
        assertEquals(emptyList<String>(),checked["unassigned"])
    }
    @Test fun `conflicting names phones and emails are left unassigned`() {
        for(second in listOf(page("b",name="合成乙"),page("b",phone="19900000002"),page("b")+("email" to "other@example.test"))){
            val first=page("a")+("email" to "owner@example.test")
            val checked=ResumeImageGroups.validate(output(pages=listOf(first,second)),listOf("a","b"))
            assertEquals(emptyList<Any>(),checked["groups"]);assertEquals(listOf("a","b"),checked["unassigned"])
            assertTrue((checked["warnings"] as List<*>).isNotEmpty())
        }
    }
    @Test fun `same name alone and unsupported continuation cannot merge pages`() {
        val noContact=listOf(page("a",phone=""),page("b",phone=""))
        assertEquals(listOf("a","b"),ResumeImageGroups.validate(output(pages=noContact),listOf("a","b"))["unassigned"])
        val noEvidence=group(listOf("a","b"),"continuation")+("evidence" to emptyList<Any>())
        assertEquals(listOf("a","b"),ResumeImageGroups.validate(output(groups=listOf(noEvidence)),listOf("a","b"))["unassigned"])
        val continuation=group(listOf("b","a"),"continuation","第1页末句与第2页开头有重叠原文")
        assertEquals(1,(ResumeImageGroups.validate(output(pages=noContact,groups=listOf(continuation)),listOf("a","b"))["groups"] as List<*>).size)
    }
    @Test fun `missing duplicate invented pages and evidence are rejected`() {
        val bad=listOf(output(pages=listOf(page("a"),page("a"))),output(groups=listOf(group(listOf("a")))),output(groups=listOf(group(listOf("a","a")))),output(groups=listOf(group(listOf("a","x")))),output(unassigned=listOf("b")),output(groups=listOf(group(listOf("a","b"))+("evidence" to listOf(mapOf("key" to "x","quote" to "虚构"))))))
        bad.forEach{assertEquals(502,assertFailsWith<ZZException>{ResumeImageGroups.validate(it,listOf("a","b"))}.code)}
        val pending=ResumeImageGroups.validate(output(groups=emptyList(),unassigned=listOf("b","a")),listOf("a","b"))
        assertEquals(listOf("a","b"),pending["unassigned"])
    }
    @Test fun `manifest rejects unsupported files duplicate keys bad hash and oversized groups`() {
        fun file(key:String="a",name:String="page.png",size:Int=100,sha:String="a".repeat(64))=mapOf("key" to key,"fileName" to name,"size" to size,"sha256" to sha)
        assertEquals(listOf("b","a"),ResumeImageGroups.files(listOf(file("b"),file())).map{it.key})
        assertEquals(listOf("resume.pdf","resume.docx","resume.doc","page.png"),ResumeImageGroups.files(listOf(file("pdf","resume.pdf"),file("docx","resume.docx"),file("doc","resume.doc"),file())).map{it.fileName})
        assertEquals(20*1024*1024,ResumeImageGroups.files(listOf(file(size=20*1024*1024))).single().size)
        assertEquals(2,ResumeImageGroups.files(listOf(file(size=10*1024*1024),file("b",size=10*1024*1024))).size)
        for(raw in listOf(emptyList(),listOf(file(),file()),listOf(file(name="resume.exe")),listOf(file(sha="bad")),List(31){file("p$it")},listOf(file(size=20*1024*1024+1)),listOf(file(size=10*1024*1024),file("b",size=10*1024*1024+1))))assertFailsWith<ZZException>{ResumeImageGroups.files(raw)}
    }
    @Test fun `whole document request retains all thirty ordered image parts within aggregate byte limit`() {
        val model=mapOf<String,Any?>("modelName" to "synthetic","imageInputEnabled" to true)
        val images=List(30){LlmRules.ImageInput(byteArrayOf(it.toByte()),"image/png")}
        val body=LlmRules.request(model,"按页读取",mapOf("pageCount" to 30),images=images)
        val parts=((body["messages"] as List<*>).last() as Map<*,*>)["content"] as List<*>
        assertEquals(31,parts.size)
        assertTrue(parts.first().toString().contains("AA=="));assertTrue(parts[29].toString().contains("HQ=="))
        assertFailsWith<ZZException>{LlmRules.request(model,"",emptyMap(),images=images+images.first())}
        val boundary=List(2){LlmRules.ImageInput(ByteArray(10*1024*1024),"image/png")}
        assertNotNull(LlmRules.request(model,"",emptyMap(),images=boundary))
        assertFailsWith<ZZException>{LlmRules.request(model,"",emptyMap(),images=boundary+images.first())}
    }
}
