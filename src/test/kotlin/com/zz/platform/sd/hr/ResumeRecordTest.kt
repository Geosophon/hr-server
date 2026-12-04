package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.ResumeRecord
import com.zz.platform.sd.hr.recruitment.RecruitmentDb
import java.math.BigDecimal
import kotlin.test.*

class ResumeRecordTest {
    private fun document()=mapOf<String,Any?>(
        "baseInfo" to mapOf("name" to "合成候选人","gender" to "女","phone" to "19900000001"),
        "jobIntent" to mapOf("position" to "智能体工程师","location" to listOf("上海","宁波"),"salaryExpectation" to "15-20K/月"),
        "education" to listOf(mapOf("school" to "合成本科学校","degree" to "本科","major" to "软件工程"),mapOf("school" to "合成硕士学校","degree" to "硕士","major" to "人工智能")),
        "workExperience" to listOf(mapOf("company" to "合成公司","position" to "开发实习生","startDate" to "2025-06","endDate" to "2025-09")),
        "projects" to listOf(mapOf("name" to "合成项目","description" to "原始项目内容")),"skills" to listOf("Python"),"certificates" to emptyList<Any>(),"supplementary" to mapOf("selfEvaluation" to "合成描述"))
    @Test fun `nine parts and eleven facts retain original categories and explicit salary units`() {
        val data=ResumeRecord.data(null,document());assertEquals(9,data.size);assertEquals(emptyMap<String,Any?>(),data["otherInfo"])
        val fields=ResumeRecord.fields(data)
        assertEquals("女",fields["gender"]);assertEquals("硕士",fields["education"]);assertEquals("合成硕士学校",fields["school"]);assertEquals("人工智能",fields["major"])
        assertEquals("智能体工程师",fields["targetJob"]);assertEquals("上海、宁波",fields["location"])
        assertEquals(0,(fields["salaryMin"] as BigDecimal).compareTo(BigDecimal(15000)));assertEquals(0,(fields["salaryMax"] as BigDecimal).compareTo(BigDecimal(20000)));assertEquals("月",fields["salaryUnit"])
        assertEquals("合成公司 / 开发实习生 / 2025-06—2025-09",fields["experience"])
        val stored=ResumeRecord.storage(data);assertEquals(9,ResumeRecord.parts.values.count{stored[it]!=null});assertEquals("合成候选人",stored["resumeName"]);assertEquals(false,stored["resumeReviewed"])
    }
    @Test fun `reviewed edits other information and nullable salary are independent of original output`() {
        val raw=ResumeRecord.data(null,document()).toMutableMap();raw["projects"]=listOf(mapOf("name" to "核对后项目"));raw["otherInfo"]=mapOf("notes" to "本人补充")
        val checked=ResumeRecord.confirmed(raw,document(),"已确认姓名","+8619900000001")
        assertEquals("已确认姓名",RecruitmentDb.jsonMap(checked["baseInfo"])["name"]);assertTrue(ResumeRecord.resumeText(checked).contains("核对后项目"));assertTrue(ResumeRecord.resumeText(checked).contains("本人补充"))
        assertEquals(true,ResumeRecord.storage(checked,true)["resumeReviewed"])
        val unspecified=ResumeRecord.data(null,document()+("jobIntent" to mapOf("salaryExpectation" to "面议")))
        assertNull(ResumeRecord.fields(unspecified)["salaryMin"]);assertNull(ResumeRecord.fields(unspecified)["salaryMax"])
        assertFailsWith<ZZException>{ResumeRecord.confirmed(raw+("jobIntent" to mapOf("salaryMin" to 20000,"salaryMax" to 15000)),document(),"姓名","19900000001")}
        assertFailsWith<ZZException>{ResumeRecord.data(raw+("unapproved" to "extra"))}
    }
}
