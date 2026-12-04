package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentDb

/** Ordered bindings, with compatibility for pre-pool drafts and immutable versions. */
object AgentModels {
    fun inputIds(input:Map<String,Any?>):List<Long> {
        if(!input.containsKey("modelIds"))return input["modelId"]?.toString()?.takeIf{it.isNotBlank()}?.let{listOf(JobRules.positiveId(it,"模型"))}?:emptyList()
        val raw=input["modelIds"] as? List<*>?:JobRules.fail("绑定模型须为列表",400)
        if(raw.size>16)JobRules.fail("每个智能体最多绑定16个模型",400)
        val ids=raw.map{JobRules.positiveId(it,"模型")}
        if(ids.distinct().size!=ids.size)JobRules.fail("绑定模型不能重复",400)
        return ids
    }
    fun ids(row:Map<String,Any?>):List<Long> {
        val raw=row["modelIds"]
        val list=when(raw){is List<*>->raw;null->emptyList<Any>();else->RecruitmentDb.json.readValue(raw.toString(),List::class.java)}
        return if(list.isEmpty())inputIds(mapOf("modelId" to row["modelId"]))else inputIds(mapOf("modelIds" to list))
    }
    fun snapshots(version:Map<String,Any?>):List<Map<String,Any?>> {
        val raw=version["modelSnapshots"]
        val pool=if(raw is List<*>)raw.map{RecruitmentDb.jsonMap(it)}else RecruitmentDb.jsonList(raw)
        return pool.ifEmpty{listOf(RecruitmentDb.jsonMap(version["modelSnapshot"]))}.filter{it.isNotEmpty()}
    }
    fun next(size:Int,cursor:Long,eligible:(Int)->Boolean):Int {
        if(size<1)JobRules.fail("请先绑定大模型",503)
        val start=Math.floorMod(cursor,size.toLong()).toInt()
        return (0 until size).map{(start+it)%size}.firstOrNull(eligible)?:JobRules.fail("没有可用且支持本次输入的绑定模型，请检查连接测试和模型输入能力",503)
    }
}
