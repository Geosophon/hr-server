package com.zz.platform.sd.hr

import com.fasterxml.jackson.databind.ObjectMapper
import com.zz.platform.sd.core.processor.ConditionProcessor
import org.anyline.data.param.ConfigBuilder
import org.anyline.entity.Compare
import kotlin.test.*

class ApplicationKeywordFilterTest {
    private val mapper = ObjectMapper()
    private val config = mapper.readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))

    @Test fun `keyword searches all six displayed fields and remains parameter bound`() {
        val condition = config["conditions"]["items"].single { it["key"].asText() == "keyword" }
        val columns = config["joins"]["cols"].map { it.asText() }
        for (field in listOf("title", "candidate_name", "education", "school", "major", "location")) {
            val expression = columns.single { it.endsWith(" as $field") }.removeSuffix(" as $field")
            assertTrue(condition["var"].asText().contains(expression), "Missing displayed field: $field")
        }
        val processor = ConditionProcessor(mapper.writeValueAsString(mapOf("conditions" to mapOf("items" to listOf(condition)))))
        val keyword = "合成' or 1=1 --"
        processor.setValue("keyword", keyword)
        val built = ConfigBuilder.build(processor.encode()).configChain.configs.single()
        assertEquals(Compare.LIKE, built.compare)
        assertEquals(listOf(keyword), built.values)
    }

    @Test fun `shared keyword input explains the searchable fields`() {
        val field = config["condition-form"].flatMap { it["formItems"].toList() }.single { it["model"].asText() == "keyword" }
        val hint = field["attrs"]["placeholder"].asText()
        for (label in listOf("投递职位", "姓名", "学历", "学校", "专业", "意向地点")) assertTrue(label in hint)
    }
}
