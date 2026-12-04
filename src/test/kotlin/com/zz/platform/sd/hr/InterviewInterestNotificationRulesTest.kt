package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.*
import kotlin.test.*

class InterviewInterestNotificationRulesTest {
    private fun event(id:Long,type:String,person:Long,actor:String="employee",decision:String?=null)=
        mapOf("id" to id.toString(),"eventType" to type,"founder" to person.toString(),"actorType" to actor,"payload" to mapOf("decision" to decision))

    @Test fun `only current screening operator and reviewer receive the wish and the same HR is deduplicated`() {
        val old=event(1,"screen_requested",100)
        val current=event(3,"screen_requested",200)
        val review=event(4,"human_screen",300,decision="pass")
        assertEquals(listOf(300L,200L),InterviewInterestNotifications.recipients(listOf(old,current,review),4))
        assertEquals(listOf(300L),InterviewInterestNotifications.recipients(listOf(old,current+("founder" to "300"),review),4))
        assertEquals(listOf(300L),InterviewInterestNotifications.recipients(listOf(old,event(3,"offline_withdrawn",200),review),4))
        assertEquals(listOf(300L,200L),InterviewInterestNotifications.recipients(listOf(old,event(3,"recommended_job_selected",200),review),4))
        assertEquals(listOf(300L),InterviewInterestNotifications.recipients(listOf(review),4))
        assertEquals(listOf(300L),InterviewInterestNotifications.recipients(listOf(event(3,"screen_requested",200,"system"),review),4))
        assertTrue(InterviewInterestNotifications.recipients(listOf(current,review+("payload" to mapOf("decision" to "reject"))),4).isEmpty())
        assertTrue(InterviewInterestNotifications.recipients(listOf(current),4).isEmpty())
    }

    @Test fun `card shows approved copy with escaped names job and the exact application detail link`() {
        val payload=InterviewInterestNotifications.payload(mapOf("profile" to mapOf("name" to "李四"),"job" to mapOf("title" to "Java 开发工程师")),"张三")
        assertEquals("收到新的面试意愿",payload["title"])
        assertEquals("面试官张三希望面试候选人李四，请跟进面试安排。\n投递职位：Java 开发工程师",payload["text"])
        val task=mapOf("eventType" to InterviewInterestNotifications.EVENT,"applicationRecordId" to "9007199254740993","payload" to payload)
        val card=WecomMessageRules.card(task,"https://example.com/hr/hr-qw/#/login/wecom")
        assertEquals("https://example.com/hr/hr-qw/#/recruitment/applications?recordId=9007199254740993",card["url"])
        assertEquals("查看详情",card["btntxt"])
        assertTrue(card["description"].toString().contains("<br>投递职位：Java 开发工程师"))
        val unsafe=InterviewInterestNotifications.payload(mapOf("profile" to mapOf("name" to "<李四>\n"),"job" to mapOf("title" to "研发<&>")),"张三\n")
        val escaped=WecomMessageRules.card(task+("payload" to unsafe),"https://example.com/#/login/wecom")["description"].toString()
        assertTrue(escaped.contains("&lt;李四&gt;"));assertTrue(escaped.contains("研发&lt;&amp;&gt;"))
        assertEquals(1,org.jsoup.Jsoup.parseBodyFragment(escaped).select("br").size)
        assertFalse(InterviewInterestNotifications.payload(emptyMap(),"")["text"].toString().contains("投递职位"))
    }
}
