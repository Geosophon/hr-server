package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.EvaluationTemplate
import kotlin.test.*

class EvaluationTemplateTest {
    @Test fun `salary stores amount and explicit monthly or yearly period without conversion`() {
        for((period,amount,label) in listOf(Triple("monthly","12000.50","12000.5元/月"),Triple("yearly","144000","144000元/年"))){
            val result=EvaluationTemplate.validate(mapOf("suggestedSalaryAmount" to amount,"suggestedSalaryPeriod" to period),false)
            assertEquals(0,amount.toBigDecimal().compareTo(result["suggestedSalaryAmount"] as java.math.BigDecimal))
            assertEquals(period,result["suggestedSalaryPeriod"])
            assertEquals(label,result["suggestedSalary"])
        }
        assertNull(EvaluationTemplate.validate(emptyMap<String,Any?>(),false)["suggestedSalaryAmount"])
        assertEquals("原历史薪资文本",EvaluationTemplate.validate(mapOf("suggestedSalary" to "原历史薪资文本"),false)["suggestedSalary"])
    }
    @Test fun `submission requires paired salary fields and all saves reject invalid amounts`() {
        assertNotNull(EvaluationTemplate.validate(mapOf("suggestedSalaryAmount" to 12000),false)["suggestedSalaryAmount"])
        assertEquals("yearly",EvaluationTemplate.validate(mapOf("suggestedSalaryPeriod" to "yearly"),false)["suggestedSalaryPeriod"])
        val required=EvaluationTemplate.factors.keys.associateWith{"合成依据"}+("jobResponsibilities" to "合成职责")
        assertFailsWith<ZZException>{EvaluationTemplate.validate(required+("suggestedSalaryAmount" to 12000),true)}
        assertFailsWith<ZZException>{EvaluationTemplate.validate(required+("suggestedSalaryPeriod" to "yearly"),true)}
        assertFailsWith<ZZException>{EvaluationTemplate.validate(mapOf("suggestedSalaryAmount" to 12000,"suggestedSalaryPeriod" to "weekly"),false)}
        for(amount in listOf<Any>(0,-1,"NaN","Infinity","1.001","1000000000",true,mapOf("amount" to 1)))assertFailsWith<ZZException>{EvaluationTemplate.validate(mapOf("suggestedSalaryAmount" to amount,"suggestedSalaryPeriod" to "monthly"),false)}
    }
    @Test fun `job levels accept exactly three sequences of six grades or an empty optional value`() {
        val levels=listOf("T","M","S").flatMap{prefix->(1..6).map{"$prefix$it"}}
        assertEquals(18,EvaluationTemplate.jobLevels.size)
        for(level in levels)assertEquals(level,EvaluationTemplate.validate(mapOf("suggestedLevel" to level),false)["suggestedLevel"])
        assertEquals("",EvaluationTemplate.validate(mapOf("suggestedLevel" to " "),false)["suggestedLevel"])
        for(level in listOf("T0","T7","M0","M7","S0","S7","t1","合成职级"))assertFailsWith<ZZException>{EvaluationTemplate.validate(mapOf("suggestedLevel" to level),false)}
    }
    @Test fun `submission requires five factors and actual duties but drafts can be incomplete`() {
        assertEquals("",EvaluationTemplate.validate(emptyMap<String,Any?>(),false)["jobMatch"])
        assertFailsWith<ZZException>{EvaluationTemplate.validate(emptyMap<String,Any?>(),true)}
        val details=EvaluationTemplate.factors.keys.associateWith{"合成评价依据"}+("jobResponsibilities" to "入职后负责合成工作")
        assertEquals(1,EvaluationTemplate.validate(details,true)["version"])
        for(key in EvaluationTemplate.factors.keys+"jobResponsibilities")assertFailsWith<ZZException>{EvaluationTemplate.validate(details+(key to "  "),true)}
    }
    @Test fun `reject malformed fields and excess lengths and discard forged evaluator metadata`() {
        assertFailsWith<ZZException>{EvaluationTemplate.validate("not an object",false)}
        assertFailsWith<ZZException>{EvaluationTemplate.validate(mapOf("unknown" to "value"),false)}
        assertFailsWith<ZZException>{EvaluationTemplate.validate(mapOf("communication" to "x".repeat(2001)),false)}
        val result=EvaluationTemplate.validate(mapOf("evaluatorName" to "伪造姓名","interviewTime" to "伪造时间","suggestedSalary" to "12000元/月"),false)
        assertFalse(result.containsKey("evaluatorName"));assertFalse(result.containsKey("interviewTime"))
        assertEquals("12000元/月",result["suggestedSalary"])
    }
    @Test fun `four recommendations preserve reservation and never issue a hiring decision`() {
        assertEquals(setOf("hire","next_round","reserve","reject"),EvaluationTemplate.recommendations)
        assertEquals("pass",EvaluationTemplate.conclusion("hire"))
        for(value in listOf("next_round","reserve","reject"))assertEquals(value,EvaluationTemplate.conclusion(value))
    }
}
