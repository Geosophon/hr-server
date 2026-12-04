package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.core.exception.ZZException
import kotlin.test.*

class RecruitmentRulesTest {
    @Test fun `human interview scores accept one decimal from zero to ten`(){
        for(value in listOf(0,10,8.1,"0.3","10.0"))assertEquals(0,RecruitmentRules.humanScore(value).compareTo(value.toString().toBigDecimal()))
        for(value in listOf(null,-0.1,10.1,8.12,Double.NaN,Double.POSITIVE_INFINITY,"invalid",mapOf("score" to 8)))assertFailsWith<ZZException>{RecruitmentRules.humanScore(value)}
    }
    private val valid=mapOf<String,Any?>("name" to "合成测试人员","education" to "bachelor","major" to "计算机","studentType" to "campus","graduationYear" to 2026)
    @Test fun `profile whitelist and typed limits protect identity and workflow fields`(){
        assertEquals(2026,RecruitmentRules.profile(valid)["graduationYear"])
        for(field in listOf("candidateId","phone","role","state","score","actorType"))assertFailsWith<ZZException>{RecruitmentRules.profile(valid+(field to "injected"))}
        assertFailsWith<ZZException>{RecruitmentRules.profile(valid+("name" to mapOf("html" to "x")))}
        assertFailsWith<ZZException>{RecruitmentRules.profile(valid+("studentType" to "other"))}
    }
    @Test fun `revision conflicts name the actual resource and still reject stale commands`() {
        val row=mapOf<String,Any?>("revision" to 4)
        val stale=mapOf<String,Any?>("expectedRevision" to 3)
        for(subject in listOf("智能体草稿","模型配置","记录")){
            val error=assertFailsWith<ZZException>{RecruitmentRules.checkRevision(row,stale,subject)}
            assertEquals(409,error.code);assertEquals("${subject}已被修改，请重新加载后操作",error.message)
            RecruitmentRules.checkRevision(row,mapOf("expectedRevision" to 4),subject)
        }
        assertEquals("记录已被修改，请重新加载后操作",assertFailsWith<ZZException>{RecruitmentRules.checkRevision(row,stale)}.message)
        assertEquals("职位已被修改，请重新加载后操作",assertFailsWith<ZZException>{JobRules.checkRevision(row,3)}.message)
        for(value in listOf(null,0,"invalid"))assertEquals(400,assertFailsWith<ZZException>{RecruitmentRules.checkRevision(row,mapOf("expectedRevision" to value),"智能体草稿")}.code)
    }
    @Test fun `meeting links cannot redirect to lookalikes credentials or unsafe schemes`(){
        assertEquals("https://meeting.tencent.com/dm/test",RecruitmentRules.meetingLink("https://meeting.tencent.com/dm/test"))
        for(url in listOf("http://meeting.tencent.com/dm/test","https://meeting.tencent.com.evil.test/x","https://evil.test/x","https://user:pass@meeting.tencent.com/x","javascript:alert(1)","https://work.weixin.qq.com/webapp/tm/test"))assertFailsWith<ZZException>{RecruitmentRules.meetingLink(url)}
    }
    @Test fun `manual meeting invitation extracts one safe link from multiline text`(){
        val link="https://meeting.tencent.com/dm/SYNTHETIC"
        val invitation="测试面试官 邀请您参加腾讯会议\n会议主题：面试\n会议时间：2026/10/15 14:00\n点击链接入会：${link}\n#腾讯会议：123-456-789"
        assertEquals(link,RecruitmentRules.meetingInvitationLink(invitation))
        for(text in listOf(link,"会议链接：<${link}>","点击链接（${link}）。", "会议邀请 ${link}\n再次进入：${link}","帮助 https://example.com/help\n会议：${link}"))assertEquals(link,RecruitmentRules.meetingInvitationLink(text))
        assertEquals("https://wemeet.qq.com/w/test?from=invite",RecruitmentRules.meetingInvitationLink("链接：https://wemeet.qq.com/w/test?from=invite。"))
        assertEquals("HTTPS://MEETING.TENCENT.COM/dm/test",RecruitmentRules.meetingInvitationLink("会议链接：HTTPS://MEETING.TENCENT.COM/dm/test"))
        val wecom="https://work.weixin.qq.com/webapp/tm/SYNTHETIC_MEETING"
        assertEquals(wecom,RecruitmentRules.meetingInvitationLink("会议主题：合成测试\n会议时间：2026/10/15 10:30–11:30\n发起人：测试人员\n\n点击链接加入会议或直接拨入会：\n$wecom"))
        assertEquals(wecom,RecruitmentRules.meetingInvitationLink(wecom))
    }
    @Test fun `manual invitation rejects missing unsafe ambiguous and oversized links`(){
        for(text in listOf("会议号：123-456-789","http://meeting.tencent.com/x","https://meeting.tencent.com.evil.test/x","https://user:pass@meeting.tencent.com/x","https://evil.test/?link=https://meeting.tencent.com/x","https://meeting.tencent.com:8443/x","https://meeting.tencent.com/"+"a".repeat(1000),"https://work.weixin.qq.com.evil.test/webapp/tm/test","https://user@work.weixin.qq.com/webapp/tm/test","http://work.weixin.qq.com/webapp/tm/test","https://work.weixin.qq.com/webapp/tm/","https://work.weixin.qq.com/webapp/tm/test/other","https://work.weixin.qq.com/webapp/tm/../other","https://work.weixin.qq.com/other/test"))assertFailsWith<ZZException>{RecruitmentRules.meetingInvitationLink(text)}
        assertEquals("邀请文字中包含多个会议链接，请只保留本次面试的链接",assertFailsWith<ZZException>{RecruitmentRules.meetingInvitationLink("https://meeting.tencent.com/dm/one\nhttps://wemeet.qq.com/w/two")}.message)
    }
    @Test fun `file validation checks content and names independently of client MIME`(){
        assertEquals("application/pdf",AssetService.validateBytes("pdf","%PDF-1.4\ntest".toByteArray()))
        assertFailsWith<ZZException>{AssetService.validateBytes("pdf","<script>x</script>".toByteArray())}
        assertFailsWith<ZZException>{AssetService.validateBytes("docx","not a zip".toByteArray())}
        assertFailsWith<ZZException>{AssetService.validateBytes("png",byteArrayOf(-119,80,78,71,13,10,26,10))}
        val image=java.awt.image.BufferedImage(1,1,java.awt.image.BufferedImage.TYPE_INT_RGB);val bytes=java.io.ByteArrayOutputStream();javax.imageio.ImageIO.write(image,"png",bytes)
        assertEquals("image/png",AssetService.validateBytes("png",bytes.toByteArray()))
        for(name in listOf("../cv.pdf","cv\n.pdf","C:\\cv.pdf","cv\u0000.pdf"))assertFailsWith<ZZException>{RecruitmentRules.filename(name)}
    }
    @Test fun `AI reports need bounded score and verifiable evidence not invented references`(){
        val valid=mapOf<String,Any?>("recommendation" to "recommend_review","score" to 70,"summary" to "合成测试","evidence" to listOf("resume"))
        RecruitmentRules.report(valid,setOf("resume","profile"))
        assertFailsWith<ZZException>{RecruitmentRules.report(valid+("score" to Double.NaN),setOf("resume"))}
        assertFailsWith<ZZException>{RecruitmentRules.report(valid+("score" to "not a score"),setOf("resume"))}
        assertFailsWith<ZZException>{RecruitmentRules.report(valid+("dimensions" to mapOf("age" to 90)),setOf("resume"))}
        assertFailsWith<ZZException>{RecruitmentRules.report(valid+("dimensions" to mapOf("professional" to 101)),setOf("resume"))}
        assertFailsWith<ZZException>{RecruitmentRules.report(valid+("score" to 101),setOf("resume"))}
        assertFailsWith<ZZException>{RecruitmentRules.report(valid+("evidence" to listOf("invented")),setOf("resume"))}
        assertFailsWith<ZZException>{RecruitmentRules.report(valid+("evidence" to emptyList<String>()),setOf("resume"))}
        assertFailsWith<ZZException>{RecruitmentRules.report(valid+("hire" to true),setOf("resume"))}
    }
}
