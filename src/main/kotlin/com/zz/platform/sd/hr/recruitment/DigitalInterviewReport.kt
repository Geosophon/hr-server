package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.ai.EvaluationReportContract

/** Shared evaluation output, with trusted identity and legacy percent storage at the publication boundary. */
object DigitalInterviewReport {
    fun complete(records:List<Map<String,Any?>>,expected:Int)=expected in 1..10000&&records.size==expected&&records.map{it["sequenceNo"].toString().toIntOrNull()}==(1..expected).toList()&&records.all{it["isFinal"]==true&&it["source"]=="verified_provider"}&&records.any{it["speaker"]=="candidate"}&&records.any{it["speaker"]=="digital"}
    fun payload(app:Map<String,Any?>,interview:Map<String,Any?>,records:List<Map<String,Any?>>,binding:Map<String,Any?>,job:Map<String,Any?> = RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(app["snapshot"])["job"])):Map<String,Any?> =
        RecruitmentDb.jsonMap(app["snapshot"])+mapOf("job" to job,"resultContract" to "evaluation-v1","roundNo" to interview["roundNo"],"interviewRevision" to interview["revision"],"questions" to (interview["questions"] as? List<*>?:RecruitmentDb.jsonList(interview["questions"])),"rubric" to RecruitmentDb.jsonMap(interview["rubric"]),"transcript" to records.map{it.filterKeys{key->key!="isFinal"}},"interviewerNotes" to "","agentBinding" to binding,"recordSource" to if(interview["testOnly"]==true)"synthetic_provider" else "verified_provider")

    fun result(output:Map<String,Any?>,input:Map<String,Any?>,appointment:Map<String,Any?>):Map<String,Any?> {
        val evaluation=RecruitmentDb.jsonMap(EvaluationReportContract.validate(output)["evaluation"])
        val resume=RecruitmentDb.jsonMap(input["resumeData"]?:input["resume"])
        val base=RecruitmentDb.jsonMap(resume["baseInfo"])
        val profile=RecruitmentDb.jsonMap(input["profile"])
        fun text(vararg values:Any?)=values.firstOrNull{it is String&&it.isNotBlank()||it is Number}?.toString().orEmpty()
        val details=RecruitmentDb.jsonMap(evaluation["evaluationDetails"])+mapOf("candidateName" to text(profile["name"],base["name"]),"gender" to text(profile["gender"],base["gender"],base["sex"]),"age" to text(base["age"]),"jobTitle" to text(RecruitmentDb.jsonMap(input["job"])["title"]),"workYears" to text(base["workYears"],base["experienceYears"],base["yearsOfExperience"]),"evaluatorName" to "报告生成智能体","evaluatorTitle" to "","interviewTime" to appointment["startAt"])
        val recommendation=evaluation["recommendation"].toString()
        return mapOf("evaluation" to (evaluation+("evaluationDetails" to details)),"summary" to evaluation["content"],"score" to evaluation["score"]?.let{RecruitmentRules.humanScore(it).multiply(java.math.BigDecimal.TEN)},"conclusion" to recommendation.takeIf{it in EvaluationTemplate.recommendations}?.let{EvaluationTemplate.conclusion(it)})
    }
    fun publishable(result:Map<String,Any?>)=result["score"]!=null&&result["conclusion"] in EvaluationTemplate.recommendations.map{EvaluationTemplate.conclusion(it)}
}
