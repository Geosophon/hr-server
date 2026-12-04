package com.zz.platform.sd.hr

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.security.HrAccess
import kotlin.test.*

class FrameworkButtonAccessTest {
    @Test fun `authorized employee services do not need another role or job grant`() {
        val employee=RecruitmentDb.Actor(42,"自定义角色员工","employee")
        HrAccess.requireEmployee(employee)
        assertNull(HrAccess.jobIds(employee))
        assertTrue(HrAccess.conditions("job_id",employee).isEmpty())
        assertEquals(403,assertFailsWith<ZZException>{HrAccess.requireEmployee(employee.copy(type="candidate"))}.code)
        assertEquals(403,assertFailsWith<ZZException>{HrAccess.requireEmployee(employee.copy(id=0))}.code)
    }

    @Test fun `task detail maps all of its datasets under the same framework button`() {
        val yaml=ObjectMapper(YAMLFactory()).enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
        val mappings=requireNotNull(javaClass.getResourceAsStream("/mappings/hr/hr-qw.yml")).use{yaml.readTree(it)}
        val datasets=mappings["interviewTaskList.detail"]["datasets"].flatMap{it.fieldNames().asSequence().toList()}
        assertTrue("schedule.staffDetail" in datasets)
        assertTrue("schedule.generateEvaluation" in datasets)
        assertFalse("schedule.confirmSlots" in datasets)
    }
}
