package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.mail.MailTitleRules
import org.junit.jupiter.api.Test
import kotlin.test.*

class MailTitleRulesTest {
    @Test fun `user supplied title patterns are recognized without a resume keyword`() {
        for(title in listOf("中级智能体工程师－甲同学－某大学","乙同学-研发工程师","丙同学｜4年，应聘 高级产品经理","应聘管培生｜丁同学｜某大学","戊同学－某大学－管培生","智能体开发-己同学-某大学"))assertEquals("resume",MailTitleRules.judge(title).decision,title)
    }
    @Test fun `missing keywords and conflicting evidence are never silently discarded`() {
        for(title in listOf("张同学资料","BOSS直聘","研发工程师培训课程","登录验证码 应聘研发工程师","个人简历优化推广",""))assertEquals("uncertain",MailTitleRules.judge(title).decision,title)
        assertEquals("non_resume",MailTitleRules.judge("本次登录验证码").decision)
        assertEquals("resume",MailTitleRules.judge("RE: Fw: 智能体开发－测试甲－合成大学").decision)
    }
    @Test fun `rules accept bounded literal phrases rather than executable patterns`() {
        assertFails{MailTitleRules.config(mapOf("jobWords" to List(101){"工程师"}))}
        assertFails{MailTitleRules.config(mapOf("script" to "do anything"))}
        val rules=MailTitleRules.config(mapOf("jobWords" to listOf("测试工程师"),"excludePhrases" to listOf("电子发票已开具")))
        assertEquals("resume",MailTitleRules.judge("测试甲-测试工程师",rules).decision)
    }
}
