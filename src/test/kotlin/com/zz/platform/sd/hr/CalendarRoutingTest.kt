package com.zz.platform.sd.hr

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.config.MappingsLoader
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.interviewer.ScheduleDataset
import kotlin.test.*

class CalendarRoutingTest {
    @Test fun `appointment calendar actions resolve to registered schedule bean methods`() {
        val loader = MappingsLoader().also { it.load() }
        val registration = ScheduleDataset::class.java.getAnnotation(Dataset::class.java)
        for (action in listOf("calendarRetry", "calendarReconcile")) {
            val key = "hr.qw.appointmentList.$action"
            val mapping = assertNotNull(loader.getMapping(key), key)
            val dataset = mapping.datasets.single()
            assertEquals("schedule.$action", dataset.key, key)
            assertEquals("bean", dataset.type, key)
            assertEquals(action, dataset.method, key)
            assertEquals("hr", registration.applicationId)
            assertEquals("schedule", registration.modelId)
            assertContains(registration.datasetIds.toList(), action)
            assertNotNull(ScheduleDataset::class.java.getMethod(action, Context::class.java))
        }
    }
}
