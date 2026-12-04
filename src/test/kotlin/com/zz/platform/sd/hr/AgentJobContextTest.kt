package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.ai.*
import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.DigitalInterviewReport
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import kotlin.test.*

class AgentJobContextTest {
    private val published=mapOf<String,Any?>("title" to "合成岗位","publicNote" to "接受课程项目","requirements" to "SQL")
    private val current=mutableMapOf<String,Any?>("revision" to 7,"internalNote" to "重点核实独立优化查询的实践")

    @Test fun `private capture preserves the bound public version and remains frozen after edits`() {
        val job=AgentJobContext.capture(published,1L,11L,current,"2026-11-03T01:00:00Z")
        val persisted=RecruitmentDb.jsonMap(RecruitmentDb.encode(job))
        current["internalNote"]="新版内部要求";current["revision"]=8
        assertEquals("重点核实独立优化查询的实践",job["internalNote"])
        assertEquals(persisted,RecruitmentDb.jsonMap(RecruitmentDb.encode(job)))
        assertEquals("接受课程项目",job["publicNote"])
        val metadata=job["_internalContext"] as Map<*,*>
        assertEquals("11",metadata["jobVersionId"]);assertEquals(7,metadata["jobRevision"])
        assertFalse(published.containsKey("internalNote"));assertFalse(published.containsKey("_internalContext"))
        val next=AgentJobContext.capture(published,1L,11L,current)
        assertEquals("新版内部要求",next["internalNote"])
        val public=JobRules.snapshot(job)
        assertEquals("接受课程项目",public["publicNote"])
        assertFalse(public.containsKey("internalNote"));assertFalse(public.containsKey("_internalContext"))
    }

    @Test fun `all job consumers retain notes but public application snapshot is never changed`() {
        val snapshot=mapOf("job" to published,"resumeData" to mapOf("skills" to listOf("SQL")))
        val job=AgentJobContext.capture(published,1,11,current)
        val privateInput=snapshot+("job" to job)
        for(kind in listOf("screen","questions","report","score","review")){
            assertEquals(job,AgentContracts.prepareInput(kind,privateInput)["job"],kind)
        }
        val digital=DigitalInterviewReport.payload(mapOf("snapshot" to snapshot),emptyMap(),emptyList(),emptyMap(),job)
        assertEquals(job,digital["job"])
        assertEquals(published,snapshot["job"])
        assertFalse(RecruitmentDb.encode(snapshot).contains("internalNote"))
    }

    @Test fun `recommendation preserves distinct notes and empty notes without mixing jobs`() {
        val jobs=listOf(AgentJobContext.capture(published,1,11,current)+("jobId" to "1"),
            AgentJobContext.capture(published,2,22,emptyMap())+("jobId" to "2"))
        val input=JobRecommendationContract.prepare(mapOf("jobs" to jobs,"resume" to mapOf("skills" to listOf("SQL"))))
        assertEquals(jobs,input["jobs"])
        assertEquals("",jobs[1]["internalNote"])
        assertEquals("2",(jobs[1]["_internalContext"] as Map<*,*>)["jobId"])
    }

    @Test fun `published custom prompts receive job rules and campus assessment only in matching agents`() {
        for(kind in listOf("screen","recommend","questions","report","score","review")){
            val prompt=AgentContracts.instructions(kind,"已发布自定义提示词")
            assertTrue(prompt.startsWith("已发布自定义提示词"))
            for(text in listOf("publicNote","internalNote","明确矛盾","待核实","候选人可见题干"))assertTrue(prompt.contains(text),"$kind: $text")
            assertEquals(1,Regex("平台职位资料使用规则（job-context-v1）").findAll(JobAssessmentInstructions.append(kind,prompt)).count())
            val default=AgentContracts.instructions(kind,AgentContracts.prompt(kind))
            assertEquals(1,Regex("平台职位资料使用规则（job-context-v1）").findAll(default).count())
            assertEquals(kind in setOf("screen","recommend"),prompt.contains("应届生潜力参考"))
        }
        for(kind in listOf("mail_classify","parse","director"))assertEquals("自定义提示词",AgentContracts.instructions(kind,"自定义提示词"))
        for(kind in listOf("screen","recommend")){
            val prompt=AgentContracts.instructions(kind,"自定义")
            for(text in listOf("个人贡献","实际应用","持续改进","不能仅因职位targetType=campus","不直接扣分","社招候选人沿用原匹配规则"))assertTrue(prompt.contains(text))
        }
        assertTrue(AgentContracts.instructions("report","自定义").contains("职位预算不等于面试官建议薪资"))
    }
}
