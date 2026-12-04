package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.job.JobRules

/** Versioned human interview form. Sample answers in the source document are never defaults. */
object EvaluationTemplate {
    val factors=linkedMapOf("communication" to "沟通表达能力","personality" to "性格特点","professionalSkills" to "所具备的专业知识及工作技能掌握情况","jobMatch" to "与招聘职位要求的匹配度","learningAbility" to "自主学习能力情况")
    val recommendations=setOf("hire","next_round","reserve","reject")
    val jobLevels=listOf("T","M","S").flatMap{prefix->(1..6).map{"$prefix$it"}}.toSet()
    val salaryPeriods=setOf("monthly","yearly")
    private val limits=mapOf("candidateName" to 200,"gender" to 40,"age" to 40,"jobTitle" to 200,"workYears" to 200,"jobResponsibilities" to 4000,"evaluatorTitle" to 200,"suggestedLevel" to 200,"suggestedSalary" to 200)+factors.keys.associateWith{2000}
    fun validate(value:Any?,submit:Boolean):Map<String,Any?> {
        if(value !is Map<*,*>)JobRules.fail("面试评价表结构无效",400)
        val input=RecruitmentDb.jsonMap(value)
        JobRules.rejectUnknown(input,limits.keys+setOf("version","evaluatorName","interviewTime","suggestedSalaryAmount","suggestedSalaryPeriod","ccEmployeeIds"))
        val result=limits.mapValues{(key,limit)->RecruitmentRules.text(input,key,limit,submit&&(key in factors||key=="jobResponsibilities"))}.toMutableMap<String,Any?>()
        if(result["suggestedLevel"]!=""&&result["suggestedLevel"] !in jobLevels)JobRules.fail("建议职级请选择T1–T6、M1–M6或S1–S6",400)
        val period=RecruitmentRules.text(input,"suggestedSalaryPeriod",20)
        if(period.isNotBlank()&&period !in salaryPeriods)JobRules.fail("建议薪资单位请选择月薪或年薪",400)
        val raw=input["suggestedSalaryAmount"]
        val amount=if(raw==null||raw is String&&raw.isBlank())null else {
            val text=if(raw is Number||raw is String)raw.toString()else ""
            val value=text.takeIf{it.length<=40}?.toBigDecimalOrNull()
            if(value==null||value<=java.math.BigDecimal.ZERO||value>java.math.BigDecimal("999999999.99")||value.stripTrailingZeros().scale()>2)JobRules.fail("建议薪资金额须大于0且不超过999999999.99元，最多2位小数",400)
            value.stripTrailingZeros()
        }
        if(submit&&amount!=null&&period.isBlank())JobRules.fail("请选择建议薪资的月薪或年薪单位",400)
        if(submit&&amount==null&&period.isNotBlank())JobRules.fail("请填写建议薪资金额，或清空薪资单位",400)
        result["suggestedSalaryAmount"]=amount
        result["suggestedSalaryPeriod"]=period
        if(amount!=null&&period.isNotBlank())result["suggestedSalary"]=amount.toPlainString()+"元/"+if(period=="monthly")"月" else "年"
        result["ccEmployeeIds"]=EvaluationCopies.ids(input["ccEmployeeIds"]).map{it.toString()}
        result["version"]=1
        return result
    }
    fun conclusion(recommendation:String)=if(recommendation=="hire")"pass" else recommendation
}
