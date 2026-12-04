package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.*
import kotlin.test.*

class InterviewNotificationRulesTest {
    private val entry="https://hr.example/hr/hr-qw/#/login/wecom"
    @Test fun `all employee notifications show normal cards with the correct action destination`() {
        val events=InterviewNotifications.events+setOf("proposal_staff","invitation","confirmed","meeting_ready","reminder_1440","reminder_60","reminder_10","future_event")+
            com.zz.platform.sd.hr.offer.OfferApprovalNotificationRules.events
        for(event in events) {
            val task=mapOf("id" to "123","eventType" to event,"applicationRecordId" to "9007199254740993","offerId" to "456",
                "payload" to RecruitmentDb.encode(mapOf("title" to "面试安排有更新","text" to "面试时间已确认，请查看正式安排，无需重复确认。")))
            val body=WecomMessageRules.body(task,entry,"synthetic-member",1000049)
            assertEquals("textcard",body["msgtype"],event)
            assertEquals(0,body["safe"],event)
            assertFalse(body.containsKey("text"),event)
            assertEquals(1,body["enable_duplicate_check"])
            val card=body["textcard"] as Map<*,*>
            assertEquals("查看详情",card["btntxt"],event)
            assertFalse(card["description"].toString().contains("通知编号"),event)
            val expected=if(event in com.zz.platform.sd.hr.offer.OfferApprovalNotificationRules.events)
                "https://hr.example/hr/hr-qw/#/recruitment/offers?offerId=456" else EmployeeNotificationLinks.link(task,entry)
            assertEquals(expected,card["url"],event)
            if(event=="confirmed")assertTrue(card["description"].toString().contains("无需重复确认"))
        }
    }
    @Test fun `meeting card preserves approved content and escapes dynamic fields`() {
        val link=EmployeeNotificationLinks.taskList(entry)
        val message="面试会议已准备\n职位：<研发>&\"\n应聘者：合成应聘者\n进入会议：\nhttps://meeting.tencent.com/dw/synthetic\n查看面试任务：\n$link"
        val card=WecomMessageRules.card(mapOf("id" to "123","eventType" to "meeting_ready","payload" to
            mapOf("title" to "面试会议已准备","meetingTaskId" to "456","message" to message)),entry)
        val description=card["description"].toString()
        assertTrue(description.contains("职位：&lt;研发&gt;&amp;&quot;<br>应聘者：合成应聘者"))
        assertTrue(description.contains("https://meeting.tencent.com/dw/synthetic"))
        assertFalse(description.contains("查看面试任务"))
        assertEquals(link,card["url"])
    }
    @Test fun `long card content stays within UTF8 limits without breaking HTML or emoji`() {
        val card=WecomMessageRules.card(mapOf("id" to "123","eventType" to "confirmed","payload" to
            mapOf("title" to "通知😀".repeat(100),"text" to "中😀<&\n".repeat(500))),entry)
        assertTrue(card["title"].toString().toByteArray(Charsets.UTF_8).size<=128)
        val description=card["description"].toString()
        assertTrue(description.toByteArray(Charsets.UTF_8).size<=1024)
        assertTrue(description.endsWith("…</div>"))
        assertFalse(description.contains('\uFFFD'))
        val rendered=org.jsoup.Jsoup.parseBodyFragment(description)
        assertEquals(1,rendered.select("div.normal").size)
        assertTrue(rendered.select("div.gray").isEmpty())
        assertTrue(rendered.select("div.normal").text().startsWith("中😀<&"))
    }
    @Test fun `wecom receipts preserve numeric rejection evidence without leaking raw provider data`() {
        val rejected=WecomMessageRules.result(mapOf("errcode" to 60020,"errmsg" to "sensitive provider text access_token=secret"))
        assertEquals("failed",rejected.state)
        assertEquals("WECOM_REJECTED",rejected.code)
        assertTrue(rejected.message.orEmpty().contains("60020"))
        assertFalse(rejected.message.orEmpty().contains("secret"))
        val invalid=WecomMessageRules.result(mapOf("errcode" to 0,"invaliduser" to "private-employee"))
        assertEquals("failed",invalid.state)
        assertTrue(invalid.message.orEmpty().contains("接收成员无效"))
        assertFalse(invalid.message.orEmpty().contains("private-employee"))
        assertEquals("unknown",WecomMessageRules.result(emptyMap()).state)
        val accepted=WecomMessageRules.result(mapOf("errcode" to 0,"msgid" to "receipt-123"))
        assertEquals("accepted",accepted.state)
        assertEquals("receipt-123",accepted.providerMessageId)
    }
    @Test fun `employee messages include the event instruction and authenticated workbench entry`() {
        val (title,text)=InterviewNotifications.content(InterviewNotifications.EVALUATED)
        val message=WecomMessageRules.message(mapOf("id" to "123","payload" to RecruitmentDb.encode(mapOf("title" to title,"text" to text))),"https://hr.example/#/login/wecom")
        assertTrue(message.contains("面试评价已提交"))
        assertTrue(message.contains("跟进招聘流程"))
        assertTrue(message.contains("通知编号：123"))
        assertTrue(message.endsWith("https://hr.example/#/login/wecom"))
    }
}
