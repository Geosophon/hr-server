package com.zz.platform.sd.hr

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.security.PublicJobRoutes
import kotlin.test.*

class JobContractsTest {
    private fun draft() = mapOf<String,Any?>("jobCode" to "TEST_20261011", "title" to "非真实招聘测试", "departmentId" to "9007199254740993",
        "location" to "上海", "headcount" to 1,"targetType" to "campus","education" to "bachelor",
        "responsibilities" to "测试职责", "requirements" to "测试要求", "sortOrder" to 0)
    @Test fun `protected fields and malformed data are rejected before writes`() {
        for (key in listOf("status","tenantId","applicationId","founder","publishedVersionId","revision","_op")) {
            assertEquals(400,assertFailsWith<ZZException>{JobRules.validate(draft()+(key to "injected"))}.code)
        }
        for (invalid in listOf(0,-1,1.1,"1e2",10000,"多人")) assertFailsWith<ZZException>{JobRules.validate(draft()+("headcount" to invalid))}
        assertFailsWith<ZZException>{JobRules.validate(draft()+("jobCode" to "x' OR 1=1"))}
        assertFailsWith<ZZException>{JobRules.validate(draft()+("targetType" to "unknown"))}
        assertFailsWith<ZZException>{JobRules.validate(draft()+("departmentId" to "0"))}
        assertEquals("9007199254740993",JobRules.validate(draft())["departmentId"])
    }
    @Test fun `unspecified headcount is stored without inventing a quota`() {
        for (value in listOf(null,"","若干")) assertNull(JobRules.validate(draft()+("headcount" to value))["headcount"])
        assertNull(JobRules.validate(draft()-"headcount")["headcount"])
        assertEquals(10,JobRules.validate(draft()+("headcount" to 10))["headcount"])
    }
    @Test fun `duration mode and legacy snapshots have safe defaults and boundaries`() {
        assertEquals(30,JobRules.validate(draft())["interviewDurationMinutes"])
        assertEquals("digital",JobRules.validate(draft())["firstInterviewMode"])
        assertEquals("human",JobRules.validate(draft()+("firstInterviewMode" to "human"))["firstInterviewMode"])
        for(minutes in listOf(15,30,180))assertEquals(minutes,JobRules.validate(draft()+("interviewDurationMinutes" to minutes))["interviewDurationMinutes"])
        for(minutes in listOf(0,14,31,181,30.5,"1e2"))assertFailsWith<ZZException>{JobRules.validate(draft()+("interviewDurationMinutes" to minutes))}
        assertFailsWith<ZZException>{JobRules.validate(draft()+("firstInterviewMode" to "injected"))}
        assertFailsWith<ZZException>{JobRules.validate(draft()+("categoryId" to "9223372036854775808"))}
        val legacy=JobRules.snapshot(draft())
        assertEquals(30,legacy["interviewDurationMinutes"])
        assertEquals("digital",legacy["firstInterviewMode"])
        assertEquals("待分类",legacy["categoryName"])
        assertNull(legacy["categoryId"])
    }
    @Test fun `public projection never includes private and workflow fields`() {
        val source=draft()+mapOf("departmentName" to "测试部门","internalNote" to "CONFIDENTIAL", "tenantId" to "other", "founder" to 1L, "revision" to 7,"status" to "draft")
        val published=JobRules.snapshot(source)
        assertTrue(published.keys.containsAll(listOf("responsibilities","requirements","departmentName")))
        assertFalse(published.values.contains("CONFIDENTIAL"))
        assertTrue(published.keys.intersect(setOf("internalNote","tenantId","founder","revision","status","departmentId")).isEmpty())
    }
    @Test fun `revision and state gates reject stale or repeated commands`() {
        val row=mapOf("status" to "published","revision" to 4,"publishedRevision" to 4)
        assertEquals(409,assertFailsWith<ZZException>{JobRules.checkRevision(row,3)}.code)
        assertFailsWith<ZZException>{JobRules.checkPublish(row)}
        assertFailsWith<ZZException>{JobRules.checkPublish(row+("revision" to 5))};JobRules.checkClose(row)
        assertEquals(409,assertFailsWith<ZZException>{JobRules.checkEditable(row)}.code)
        for(status in listOf("draft","closed")){JobRules.checkEditable(row+("status" to status));JobRules.checkPublish(row+mapOf("status" to status,"categoryId" to "9007199254740993"))}
        for(status in listOf("draft","closed")) assertFailsWith<ZZException>{JobRules.checkClose(row+("status" to status))}
    }
    @Test fun `publishing requires a category while uncategorized drafts remain editable`() {
        assertEquals("",JobRules.validate(draft())["categoryId"])
        for(status in listOf("draft","closed")) {
            for(category in listOf(null,""," ","0",-1,"invalid","9223372036854775808"))
                assertEquals(400,assertFailsWith<ZZException>{JobRules.checkPublish(mapOf("status" to status,"categoryId" to category))}.code)
            JobRules.checkPublish(mapOf("status" to status,"categoryId" to "9007199254740993"))
        }
    }
    @Test fun `public paths mappings and settings have a closed contract`() {
        assertTrue(PublicJobRoutes.isPublic("hr/h5/jobPortal/detail"))
        for(path in listOf("hr/qw/jobPortal/detail","default/h5/jobPortal/search","hr/h5/jobList/search","hr/h5/jobPortal/save","hr/h5/jobPortal/detail/extra","hr/h5/jobportal/search")) assertFalse(PublicJobRoutes.isPublic(path),path)
        val yaml=ObjectMapper(YAMLFactory())
        val h5=yaml.readTree(javaClass.classLoader.getResource("mappings/hr/hr-h5.yml"))
        assertEquals("bean.publicList",h5["jobPortal.search"]["datasets"][0]["job.publicList"].asText())
        assertEquals("bean.publicDetail",h5["jobPortal.detail"]["datasets"][0]["job.publicDetail"].asText())
        assertEquals(setOf("portal.search","jobPortal.search","jobPortal.detail"),h5.fieldNames().asSequence().filter { it == "portal.search" || it.startsWith("jobPortal.") }.toSet())
        val settings=ObjectMapper().readTree(javaClass.classLoader.getResource("dataset-settings/hr/job.list.json"))
        val fields=settings["form"].flatMap { it["formItems"].map { f->f["model"].asText() } }.toSet()
        assertEquals(JobRules.fields.keys-setOf("locationRegions"),fields)
        assertFalse(settings.has("bypassScopeOnId"))
    }
}
