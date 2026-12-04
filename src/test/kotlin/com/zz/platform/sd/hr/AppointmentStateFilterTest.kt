package com.zz.platform.sd.hr

import com.fasterxml.jackson.databind.ObjectMapper
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.AppointmentStateFilter
import org.anyline.entity.Compare
import kotlin.test.*

class AppointmentStateFilterTest {
    @Test fun `default and disabled switches exclude exactly the three historical states`() {
        for (value in listOf(null, false, 0)) {
            val conditions = AppointmentStateFilter.conditions(value)
            assertEquals(listOf("cancelled", "replaced", "expired"), conditions.flatMap { it.values })
            assertTrue(conditions.all { it.var_ == "t1.state" && it.compare == Compare.NOT_IN.code })
        }
    }

    @Test fun `enabled switches remove only the extra visibility conditions`() {
        for (value in listOf(true, 1)) assertTrue(AppointmentStateFilter.conditions(value).isEmpty())
    }

    @Test fun `malformed switch values are rejected`() {
        for (value in listOf("true", "false", "1", "", 2, -1, 1.5, emptyList<Any>(), mapOf("value" to true))) {
            assertEquals(400, assertFailsWith<ZZException> { AppointmentStateFilter.conditions(value) }.code)
        }
    }

    @Test fun `both clients receive a numeric switch in the shared filter configuration`() {
        val config = ObjectMapper().readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.appointments.json"))
        val fields = config["condition-form"].flatMap { it["formItems"].toList() }
        val field = fields.single { it["model"].asText() == "showAll" }
        assertEquals("ZZSwitch", field["type"].asText())
        assertEquals("显示所有", field["attrs"]["label"].asText())
        assertEquals(1, field["attrs"]["active-value"].asInt())
        assertEquals(0, field["attrs"]["inactive-value"].asInt())
        assertTrue(fields.indexOf(field) < 4, "The switch is visible without expanding mobile filters")
        val states = fields.single { it["model"].asText() == "state" }["options"].map { it["value"].asText() }
        assertTrue(states.containsAll(listOf("cancelled", "replaced", "expired", "completed", "no_show")))
    }
}
