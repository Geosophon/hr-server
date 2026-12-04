package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.AgentContracts
import com.zz.platform.sd.hr.recruitment.JobRecommendationSelection
import kotlin.test.*

class JobRecommendationContractTest {
    private val input=AgentContracts.prepareInput("recommend",AgentContracts.sample("recommend"))
    private fun row(id:String,score:Any?=70)=mapOf("jobId" to id,"score" to score,"summary" to "合成简历技能与岗位要求比较","strengths" to listOf("SQL课程项目"),"gaps" to emptyList<String>(),"missing" to listOf("实际工作经验待核实"),"evidence" to listOf("resume","job:$id"))
    private fun validate(vararg rows:Map<String,Any?>)=AgentContracts.validate("recommend",mapOf("rankings" to rows.toList()),input)
    @Test fun `sorts all jobs descending puts unknown last and derives titles from original jobs`() {
        val result=validate(row("1",30),row("2",90))
        val ranked=result["rankings"] as List<Map<String,Any?>>
        assertEquals(listOf("2","1"),ranked.map{it["jobId"]})
        assertEquals("合成前端开发岗位",ranked[0]["jobTitle"])
        assertEquals(listOf("2","1"),(validate(row("1",null),row("2",0))["rankings"] as List<Map<String,Any?>>).map{it["jobId"]})
        assertEquals(result,AgentContracts.validate("recommend",result,input),"Persisted normalized output can be validated again on recovery")
        val spoofed=validate(row("1")+mapOf("jobTitle" to "伪造岗位","jobVersionId" to "unseen"),row("2"))
        assertEquals("合成后端开发岗位",(spoofed["rankings"] as List<Map<String,Any?>>)[0]["jobTitle"])
    }
    @Test fun `rejects missing duplicate foreign jobs invalid scores and unsupported evidence`() {
        for(rows in listOf(listOf(row("1")),listOf(row("1"),row("1")),listOf(row("1"),row("3"))))assertFailsWith<ZZException>{validate(*rows.toTypedArray())}
        for(score in listOf(-1,101,Double.NaN,Double.POSITIVE_INFINITY,"80"))assertFailsWith<ZZException>{validate(row("1",score),row("2"))}
        for(refs in listOf(emptyList(),listOf("resume"),listOf("job:1"),listOf("resume","job:2"),listOf("resume","job:1","profile")))assertFailsWith<ZZException>{validate(row("1")+("evidence" to refs),row("2"))}
        assertFailsWith<ZZException>{validate(row("1",null)+("missing" to emptyList<String>()),row("2"))}
    }
    @Test fun `selection defaults to manual and only supported modes are accepted`() {
        assertEquals("manual",JobRecommendationSelection.mode(emptyMap()))
        for(mode in listOf("auto","manual"))assertEquals(mode,JobRecommendationSelection.mode(mapOf("selectionMode" to mode)))
        for(mode in listOf("",true,1,"automatic"))assertFailsWith<ZZException>{JobRecommendationSelection.mode(mapOf("selectionMode" to mode))}
    }
    @Test fun `only job list and full resume are sent to model`() {
        val resume=mapOf("skills" to listOf("SQL"),"otherInfo" to mapOf("notes" to "完整补充信息"))
        val prepared=AgentContracts.prepareInput("recommend",input+mapOf("resumeData" to resume,"assetId" to 10,"contactPhone" to "19900000001","agentBinding" to emptyMap<String,Any?>(),"selectionMode" to "auto","requestedBy" to mapOf("id" to "99")))
        assertEquals(setOf("jobs","resume"),prepared.keys);assertEquals(resume,prepared["resume"])
        assertFailsWith<ZZException>{AgentContracts.prepareInput("recommend",input+("jobs" to emptyList<Any>()))}
        assertFailsWith<ZZException>{AgentContracts.prepareInput("recommend",input+("jobs" to List(31){mapOf("jobId" to (it+1).toString())}))}
        assertFailsWith<ZZException>{AgentContracts.prepareInput("recommend",input+("jobs" to List(2){mapOf("jobId" to "1")}))}
    }
}
