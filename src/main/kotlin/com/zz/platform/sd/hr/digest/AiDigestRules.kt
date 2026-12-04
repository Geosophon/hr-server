package com.zz.platform.sd.hr.digest

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import java.security.MessageDigest
import java.time.*

object AiDigestRules {
    const val EVENT = "ai_digest_published"
    val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    val names = linkedMapOf("models" to "模型与能力进展", "agents" to "智能体与开发工具", "opensource" to "开源模型与项目", "research" to "论文与研究方法", "industry" to "产业落地与基础设施")
    private val prompts = listOf("关注推理、多模态、效率和可靠性的实质进展，保留评测条件。", "关注编程、工具调用、工作流、评测与部署的实际可用进展。", "核对新版本、代码、权重、许可证和使用条件。", "关注原始论文、研究方法、实验条件和可复现性。", "关注真实应用、算力、成本和部署变化。")
    val defaults get() = names.entries.mapIndexed { index, entry -> mapOf("code" to entry.key, "name" to entry.value, "count" to listOf(3, 2, 2, 2, 1)[index], "prompt" to prompts[index]) }
    fun config(input: Map<String, Any?>, requireRecipients: Boolean = true): Map<String, Any?> {
        val raw = input["categories"] as? List<*> ?: JobRules.fail("请设置资讯分类", 400)
        if (raw.size != names.size) JobRules.fail("请完整设置五类资讯", 400)
        val categories = raw.map { value ->
            val row = RecruitmentDb.jsonMap(value)
            JobRules.rejectUnknown(row, setOf("code", "name", "count", "prompt"))
            val code = row["code"]?.toString()
            if (code !in names) JobRules.fail("资讯分类无效", 400)
            val count = JobRules.integer(row["count"], "分类数量", 0, 20)
            val prompt = row["prompt"] as? String ?: ""
            if (prompt.length > 4000 || count > 0 && prompt.isBlank()) JobRules.fail("启用分类须填写提示词，最多4000字", 400)
            mapOf("code" to code, "name" to names[code], "count" to count, "prompt" to prompt.trim())
        }
        if (categories.map { it["code"] }.toSet() != names.keys || categories.sumOf { it["count"] as Int } !in 1..30) JobRules.fail("每期资讯总数须为1到30条", 400)
        val recipients = (input["recipientIds"] as? List<*>)?.map { JobRules.positiveId(it).toString() }?.distinct() ?: emptyList()
        if (recipients.size > 20 || requireRecipients && recipients.isEmpty()) JobRules.fail("请选择1到20位接收人", 400)
        return mapOf("categories" to categories, "recipientIds" to recipients)
    }
    fun hash(value: Any?): String = MessageDigest.getInstance("SHA-256").digest(RecruitmentDb.encode(value).toByteArray()).joinToString("") { "%02x".format(it) }
    fun localTime(date: LocalDate, hour: Int): LocalDateTime = LocalDateTime.ofInstant(date.atTime(hour, 0).atZone(zone).toInstant(), ZoneOffset.UTC)
    fun eventKey(value: Any?): String = value.toString().lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
    fun select(items: List<Map<String, Any?>>, config: Map<String, Any?>): List<Map<String, Any?>> {
        val quotas = RecruitmentDb.jsonList(RecruitmentDb.encode(config["categories"])).associate { it["code"].toString() to it["count"].toString().toInt() }
        val seen = mutableSetOf<String>()
        val titles = mutableSetOf<String>()
        val used = mutableMapOf<String, Int>()
        return items.sortedWith(compareBy<Map<String, Any?>> { it["supplemental"] == true }.thenByDescending { it["score"].toString().toInt() }).filter { item ->
            val category = item["category"].toString()
            val key = eventKey(item["eventKey"])
            val title = item["title"].toString().lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
            if ((used[category] ?: 0) >= (quotas[category] ?: 0) || key in seen || title in titles) false
            else { seen.add(key); titles.add(title); used[category] = (used[category] ?: 0) + 1; true }
        }
    }
}
