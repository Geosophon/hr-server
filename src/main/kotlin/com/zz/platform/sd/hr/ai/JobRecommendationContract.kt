package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.RecruitmentRules

/** Every submitted job must appear once; identity, titles and final ordering are controlled by the server. */
object JobRecommendationContract {
    // Stored tasks and historical reports may contain up to 30 jobs; new requests are capped by JobRecommendationRules.
    const val MAX_JOBS=30
    val prompt="""对照jobs（多个职位的已发布完整信息）和resume（已核对的完整简历），按岗位能力、相关经验、技能及求职意向逐一比较。返回{rankings:[{jobId,score,summary,strengths,gaps,missing,evidence}]}。每个输入职位恰好返回一次，jobId原样使用字符串，不增加其它职位。score为0到100的匹配参考分或null，按分数从高到低排序，null置后。summary说明匹配判断，strengths列出有简历事实支持的匹配点，gaps列出明确不符的岗位要求，missing列出尚待核实的信息；后三者为字符串数组。证据不足不能虚构分数，应返回score=null并填写missing。evidence只能使用resume和job:<该职位jobId>；给出分数时必须同时引用这两个证据ID，具体事实写在summary/strengths/gaps。分数仅作职位比较，低分如实保留，不自动通过、拒绝、转岗或创建投递。"""
    fun prepare(input:Map<String,Any?>):Map<String,Any?> {
        val jobs=input["jobs"] as? List<*>?:JobRules.fail("职位推荐缺少职位信息",400)
        if(jobs.size !in 1..MAX_JOBS)JobRules.fail("每次请选择1到${MAX_JOBS}个职位",400)
        val ids=jobs.map{raw->val job=raw as? Map<*,*>?:JobRules.fail("职位信息格式无效",400);JobRules.positiveId(job["jobId"],"推荐职位").toString()}
        if(ids.toSet().size!=ids.size)JobRules.fail("推荐职位不能重复",400)
        val resume=input["resumeData"]?:input["resume"]?:mapOf("text" to (input["resumeText"]?:""),"summary" to (input["profile"]?:emptyMap<String,Any?>()))
        return mapOf("jobs" to jobs,"resume" to resume)
    }
    fun validate(output:Map<String,Any?>,input:Map<String,Any?>):Map<String,Any?> {
        JobRules.rejectUnknown(output,setOf("rankings"))
        val jobs=(prepare(input)["jobs"] as List<*>).map{it as Map<*,*>}.associateBy{it["jobId"].toString()}
        val rows=output["rankings"] as? List<*>?:JobRules.fail("职位推荐缺少排序结果",502)
        if(rows.size!=jobs.size)JobRules.fail("职位推荐必须覆盖全部输入职位",502)
        val seen=mutableSetOf<String>()
        val rankings=rows.map{raw->
            val row=(raw as? Map<*,*>)?.entries?.associate{it.key.toString() to it.value}?:JobRules.fail("职位推荐结果格式无效",502)
            JobRules.rejectUnknown(row,setOf("jobId","jobTitle","jobVersionId","score","summary","strengths","gaps","missing","evidence"))
            val id=row["jobId"] as? String?:JobRules.fail("推荐职位编号须为字符串",502)
            val job=jobs[id]?:JobRules.fail("推荐结果包含未提交的职位",502)
            if(!seen.add(id))JobRules.fail("推荐结果包含重复职位",502)
            if(!row.containsKey("score"))JobRules.fail("推荐结果缺少匹配分",502)
            val score=row["score"]?.let{(it as? Number)?.toDouble()?.takeIf{n->n.isFinite()&&n in 0.0..100.0}?:JobRules.fail("职位匹配分须为0到100或null",502)}
            val evidence=strings(row,"evidence")
            if(evidence.any{it !in setOf("resume","job:$id")})JobRules.fail("推荐证据不属于当前简历和职位",502)
            if(score!=null&&!evidence.containsAll(listOf("resume","job:$id")))JobRules.fail("匹配评分缺少简历或职位证据",502)
            val missing=strings(row,"missing")
            if(score==null&&missing.isEmpty())JobRules.fail("证据不足时请说明待核实信息",502)
            mapOf("jobId" to id,"jobTitle" to job["title"],"jobVersionId" to job["jobVersionId"],"score" to score,"summary" to RecruitmentRules.text(row,"summary",4000,true),"strengths" to strings(row,"strengths"),"gaps" to strings(row,"gaps"),"missing" to missing,"evidence" to evidence)
        }.sortedWith(compareByDescending<Map<String,Any?>>{it["score"] as? Double?:-1.0}.thenBy{it["jobId"].toString()})
        return mapOf("rankings" to rankings)
    }
    private fun strings(row:Map<String,Any?>,key:String):List<String> {
        val values=row[key] as? List<*>?:JobRules.fail("职位推荐缺少${key}列表",502)
        if(values.size>30||values.any{it !is String||it.isBlank()||it.length>1000})JobRules.fail("职位推荐${key}列表无效",502)
        return values.map{it.toString()}
    }
}
