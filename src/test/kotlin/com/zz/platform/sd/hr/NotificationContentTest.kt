package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.offer.OfferApprovalNotificationRules
import kotlin.test.*

class NotificationContentTest {
    private val appointment=mapOf("startAt" to "2026-11-01T02:00:00Z","endAt" to "2026-11-01T02:30:00Z","meetingMode" to "offline","meetingAddress" to "合成园区\nA座会议室")
    private val entry="https://hr.example/hr/hr-qw/#/login/wecom"

    @Test fun `description and populated fields occupy separate lines in the specified order`() {
        val details=NotificationContent.details("合成候选人",listOf("合成面试官"),appointment)
        assertEquals(listOf("安排已确认， 请按时参加。","人员：合成候选人、合成面试官","时间：2026-11-01 10:00 - 2026-11-01 10:30","方式：线下","地点：合成园区 A座会议室"),
            NotificationContent.text("安排已确认，\n请按时参加。",details).lines())
    }

    @Test fun `each missing field is omitted independently without guessing a mode or time`() {
        assertEquals("进度已更新",NotificationContent.text("进度已更新",NotificationContent.details(null)))
        assertEquals("进度已更新\n人员：合成候选人",NotificationContent.text("进度已更新",NotificationContent.details("合成候选人")))
        assertEquals("进度已更新\n方式：线下",NotificationContent.text("进度已更新",NotificationContent.details(null,appointment=mapOf("meetingMode" to "offline"))))
        assertEquals("进度已更新\n时间：2026-11-01 10:00",NotificationContent.text("进度已更新",NotificationContent.details(null,appointment=appointment.filterKeys{it=="startAt"})))
        assertEquals("进度已更新",NotificationContent.text("进度已更新",mapOf("people" to "  ","time" to null,"mode" to "","place" to "null")))
    }

    @Test fun `submitted evaluation conclusion appears immediately above people in text and cards`() {
        for((recommendation,label) in mapOf("hire" to "通过","pass" to "通过","reject" to "拒绝","reserve" to "储备","next_round" to "下一轮面试")) {
            val details=NotificationContent.details("合成候选人",listOf("合成面试官"),appointment,recommendation=recommendation)
            val (title,description)=InterviewNotifications.content(InterviewNotifications.EVALUATED)
            val payload=mapOf("title" to title,"noticeDescription" to description,"noticeDetails" to details)
            val task=mapOf("id" to "123","eventType" to InterviewNotifications.EVALUATED,"applicationRecordId" to "456","payload" to payload)
            assertEquals("结论：$label",NotificationContent.text(payload).lines()[1])
            assertEquals("人员：合成候选人、合成面试官",NotificationContent.text(payload).lines()[2])
            val card=WecomMessageRules.card(task,entry)
            assertTrue(card["description"].toString().contains("结论：$label<br>人员："))
            assertEquals(EmployeeNotificationLinks.link(task,entry),card["url"])
        }
        for(recommendation in listOf(null,"","hold","review")) {
            assertFalse(NotificationContent.text("评价已提交",NotificationContent.details("合成候选人",recommendation=recommendation)).contains("结论："))
        }
    }

    @Test fun `alternative times remain on one line and online entries occupy the place line`() {
        val options=listOf(appointment,appointment+mapOf("startAt" to "2026-11-02T02:00:00Z","endAt" to "2026-11-02T02:30:00Z"))
        val text=NotificationContent.text("请选择时间。",NotificationContent.details("候选人",options=options,meetingUrl="https://meeting.example/synthetic"))
        assertEquals(5,text.lines().size)
        assertTrue(text.lines()[2].contains("10:30；2026-11-02"))
        assertTrue(text.endsWith("方式：线上\n地点：https://meeting.example/synthetic"))
        for(mode in listOf("manual","auto"))assertEquals("线上",NotificationContent.details(null,appointment=mapOf("meetingMode" to mode))["mode"])
    }

    @Test fun `all populated fields survive long escaped card content and retain the business detail link`() {
        val details=NotificationContent.details("候选人<&😀".repeat(100),appointment=appointment+("meetingAddress" to "<园区>&😀".repeat(200)),recommendation="reserve")
        val payload=mapOf("title" to "安排通知","noticeDescription" to "通知😀<&".repeat(400),"noticeDetails" to details)
        val task=mapOf("id" to "123","eventType" to "confirmed","appointmentId" to "456","payload" to payload)
        val card=WecomMessageRules.card(task,entry)
        val description=card["description"].toString()
        assertTrue(description.toByteArray(Charsets.UTF_8).size<=1024)
        val html=org.jsoup.Jsoup.parseBodyFragment(description)
        assertEquals(5,html.select("br").size)
        for(label in listOf("结论：储备","人员：","时间：","方式：线下","地点："))assertTrue(html.text().contains(label))
        assertTrue(html.select("script").isEmpty())
        assertFalse(description.contains('\uFFFD'))
        assertEquals("查看详情",card["btntxt"])
        assertEquals(EmployeeNotificationLinks.link(task,entry),card["url"])
    }

    @Test fun `approval and interview cards share the optional detail layout`() {
        val details=NotificationContent.details("合成候选人")
        val task=mapOf("id" to "123","offerId" to "456","eventType" to OfferApprovalNotificationRules.PENDING,"payload" to mapOf("noticeDetails" to details))
        val description=OfferApprovalNotificationRules.card(task,entry)["description"].toString()
        assertTrue(description.contains("<br>人员：合成候选人"))
        assertFalse(description.contains("时间："))
        assertFalse(description.contains("通知编号"))
    }
}
