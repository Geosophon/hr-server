package com.zz.platform.sd.hr

import com.fasterxml.jackson.databind.ObjectMapper
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.core.processor.ConditionProcessor
import com.zz.platform.sd.hr.recruitment.ApplicationScoreFilter
import org.anyline.data.param.ConfigBuilder
import org.anyline.entity.Compare
import java.math.BigDecimal
import kotlin.test.*

class ApplicationScoreFilterTest {
    @Test fun `query builder preserves both numeric bounds on the same score expression`() {
        val mapper=ObjectMapper()
        val config=mapper.readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
        val conditions=config["conditions"]["items"].filter{it["key"].asText() in setOf("scoreMin","scoreMax")}
        val processor=ConditionProcessor(mapper.writeValueAsString(mapOf("conditions" to mapOf("items" to conditions))))
        ApplicationScoreFilter.bounds(80.5,90).forEach{(key,value)->processor.setValue(key,value)}
        val built=ConfigBuilder.build(processor.encode()).configChain.configs
        assertEquals(listOf(Compare.GREAT_EQUAL,Compare.LESS_EQUAL),built.map{it.compare})
        assertEquals(listOf("80.5","90"),built.map{it.values.single().toString()})
    }

    @Test fun `both range conditions use the displayed score and shared numeric form fields`() {
        val config=ObjectMapper().readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
        val score=config["joins"]["cols"].single{it.asText().endsWith(" as screen_score")}.asText().removeSuffix(" as screen_score")
        val fields=config["condition-form"].flatMap{it["formItems"].toList()}
        for ((key,compare) in listOf("scoreMin" to Compare.GREAT_EQUAL.code,"scoreMax" to Compare.LESS_EQUAL.code)) {
            val condition=config["conditions"]["items"].single{it["key"].asText()==key}
            assertEquals(score,condition["var"].asText())
            assertEquals(compare,condition["compare"].asInt())
            val field=fields.single{it["model"].asText()==key}
            assertEquals("ZZNumber",field["type"].asText())
            assertEquals(0,field["attrs"]["min"].asInt())
            assertEquals(100,field["attrs"]["max"].asInt())
            assertEquals(1,field["attrs"]["precision"].asInt())
        }
    }

    @Test fun `empty bounds stay absent and zero is a valid bound`() {
        assertEquals(emptyMap(), ApplicationScoreFilter.bounds(null, " "))
        assertEquals(BigDecimal.ZERO, ApplicationScoreFilter.bounds(0, null)["scoreMin"])
        assertEquals(BigDecimal(100), ApplicationScoreFilter.bounds(null, 100)["scoreMax"])
        assertEquals(BigDecimal("80.5"), ApplicationScoreFilter.bounds(" 80.5 ", "80.5")["scoreMin"])
    }

    @Test fun `invalid numbers ranges and reversed bounds are rejected`() {
        for (value in listOf(-1, 100.1, 80.55, "NaN", "Infinity", "80 or 1=1", true, emptyList<Any>(), Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals(400, assertFailsWith<ZZException> { ApplicationScoreFilter.bounds(value, null) }.code)
            assertEquals(400, assertFailsWith<ZZException> { ApplicationScoreFilter.bounds(null, value) }.code)
        }
        assertEquals(400, assertFailsWith<ZZException> { ApplicationScoreFilter.bounds(90, 80) }.code)
    }
}
