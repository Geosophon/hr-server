package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.BeanDataset
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.settings.SettingsAccess
import org.noear.solon.annotation.Component

@Dataset(type = DatasetType.BEAN, applicationId = "hr", modelId = "agent", datasetIds = [
    "evolutionDetail", "evolutionSave", "evolutionRuns", "evolutionRunDetail", "evolutionTrigger", "evolutionRestore"
])
@Component
class ScreeningEvolutionDataset(private val service: ScreeningEvolutionService) : BeanDataset() {
    private fun input(context: Context, action: String) = context.getParam("agent", action).orEmpty()
    fun evolutionDetail(context: Context): Any {
        SettingsAccess.actor(context)
        val data = input(context, "evolutionDetail")
        JobRules.rejectUnknown(data, setOf("id"))
        return mapOf("data" to service.detail(JobRules.positiveId(data["id"])))
    }
    fun evolutionSave(context: Context): Any = mapOf("data" to service.save(input(context, "evolutionSave"), SettingsAccess.actor(context)))
    fun evolutionTrigger(context: Context): Any = mapOf("data" to service.trigger(input(context, "evolutionTrigger"), SettingsAccess.actor(context)))
    fun evolutionRestore(context: Context): Any = mapOf("data" to service.trigger(input(context, "evolutionRestore"), SettingsAccess.actor(context), true))
    fun evolutionRuns(context: Context): Any {
        SettingsAccess.actor(context)
        val data = input(context, "evolutionRuns")
        JobRules.rejectUnknown(data, setOf("id", "page"))
        return mapOf("data" to service.list(JobRules.positiveId(data["id"]), JobRules.integer(data["page"] ?: 1, "页码", 1, 100000)))
    }
    fun evolutionRunDetail(context: Context): Any {
        SettingsAccess.actor(context)
        val data = input(context, "evolutionRunDetail")
        JobRules.rejectUnknown(data, setOf("id", "runId", "page"))
        return mapOf("data" to service.runDetail(JobRules.positiveId(data["id"]), JobRules.positiveId(data["runId"]), JobRules.integer(data["page"] ?: 1, "页码", 1, 100000)))
    }
}
