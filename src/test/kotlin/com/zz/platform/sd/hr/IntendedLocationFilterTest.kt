package com.zz.platform.sd.hr

import com.fasterxml.jackson.databind.ObjectMapper
import com.zz.platform.sd.core.processor.ConditionProcessor
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.RecruitmentRules
import org.anyline.data.param.ConfigBuilder
import org.anyline.entity.Compare
import kotlin.test.*

class IntendedLocationFilterTest {
    private val mapper = ObjectMapper()

    @Test fun `both lists search the displayed intended location with a bound contains condition`() {
        for (name in listOf("recruitment.applications", "interviewInterest.list")) {
            val config = mapper.readTree(javaClass.getResourceAsStream("/dataset-settings/hr/$name.json"))
            val condition = config["conditions"]["items"].single { it["key"].asText() == "location" }
            val displayed = config["joins"]["cols"].single { it.asText().endsWith(" as location") }.asText().removeSuffix(" as location")
            assertEquals(displayed, condition["var"].asText())
            assertEquals(Compare.LIKE.code, condition["compare"].asInt())
            val processor = ConditionProcessor(mapper.writeValueAsString(mapOf("conditions" to mapOf("items" to listOf(condition)))))
            val location = "北京' or 1=1 --"
            processor.setValue("location", location)
            val built = ConfigBuilder.build(processor.encode()).configChain.configs.single()
            assertEquals(Compare.LIKE, built.compare)
            assertEquals(listOf(location), built.values)
            val field = config["condition-form"].flatMap { it["formItems"].toList() }.single { it["model"].asText() == "location" }
            assertEquals("ZZInput", field["type"].asText())
            assertEquals("意向地点", field["attrs"]["label"].asText())
            assertTrue(field["attrs"]["clearable"].asBoolean())
        }
    }

    @Test fun `location input trims whitespace accepts omission and rejects malformed or oversized values`() {
        assertEquals("北京", RecruitmentRules.text(mapOf("location" to " 北京 "), "location", 120))
        for (value in listOf(null, "", "  "))
            assertEquals("", RecruitmentRules.text(mapOf("location" to value), "location", 120))
        for (value in listOf(1, true, listOf("北京"), mapOf("city" to "北京"), "地".repeat(121)))
            assertEquals(400, assertFailsWith<ZZException> { RecruitmentRules.text(mapOf("location" to value), "location", 120) }.code)
    }
}
