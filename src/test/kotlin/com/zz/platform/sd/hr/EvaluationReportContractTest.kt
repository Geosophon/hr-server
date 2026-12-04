package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.AgentContracts
import com.zz.platform.sd.hr.ai.EvaluationReportContract
import com.zz.platform.sd.hr.recruitment.EvaluationReportState
import com.zz.platform.sd.hr.recruitment.EvaluationTemplate
import kotlin.test.*

class EvaluationReportContractTest {
    private fun details():Map<String,Any?> = EvaluationTemplate.factors.keys.associateWith{"合成问答依据"}+mapOf("version" to 1,"jobResponsibilities" to "维护内部接口","suggestedLevel" to "","suggestedSalaryAmount" to null,"suggestedSalaryPeriod" to "")
    private fun evaluation():Map<String,Any?> = mapOf("recommendation" to "next_round","score" to 7.5,"content" to "能说明执行计划原理，实践经验待下一轮核实。","evaluationDetails" to details())
    private fun validate(value:Map<String,Any?>)=EvaluationReportContract.validate(mapOf("evaluation" to value))["evaluation"] as Map<*,*>
    @Test fun `report preserves the human form and ten point score including optional conclusions`() {
        for(recommendation in EvaluationTemplate.recommendations+"")assertEquals(recommendation,validate(evaluation()+("recommendation" to recommendation))["recommendation"])
        assertEquals("7.5",validate(evaluation())["score"].toString())
        assertNull(validate(evaluation()+("score" to null))["score"])
        val draft=validate(evaluation()+mapOf("recommendation" to "","evaluationDetails" to details()+("jobResponsibilities" to "")))
        assertEquals("",(draft["evaluationDetails"] as Map<*,*>)["jobResponsibilities"])
        assertEquals("报告生成",AgentContracts.names["report"])
        AgentContracts.validate("report",mapOf("evaluation" to evaluation()),AgentContracts.sample("report"))
    }
    @Test fun `report rejects wrong scale malformed enums fields and forged metadata`() {
        for(score in listOf<Any>(75,10.01,-1,"7.5",true))assertFailsWith<ZZException>{validate(evaluation()+("score" to score))}
        for(recommendation in listOf("pass","recommend_pass","hold"))assertFailsWith<ZZException>{validate(evaluation()+("recommendation" to recommendation))}
        for(value in listOf(evaluation()-"score",evaluation()+("extra" to true),evaluation()+("content" to ""),evaluation()+("evaluationDetails" to "bad")))assertFailsWith<ZZException>{validate(value)}
        for(detail in listOf(details()-"communication",details()+("evaluatorName" to "伪造评价人"),details()+("version" to 2),details()+("suggestedLevel" to "T7"),details()+("suggestedSalaryAmount" to 20000),details()+mapOf("suggestedSalaryAmount" to "20000","suggestedSalaryPeriod" to "monthly")))assertFailsWith<ZZException>{validate(evaluation()+("evaluationDetails" to detail))}
        assertFailsWith<ZZException>{EvaluationReportContract.validate(mapOf("report" to evaluation()))}
    }
    @Test fun `report input uses full resume and questions but excludes workflow metadata`() {
        val resume=mapOf("projects" to listOf(mapOf("name" to "合成项目")),"skills" to listOf("SQL"))
        val source=AgentContracts.sample("report")+mapOf("resumeData" to resume,"_context" to mapOf("applicationRevision" to 3),"assetId" to 999)
        val prepared=AgentContracts.prepareInput("report",source)
        assertEquals(setOf("job","resume","questions","transcript","interviewerNotes"),prepared.keys)
        assertEquals(resume,prepared["resume"])
        assertEquals(source["questions"],prepared["questions"])
        assertEquals(prepared,AgentContracts.prepareInput("report",prepared))
        assertTrue(AgentContracts.instructions("report","自定义写作风格").contains("score为0到10"))
        assertFalse(AgentContracts.prompt("report").contains("列出missing"))
    }
    @Test fun `late results are stale after assignment application or draft changes`() {
        val app=mapOf("state" to "interview_scheduled","revision" to 3,"archived" to false)
        val appointment=mapOf("mode" to "human","state" to "confirmed","revision" to 2)
        val call=mapOf("sourceRevision" to 2,"input" to mapOf("_context" to mapOf("applicationRevision" to 3,"evaluationId" to null,"evaluationRevision" to null)))
        assertTrue(EvaluationReportState.matches(call,appointment,app,null))
        for(change in listOf(mapOf("revision" to 4),mapOf("state" to "closed"),mapOf("state" to "offer_accepted"),mapOf("archived" to true)))assertFalse(EvaluationReportState.matches(call,appointment,app+change,null))
        for(change in listOf(mapOf("revision" to 3),mapOf("state" to "cancelled"),mapOf("mode" to "digital")))assertFalse(EvaluationReportState.matches(call,appointment+change,app,null))
        assertFalse(EvaluationReportState.matches(call,appointment,app,mapOf("id" to 1,"state" to "draft","revision" to 1)))
        val withDraft=call+("input" to mapOf("_context" to mapOf("applicationRevision" to "3","evaluationId" to "1","evaluationRevision" to "1")))
        val draft=mapOf("id" to 1,"state" to "draft","revision" to 1)
        assertTrue(EvaluationReportState.matches(withDraft,appointment,app,draft))
        assertFalse(EvaluationReportState.matches(withDraft,appointment,app,draft+("revision" to 2)))
        assertFalse(EvaluationReportState.matches(withDraft,appointment,app,draft+("state" to "submitted")))
    }
}
