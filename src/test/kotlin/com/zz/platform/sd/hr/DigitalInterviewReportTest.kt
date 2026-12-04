package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.ai.AgentContracts
import com.zz.platform.sd.hr.recruitment.*
import kotlin.test.*

class DigitalInterviewReportTest {
    private fun output(recommendation:String="next_round",score:Double?=7.5)=mapOf("evaluation" to mapOf("recommendation" to recommendation,"score" to score,"content" to "合成面试依据，需继续核实实践经验。","evaluationDetails" to (EvaluationTemplate.factors.keys.associateWith{"合成问答依据"}+mapOf("version" to 1,"jobResponsibilities" to "","suggestedLevel" to "","suggestedSalaryAmount" to null,"suggestedSalaryPeriod" to ""))))
    private fun records()=listOf(mapOf("id" to 1,"sequenceNo" to 1,"speaker" to "digital","content" to "如何排查慢查询？","isFinal" to true,"source" to "verified_provider"),mapOf("id" to 2,"sequenceNo" to 2,"speaker" to "candidate","content" to "先看执行计划。","isFinal" to true,"source" to "verified_provider"))
    @Test fun `digital input preserves resume questions and verified dialogue and only report binding`() {
        val resume=mapOf("baseInfo" to mapOf("name" to "合成姓名"),"projects" to listOf("合成项目"))
        val questions=listOf(mapOf("id" to "q1","text" to "如何排查慢查询？"))
        val payload=DigitalInterviewReport.payload(mapOf("snapshot" to mapOf("resumeData" to resume,"job" to mapOf("title" to "合成岗位"))),mapOf("roundNo" to 1,"revision" to 3,"questions" to questions),records(),mapOf("versions" to mapOf("report" to 9)))
        val clean=AgentContracts.prepareInput("report",payload)
        assertEquals(resume,clean["resume"]);assertEquals(questions,clean["questions"])
        assertEquals(2,(clean["transcript"] as List<*>).size);assertEquals("",clean["interviewerNotes"])
        assertEquals("evaluation-v1",payload["resultContract"])
        assertTrue(DigitalInterviewReport.complete(records(),2))
        for(bad in listOf(records().drop(1),records().map{it+("isFinal" to false)},records().map{it+("source" to "client_text")},records().map{it+("speaker" to "candidate")}))assertFalse(DigitalInterviewReport.complete(bad,2))
    }
    @Test fun `digital report keeps ten point form while scaling formal storage exactly once`() {
        for(recommendation in EvaluationTemplate.recommendations){
            val result=DigitalInterviewReport.result(output(recommendation),mapOf("resumeData" to mapOf("baseInfo" to mapOf("name" to "合成姓名")),"job" to mapOf("title" to "合成岗位")),mapOf("startAt" to "2026-10-16T10:00:00Z"))
            assertEquals(75.0,result["score"].toString().toDouble());assertEquals(EvaluationTemplate.conclusion(recommendation),result["conclusion"])
            val evaluation=result["evaluation"] as Map<*,*>;assertEquals(7.5,evaluation["score"].toString().toDouble())
            val details=evaluation["evaluationDetails"] as Map<*,*>;assertEquals("合成姓名",details["candidateName"]);assertEquals("报告生成智能体",details["evaluatorName"])
            assertTrue(DigitalInterviewReport.publishable(result))
        }
        for(value in listOf(output("",7.5),output("next_round",null),output("",null)))assertFalse(DigitalInterviewReport.publishable(DigitalInterviewReport.result(value,emptyMap(),emptyMap())))
    }
}
