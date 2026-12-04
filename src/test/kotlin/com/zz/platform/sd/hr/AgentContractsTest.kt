package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.AgentContracts
import com.zz.platform.sd.hr.ai.ResumeSections
import kotlin.test.*

class AgentContractsTest {
    @Test fun `report evidence uses actual sources and ignores spoofed allowed lists`() {
        val input=AgentContracts.prepareInput("screen",AgentContracts.sample("screen")+mapOf("allowedEvidence" to listOf("other_candidate")))
        assertEquals(setOf("resume","job"),(input["allowedEvidence"] as List<*>).toSet())
        val report=mapOf<String,Any?>("recommendation" to "recommend_review","score" to 60,"summary" to "合成课程项目证据","evidence" to listOf("resume"),"missing" to emptyList<String>(),"dimensions" to emptyMap<String,Any?>())
        AgentContracts.validate("screen",mapOf("report" to report),input)
        for(ref in listOf("other_candidate","resume.skills","合成数据库课程项目"))assertFailsWith<ZZException>{AgentContracts.validate("screen",mapOf("report" to report+("evidence" to listOf(ref))),input)}
        assertFailsWith<ZZException>{AgentContracts.validate("screen",mapOf("report" to report+("evidence" to listOf("profile"))),input-("profile"))}
        assertFailsWith<ZZException>{AgentContracts.validate("screen",mapOf("report" to report+("evidence" to emptyList<String>())),input)}
        AgentContracts.validate("screen",mapOf("report" to report+mapOf("score" to null,"evidence" to emptyList<String>())),input)
        AgentContracts.validate("screen",mapOf("report" to report+("dimensions" to mapOf("professional" to 60))),input)
        for(dimensions in listOf(mapOf("professional" to mapOf("score" to 60)),mapOf("professional" to null),mapOf("degree" to 60),mapOf("professional" to 101)))assertFailsWith<ZZException>{AgentContracts.validate("screen",mapOf("report" to report+("dimensions" to dimensions)),input)}
        val score=AgentContracts.prepareInput("score",AgentContracts.sample("score"))
        assertEquals(listOf("t1"),score["allowedEvidence"])
        AgentContracts.validate("score",mapOf("report" to report+("evidence" to listOf("t1"))),score)
        assertFailsWith<ZZException>{AgentContracts.validate("score",mapOf("report" to report),score)}
    }
    @Test fun `screening dimension reasons preserve concise evaluations and reject unscored or malformed explanations`() {
        val input=AgentContracts.prepareInput("screen",AgentContracts.sample("screen"))
        val reasons=mapOf("professional" to "掌握SQL并有接口开发经历，符合后端技能要求","practice" to "仅有课程项目，未达到岗位三年交付经验要求")
        val report=mapOf<String,Any?>("recommendation" to "recommend_review","score" to 70,"summary" to "合成岗位对照评价","evidence" to listOf("resume","job"),"dimensions" to mapOf("professional" to 85,"practice" to 50),"dimensionReasons" to reasons)
        assertEquals(reasons,(AgentContracts.validate("screen",mapOf("report" to report),input)["report"] as Map<*,*>)["dimensionReasons"])
        // Existing reports without the new optional field remain valid.
        AgentContracts.validate("screen",mapOf("report" to report-"dimensionReasons"),input)
        for(bad in listOf(null,listOf("评价"),emptyMap<String,String>(),reasons-"practice",reasons+("degree" to "不匹配"),reasons+("professional" to " "),reasons+("professional" to "字".repeat(101)),reasons+("professional" to 85)))assertFailsWith<ZZException>{
            AgentContracts.validate("screen",mapOf("report" to report+("dimensionReasons" to bad)),input)
        }
    }
    @Test fun `screening agent outputs ranked gain and loss points independently of dimension thresholds`() {
        val input=AgentContracts.prepareInput("screen",AgentContracts.sample("screen"))
        val strengths=listOf("有SQL及接口开发经历，符合后端技能要求","能独立编写接口测试，符合质量要求")
        val gaps=listOf("仅有课程项目，未达到三年交付经验要求")
        val report=mapOf<String,Any?>("recommendation" to "recommend_review","score" to 70,"summary" to "合成岗位对照评价","evidence" to listOf("resume","job"),"dimensions" to mapOf("professional" to 70,"practice" to 70),"strengths" to strengths,"gaps" to gaps)
        val validated=AgentContracts.validateFresh("screen",mapOf("report" to report),input)["report"] as Map<*,*>
        assertEquals(strengths,validated["strengths"]);assertEquals(gaps,validated["gaps"])
        assertFailsWith<ZZException>{AgentContracts.validateFresh("screen",mapOf("report" to report-setOf("strengths","gaps")),input)}
        AgentContracts.validate("screen",mapOf("report" to report+mapOf("strengths" to emptyList<String>(),"gaps" to emptyList<String>())),input)
        AgentContracts.validate("screen",mapOf("report" to report-setOf("strengths","gaps")),input)
        for(bad in listOf(null,"评价",listOf(70),listOf(" "),listOf("字".repeat(101)),List(3){"评价$it"},listOf("重复"," 重复 ")))for(key in listOf("strengths","gaps"))assertFailsWith<ZZException>{
            AgentContracts.validate("screen",mapOf("report" to report+(key to bad)),input)
        }
        assertFailsWith<ZZException>{AgentContracts.validate("screen",mapOf("report" to report-"gaps"),input)}
        assertFailsWith<ZZException>{AgentContracts.validate("screen",mapOf("report" to report+mapOf("score" to null,"evidence" to emptyList<String>())),input)}
        for(prompt in listOf(AgentContracts.prompt("screen"),AgentContracts.instructions("screen","已保存的自定义初筛提示词"))){
            for(text in listOf("strengths","gaps","具体事实","岗位要求","不依赖80分或60分","未提供信息不能断言不符合要求"))assertTrue(prompt.contains(text),text)
        }
        assertFalse(AgentContracts.instructions("score","旧面试评分提示词").contains("strengths"))
    }
    @Test fun `screening transmits full parsed resume and job while dropping workflow metadata`() {
        val parsed=mapOf("baseInfo" to mapOf("name" to "合成候选人"),"jobIntent" to mapOf("targetJob" to "合成岗位"),"education" to listOf(mapOf("school" to "合成大学")),"workExperience" to emptyList<Any>(),"projects" to listOf(mapOf("name" to "合成课程项目")),"skills" to listOf("SQL"),"certificates" to emptyList<Any>(),"supplementary" to emptyMap<String,Any?>(),"otherInfo" to mapOf("notes" to "合成补充"))
        val job=mapOf("title" to "合成岗位","requirements" to "SQL")
        val input=AgentContracts.prepareInput("screen",mapOf("job" to job,"resumeData" to parsed,"profile" to mapOf("name" to "旧摘要"),"resumeText" to "旧文字","assetId" to 10,"agentBinding" to mapOf("versions" to mapOf("review" to null)),"contactPhone" to "19900000001"))
        assertEquals(setOf("job","resume","allowedEvidence"),input.keys);assertEquals(parsed,input["resume"]);assertEquals(job,input["job"])
        val legacy=AgentContracts.prepareInput("screen",mapOf("job" to job,"resumeText" to "合成旧简历","profile" to mapOf("education" to "bachelor")))
        assertEquals("合成旧简历",(legacy["resume"] as Map<*,*>)["text"]);assertEquals(mapOf("education" to "bachelor"),(legacy["resume"] as Map<*,*>)["summary"])
    }
    @Test fun `resume contact extraction requires its real cited source and no identity fields`() {
        val input=AgentContracts.sample("parse")
        val output=mapOf<String,Any?>("profile" to emptyMap<String,Any?>(),"phone" to "19900000001","email" to "","evidence" to mapOf("phone" to listOf("p1")),"missing" to emptyList<String>())
        assertEquals("19900000001",AgentContracts.validate("parse",output,input)["phone"])
        assertFailsWith<ZZException>{AgentContracts.validate("parse",output+("phone" to "19900000002"),input)}
        assertFailsWith<ZZException>{AgentContracts.validate("parse",output+("evidence" to mapOf("phone" to listOf("another_resume"))),input)}
        assertFailsWith<ZZException>{AgentContracts.validate("parse",output+("profile" to mapOf("candidateId" to "other")),input)}
        assertFailsWith<ZZException>{AgentContracts.validate("parse",output+("profile" to mapOf("name" to "missing evidence")),input)}
    }
    @Test fun `eight resume categories preserve source excerpts and reject fabricated evidence`() {
        val input=mapOf<String,Any?>("textBlocks" to listOf(mapOf("id" to "p1","text" to "教育经历：合成大学，\n计算机专业，本科。")))
        val empty=ResumeSections.legacyNames.keys.associateWith{emptyList<Map<String,Any?>>()}
        val education=listOf(mapOf("text" to "合成大学，计算机专业，本科。","evidence" to listOf("p1")))
        val sections=empty+("education" to education)
        val legacy=mapOf<String,Any?>("profile" to mapOf("name" to ""),"phone" to "","evidence" to emptyMap<String,Any?>(),"missing" to emptyList<String>())
        assertFalse(AgentContracts.validate("parse",legacy,input).containsKey("sections"))
        assertEquals(sections,AgentContracts.validate("parse",legacy+("sections" to sections),input)["sections"])
        ResumeSections.requireRequested("sections "+ResumeSections.legacyNames.keys.joinToString(),legacy+("sections" to sections))
        assertFailsWith<ZZException>{ResumeSections.requireRequested(AgentContracts.prompt("parse"),legacy)}
        ResumeSections.requireRequested("只提取姓名和手机号",legacy)
        for(bad in listOf(sections-"skills",sections+("other" to emptyList<Map<String,Any?>>())))assertFailsWith<ZZException>{ResumeSections.validate(bad,mapOf("p1" to "教育经历：合成大学，计算机专业，本科。"))}
        for(row in listOf(mapOf("text" to "合成大学","evidence" to listOf("other_resume")),mapOf("text" to "博士","evidence" to listOf("p1")),mapOf("text" to "合成大学","evidence" to emptyList<String>()),mapOf("text" to "合成大学","evidence" to listOf("p1"),"score" to 100)))assertFailsWith<ZZException>{AgentContracts.validate("parse",legacy+("sections" to empty+("education" to listOf(row))),input)}
        assertFailsWith<ZZException>{ResumeSections.validate(empty+("education" to List(41){education.single()}),mapOf("p1" to "合成大学，计算机专业，本科。"))}
    }
    @Test fun `flat resume JSON preserves full information with exactly eight top level categories`() {
        val input=AgentContracts.sample("parse")
        val output=mapOf<String,Any?>("baseInfo" to mapOf("name" to "合成测试候选人","phone" to "19900000001","email" to "","location" to "上海"),"jobIntent" to mapOf("position" to "后端开发","location" to "上海"),"education" to listOf(mapOf("school" to "合成测试大学","major" to "计算机","degree" to "本科","startDate" to "2022","endDate" to "2026")),"workExperience" to listOf(mapOf("company" to "合成软件公司","position" to "开发实习生","responsibilities" to "参与接口测试")),"projects" to listOf(mapOf("name" to "合成课程管理系统","description" to "负责数据库设计与接口实现")),"skills" to listOf("Kotlin","SQL","Git"),"certificates" to listOf(mapOf("name" to "合成校园程序设计竞赛二等奖")),"supplementary" to mapOf("volunteering" to listOf("校园志愿服务")))
        assertEquals(output,AgentContracts.validate("parse",output,input))
        ResumeSections.requireRequested(AgentContracts.prompt("parse"),output)
        assertEquals(ResumeSections.names.keys,AgentContracts.validate("parse",output,input).keys)
        assertFalse(AgentContracts.prompt("parse").contains("只填name"))
        for(bad in listOf(output-"jobIntent",output+("profile" to emptyMap<String,Any?>()),output+("education" to mapOf("school" to "合成测试大学")),output+("skills" to listOf(mapOf("text" to "SQL"))),output+("projects" to List(41){mapOf("name" to "项目")})))assertFailsWith<ZZException>{AgentContracts.validate("parse",bad,input)}
        val tooDeep=mapOf("extra" to mapOf("a" to mapOf("b" to mapOf("c" to mapOf("d" to mapOf("e" to "value"))))))
        for(base in listOf(mapOf("extra" to "x".repeat(6001)),tooDeep,(1..41).associate{"field$it" to "value"},(1..13).associate{"field$it" to "x".repeat(4000)}))assertFailsWith<ZZException>{AgentContracts.validate("parse",output+("baseInfo" to base),input)}
        for(base in listOf(mapOf("phone" to "19900000002"),mapOf("email" to "invented@example.invalid"),mapOf("name" to "不存在的姓名")))assertFailsWith<ZZException>{AgentContracts.validate("parse",output+("baseInfo" to base),input)}
        assertFailsWith<ZZException>{ResumeSections.requireRequested(AgentContracts.prompt("parse"),mapOf("profile" to emptyMap<String,Any?>()))}
        val empty=mapOf<String,Any?>("baseInfo" to mapOf("name" to "","phone" to "","email" to ""),"jobIntent" to emptyMap<String,Any?>(),"education" to emptyList<Any>(),"workExperience" to emptyList<Any>(),"projects" to emptyList<Any>(),"skills" to emptyList<String>(),"certificates" to emptyList<Any>(),"supplementary" to emptyMap<String,Any?>())
        assertEquals(empty,AgentContracts.validate("parse",empty,input))
    }
    @Test fun `automatic text parsing retains valid fields and rows when individual values are invalid`() {
        val education=mapOf("school" to "合成测试大学","degree" to "本科")
        val output=mapOf(
            "baseInfo" to mapOf("name" to "合成测试候选人","phone" to listOf("19900000001","19900000002"),"email" to "invented@example.invalid"),
            "jobIntent" to emptyMap<String,Any?>(),"education" to listOf(education,null),"workExperience" to emptyList<Any>(),
            "projects" to emptyList<Any>(),"skills" to listOf("SQL",mapOf("text" to "Git")),"certificates" to emptyList<Any>(),"supplementary" to emptyMap<String,Any?>()
        )
        val warnings=mutableListOf<String>()
        val checked=AgentContracts.validate("parse",output,AgentContracts.sample("parse"),warnings::add)
        assertEquals(mapOf("name" to "合成测试候选人","phone" to "","email" to ""),checked["baseInfo"])
        assertEquals(listOf(education),checked["education"])
        assertEquals(listOf("SQL"),checked["skills"])
        assertEquals(listOf("电话格式无效，已留空","邮箱未在简历原文中找到，已留空","教育经历中有1条格式异常，已跳过","专业技能中有1条格式异常，已跳过"),warnings)
        assertFailsWith<ZZException>{AgentContracts.validate("parse",output-"jobIntent",AgentContracts.sample("parse"),warnings::add)}
    }
    @Test fun `question and director actions cannot exceed current budgets or select unseen ids`() {
        val question=mapOf("text" to "合成问题","dimension" to "professional","reference" to "合成岗位","seconds" to 300,"followupLimit" to 1)
        assertFailsWith<ZZException>{AgentContracts.validate("questions",mapOf("questions" to listOf(question,question,question)),mapOf("job" to mapOf("interviewDurationMinutes" to 15)))}
        assertEquals(3,(AgentContracts.validate("questions",mapOf("questions" to listOf(question,question,question)),emptyMap())["questions"] as List<*>).size)
        val normalized=AgentContracts.validate("questions",mapOf("questions" to listOf(question)),emptyMap())
        assertEquals(normalized,AgentContracts.validate("questions",normalized,emptyMap()))
        val input=AgentContracts.sample("director")
        val ask=mapOf("action" to "ask","questionId" to "q1","text" to "合成问题")
        assertEquals("ask",AgentContracts.validate("director",ask,input)["action"])
        assertFailsWith<ZZException>{AgentContracts.validate("director",ask+("questionId" to "q2"),input)}
        assertFailsWith<ZZException>{AgentContracts.validate("director",ask+("action" to "followup"),input)}
        assertFailsWith<ZZException>{AgentContracts.validate("director",ask,input+("remainingSeconds" to 0))}
    }
}
