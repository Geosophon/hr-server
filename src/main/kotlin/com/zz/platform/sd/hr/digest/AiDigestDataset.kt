package com.zz.platform.sd.hr.digest

import com.zz.platform.sd.core.annotation.Dataset
import com.zz.platform.sd.core.annotation.DatasetType
import com.zz.platform.sd.core.dataset.*
import com.zz.platform.sd.core.model.Context
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import com.zz.platform.sd.hr.security.HrAccess
import com.zz.platform.sd.hr.settings.SettingsAccess
import org.noear.solon.annotation.Component

@Dataset(type = DatasetType.SQL, applicationId = "hr", modelId = "aiDigest", datasetIds = ["list"])
@Component
class AiDigestListDataset : SqlDataset() {
    override fun execute(context: Context): Any? {
        SettingsAccess.actor(context)
        val input = context.getParam("aiDigest", "list").orEmpty()
        JobRules.rejectUnknown(input, setOf("page", "pageSize", "requireConfig", "keyword", "state", "dispatchState", "businessDate"))
        for (key in listOf("keyword", "state", "dispatchState")) if (input[key].toString().length > 120) JobRules.fail("筛选内容过长", 400)
        input["businessDate"]?.toString()?.takeIf { it.isNotBlank() }?.let { try { java.time.LocalDate.parse(it) } catch (_: Exception) { JobRules.fail("日期格式无效", 400) } }
        context.param["aiDigest.list"] = input + mapOf("page" to JobRules.integer(input["page"] ?: 1, "页码", 1, 10000), "pageSize" to JobRules.integer(input["pageSize"] ?: 20, "每页条数", 1, 100))
        return super.execute(context)
    }
    override fun getConditions() = ConditionConfig(items = super.getConditions()?.items.orEmpty() + listOf(ConditionItem(var_ = "t1.tenant_id", values = listOf(RecruitmentDb.scope[0])), ConditionItem(var_ = "t1.application_id", values = listOf("hr"))))
}

@Dataset(type = DatasetType.BEAN, applicationId = "hr", modelId = "aiDigest", datasetIds = ["settings", "recipients", "saveSettings", "collect", "progress", "sendNow", "detail", "receivedDetail"])
@Component
class AiDigestDataset(private val service: AiDigestService) : BeanDataset() {
    private fun input(c: Context, key: String) = c.getParam("aiDigest", key).orEmpty()
    fun settings(c: Context): Any { SettingsAccess.actor(c); JobRules.rejectUnknown(input(c, "settings"), emptySet()); return mapOf("data" to service.settings()) }
    fun recipients(c: Context): Any { SettingsAccess.actor(c); return mapOf("data" to service.recipients(input(c, "recipients"))) }
    fun saveSettings(c: Context): Any = mapOf("data" to service.save(input(c, "saveSettings"), SettingsAccess.actor(c)))
    fun collect(c: Context): Any = mapOf("data" to service.collect(input(c, "collect"), SettingsAccess.actor(c)))
    fun progress(c: Context): Any { val actor = SettingsAccess.actor(c); val p = input(c, "progress"); JobRules.rejectUnknown(p, setOf("id")); return mapOf("data" to service.progress(JobRules.positiveId(p["id"]), actor)) }
    fun sendNow(c: Context): Any = mapOf("data" to service.send(input(c, "sendNow"), SettingsAccess.actor(c)))
    fun detail(c: Context): Any { val actor = SettingsAccess.actor(c); val p = input(c, "detail"); JobRules.rejectUnknown(p, setOf("id")); return mapOf("data" to service.detail(JobRules.positiveId(p["id"]), actor)) }
    fun receivedDetail(c: Context): Any { val actor = HrAccess.actor(c); if(c.zzUrl.menuId != "aiDigestView") JobRules.fail("快递接收入口无效", 403); val p = input(c, "receivedDetail"); JobRules.rejectUnknown(p, setOf("id")); return mapOf("data" to service.detail(JobRules.positiveId(p["id"]), actor)) }
}
