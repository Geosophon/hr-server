package com.zz.platform.sd.hr

import com.fasterxml.jackson.databind.ObjectMapper
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.ApplicationSource
import com.zz.platform.sd.hr.recruitment.ApplicationSort
import kotlin.test.*

class ApplicationSourceTest {
    @Test fun `intake channels and legacy snapshots preserve origin after binding`() {
        assertEquals("offline", ApplicationSource.offline(null))
        assertEquals("offline", ApplicationSource.offline(mapOf("sourceDescription" to "邮箱采集")))
        assertEquals("email", ApplicationSource.offline(mapOf("collectionChannel" to "email")))
        assertEquals("wechat", ApplicationSource.resolve(emptyMap()))
        assertEquals("offline", ApplicationSource.resolve(mapOf("source" to "offline")))
        assertEquals("offline", ApplicationSource.resolve(mapOf("offlineResumeId" to "1")))
        assertEquals("email", ApplicationSource.resolve(mapOf("source" to "offline", "intakeMetadata" to mapOf("collectionChannel" to "email"))))
        for (source in listOf("offline", "email", "wechat")) {
            assertEquals(source, ApplicationSource.resolve(mapOf("sourceType" to source, "offlineResumeId" to "1", "claimedBy" to "2")))
        }
    }
    @Test fun `source filter accepts only a single declared channel or empty selection`() {
        for (value in listOf(null, "")) assertNull(ApplicationSource.filter(value))
        for (value in listOf("offline", "email", "wechat")) assertEquals(value, ApplicationSource.filter(value))
        for (value in listOf("unknown", "邮箱采集", "email' or true --", 1, true, listOf("email"))) {
            assertEquals(400, assertFailsWith<ZZException> { ApplicationSource.filter(value) }.code)
        }
    }
    @Test fun `list source column precedes binding code and filters the same derived value`() {
        val config = ObjectMapper().readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
        val columns = config["columns"].map { it["field"].asText() }
        assertEquals(columns.indexOf("bindingCode") - 1, columns.indexOf("sourceType"))
        assertEquals(1, columns.count { it == "sourceType" })
        assertEquals(columns.indexOf("sourceType") - 1, columns.indexOf("collectorName"))
        assertEquals("收录人",config["columns"].single { it["field"].asText()=="collectorName" }["title"].asText())
        val condition = config["conditions"]["items"].single { it["key"].asText() == "sourceType" }
        assertEquals(10, condition["compare"].asInt())
        assertTrue(config["joins"]["cols"].any { it.asText() == condition["var"].asText() + " as source_type" })
        val field = config["condition-form"].flatMap { it["formItems"].toList() }.single { it["model"].asText() == "sourceType" }
        assertTrue(field["attrs"]["clearable"].asBoolean())
        assertEquals(listOf("offline", "email", "wechat"), field["options"].map { it["value"].asText() })
        assertEquals(listOf("线下收录", "邮箱采集", "公众号投递"), field["options"].map { it["label"].asText() })
        assertEquals("source_type asc", ApplicationSort.order(listOf(mapOf("field" to "sourceType", "direction" to "asc"))).first())
        assertEquals("collector_name asc", ApplicationSort.order(listOf(mapOf("field" to "collectorName", "direction" to "asc"))).first())
    }
    @Test fun `collector search matches the displayed value and precedes the source filter`() {
        val config=ObjectMapper().readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
        val condition=config["conditions"]["items"].single { it["key"].asText()=="collectorName" }
        val projection=config["joins"]["cols"].single { it.asText().endsWith(" as collector_name") }.asText()
        assertEquals(condition["var"].asText()+" as collector_name",projection)
        assertEquals(org.anyline.entity.Compare.LIKE.code,condition["compare"].asInt())
        val fields=config["condition-form"].flatMap { it["formItems"].toList() }
        val index=fields.indexOfFirst { it["model"].asText()=="collectorName" }
        val field=fields[index]
        assertEquals("sourceType",fields[index+1]["model"].asText())
        assertEquals("ZZInput",field["type"].asText())
        assertEquals("收录人",field["attrs"]["label"].asText())
        assertTrue(field["attrs"]["clearable"].asBoolean())
        assertEquals(120,field["attrs"]["maxlength"].asInt())
        val processor=com.zz.platform.sd.core.processor.ConditionProcessor(
            ObjectMapper().writeValueAsString(mapOf("conditions" to mapOf("items" to listOf(condition))))
        )
        processor.setValue("collectorName","招聘邮箱")
        val built=org.anyline.data.param.ConfigBuilder.build(processor.encode()).configChain.configs.single()
        assertEquals(condition["var"].asText(),built.variable)
        assertEquals(org.anyline.entity.Compare.LIKE,built.compare)
        assertEquals(listOf("招聘邮箱"),built.values)
    }
}
