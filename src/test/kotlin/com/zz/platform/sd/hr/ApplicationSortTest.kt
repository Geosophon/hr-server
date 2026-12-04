package com.zz.platform.sd.hr

import com.fasterxml.jackson.databind.ObjectMapper
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.ApplicationSort
import kotlin.test.*

class ApplicationSortTest {
    @Test fun `sort priority is preserved with stable defaults`() {
        assertEquals(ApplicationSort.defaultOrder, ApplicationSort.order(null))
        assertEquals(ApplicationSort.defaultOrder, ApplicationSort.order(emptyList<Any>()))
        assertEquals(listOf("title asc", "screen_score desc", "t1.found_time asc") + ApplicationSort.defaultOrder,
            ApplicationSort.order(listOf(sort("title"), sort("screenScore", "desc"), sort("foundTime"))))
    }

    @Test fun `ordinary displayed fields have a mapping and live interest aggregates reject SQL sorting`() {
        val config = ObjectMapper().readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
        for (column in config["columns"]) {
            val field=column["field"].asText()
            if(field=="interestCount")assertEquals(400,assertFailsWith<ZZException>{ApplicationSort.order(listOf(sort(field)))}.code)
            else assertEquals(3,ApplicationSort.order(listOf(sort(field))).size)
        }
    }

    @Test fun `query builder preserves order directions and priority`() {
        val config = org.anyline.data.param.init.DefaultConfigStore()
        ApplicationSort.order(listOf(sort("title"), sort("screenScore", "desc"), sort("foundTime"))).forEach { config.order(it) }
        val orders = config.orders.gets().values.toList()
        assertEquals(listOf("title", "screen_score", "t1.found_time", "t1.update_time", "t1.id"), orders.map { it.column })
        assertEquals(listOf("ASC", "DESC", "ASC", "DESC", "DESC"), orders.map { it.type.toString() })
    }

    @Test fun `injection malformed directions duplicates and excess fields fail closed`() {
        val invalid = listOf(
            "title desc", mapOf("title" to "asc"), listOf(null), listOf("title"),
            listOf(sort("title; drop table hr_application;--")), listOf(sort("t1.id")),
            listOf(sort("title", "desc; select pg_sleep(1)--")), listOf(sort("title", "ASC")),
            listOf(sort("title", "desc nulls first")), listOf(sort("title"), sort("title", "desc")),
            listOf(mapOf("field" to "title")), listOf(sort("title") + ("sql" to "1=1")),
            listOf(mapOf("field" to listOf("title"), "direction" to "asc")),
            listOf(mapOf("field" to "title", "direction" to true)),
            List(4) { sort("title") }
        )
        for (value in invalid) assertEquals(400, assertFailsWith<ZZException> { ApplicationSort.order(value) }.code)
    }
    private fun sort(field: String, direction: String = "asc") = mapOf("field" to field, "direction" to direction)
}
