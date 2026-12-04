package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.*
import com.zz.platform.sd.hr.offer.OfferApprovalNotificationRules
import org.noear.solon.config.yaml.PropertiesYaml
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class EmployeeNotificationLinksTest {
    private val oldSso="https://www.example.invalid/sso/sso/sso-pc-test/#/login/7GQQ9U"
    @Test fun `configured HR environment overrides the old SSO callback`() {
        val base="https://www.example.invalid/hr/hr-qw/"
        val entry=EmployeeNotificationLinks.entry(base,oldSso)
        assertEquals(base+"#/login/wecom",entry)
        assertEquals(entry,EmployeeNotificationLinks.entry(base,"https://www.example.invalid/hr/hr-qw-test/#/login/wecom"))
        for(event in listOf("proposal_staff","confirmed","meeting_ready","reminder_1440","reminder_60","reminder_10"))
            assertEquals(base+"#/my-interview/tasks",EmployeeNotificationLinks.link(mapOf("eventType" to event),entry))
        assertEquals(base+"#/my-interview/tasks",EmployeeNotificationLinks.taskList(entry))
        assertFalse(EmployeeNotificationLinks.taskList(entry).contains("/sso/"))
        assertEquals(base+"#/recruitment/offers?offerId=123",OfferApprovalNotificationRules.link(entry,"123"))
    }
    @Test fun `notification configuration defaults to the deployed HR entry in every environment`() {
        val common=PropertiesYaml().also { config->Files.newInputStream(Path.of("src/main/resources/app.yml")).use(config::loadYml) }
        val base="https://www.example.invalid/hr/hr-qw/"
        for((name,config) in listOf("app.yml" to common)+EnvironmentConfigurationFixtures.configurations()) {
            assertEquals("\${HR_EMPLOYEE_BASE_URL:$base}",config.getProperty("hr.notify.employee-base-url"),name)
        }
    }
    @Test fun `organizer and HR messages open their own business pages with exact string ids`() {
        val entry=EmployeeNotificationLinks.entry("https://example.com/hr/hr-qw",oldSso)
        for(event in listOf(InterviewNotifications.STAFF_CONFIRMED,InterviewNotifications.FEEDBACK,InterviewNotifications.BOOKED))
            assertEquals("https://example.com/hr/hr-qw/#/recruitment/appointments",EmployeeNotificationLinks.link(mapOf("eventType" to event),entry))
        val task=mapOf("eventType" to InterviewNotifications.EVALUATED,"applicationRecordId" to "9007199254740993")
        assertEquals("https://example.com/hr/hr-qw/#/recruitment/applications?recordId=9007199254740993",EmployeeNotificationLinks.link(task,entry))
        assertFailsWith<ZZException>{EmployeeNotificationLinks.link(task+("applicationRecordId" to "1&redirect=evil"),entry)}
    }
    @Test fun `fallback accepts an HR callback but blocks generic SSO and unsafe public bases`() {
        for(prefix in listOf("/","/hr/hr-qw/","/hr/hr-qw-test/")) {
            val entry="https://example.com${prefix}#/login/wecom"
            assertEquals(entry,EmployeeNotificationLinks.entry("",entry))
        }
        for(callback in listOf(oldSso,"https://example.com/sso/#/login/wecom","https://example.com/hr/#/login/token"))
            assertFailsWith<ZZException>{EmployeeNotificationLinks.entry("",callback)}
        for(base in listOf("http://localhost/hr/","https://user:pass@example.com/hr/","https://example.com/hr/?token=secret","https://example.com/hr/#/login/wecom","https://example.com/sso/sso-pc-test/","/hr/hr-qw/"))
            assertFailsWith<ZZException>{EmployeeNotificationLinks.entry(base,oldSso)}
    }
}
