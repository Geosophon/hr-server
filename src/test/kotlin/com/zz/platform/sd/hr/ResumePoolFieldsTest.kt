package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.ResumePoolFields
import kotlin.test.*

class ResumePoolFieldsTest {
    @Test fun `stage shows the current round and distinguishes reserve from pending decision`() {
        for((state,label) in mapOf("waiting_interview" to "待三面安排","interview_confirming" to "三面待确认","interview_scheduled" to "三面已预约","interview_active" to "三面进行中","interview_evaluation" to "三面待评价","interview_passed" to "三面通过")) {
            assertEquals(label,ResumePoolFields.display(mapOf("state" to state,"currentRoundNo" to 3))["stageLabel"])
        }
        val reserved=ResumePoolFields.display(mapOf("state" to "decision_pending","latestConclusion" to "reserve"))
        assertEquals("储备（待HR决定）",reserved["stageLabel"])
        assertFalse(reserved.containsKey("latestConclusion"))
        assertEquals("待录用确认",ResumePoolFields.stageLabel(mapOf("state" to "decision_pending")))
        assertEquals("初面待复核",ResumePoolFields.stageLabel(mapOf("state" to "first_review")))
        assertEquals("二面已预约",ResumePoolFields.stageLabel(mapOf("state" to "second_scheduled")))
    }
    @Test fun `education codes are Chinese and every distinct school is displayed`() {
        val row = ResumePoolFields.display(mapOf("education" to "master", "educationHistory" to listOf(
            mapOf("school" to " 合成本科大学 "), mapOf("university" to "合成研究生大学"),
            mapOf("institution" to "合成本科大学"), mapOf("school" to "")), "resumeBaseInfo" to mapOf("workYears" to 5)))
        assertEquals("硕士", row["educationLabel"])
        assertEquals("合成本科大学、合成研究生大学", row["schools"])
        assertEquals("5年", row["workYears"])
        assertFalse(row.containsKey("educationHistory"))
        assertFalse(row.containsKey("resumeBaseInfo"))
        for ((value, label) in mapOf("bachelor" to "本科", "博士研究生" to "博士", "college" to "大专", "secondary" to "高中/中专"))
            assertEquals(label, ResumePoolFields.display(mapOf("education" to value))["educationLabel"])
    }

    @Test fun `snapshot history is a fallback and absent school remains empty`() {
        assertEquals("合成大学甲、合成大学乙", ResumePoolFields.display(mapOf("resumeData" to mapOf("education" to listOf(mapOf("school" to "合成大学甲"), mapOf("school" to "合成大学乙")))))["schools"])
        assertEquals("旧版合成学校", ResumePoolFields.display(mapOf("primarySchool" to "旧版合成学校"))["schools"])
        assertEquals("—", ResumePoolFields.display(emptyMap())["schools"])
    }

    @Test fun `schools and majors remain paired including repeated schools and missing values`() {
        val row = ResumePoolFields.display(mapOf("educationHistory" to listOf(
            mapOf("school" to "合成大学甲", "major" to "计算机"),
            mapOf("school" to "合成大学甲", "fieldOfStudy" to "数学"),
            mapOf("university" to "合成大学乙"),
            mapOf("specialization" to "物理"),
            mapOf("school" to "合成大学甲", "major" to "计算机"), emptyMap<String, String>())))
        assertEquals("合成大学甲、合成大学甲、合成大学乙、—", row["schools"])
        assertEquals("计算机、数学、—、物理", row["majors"])
        assertEquals("—", ResumePoolFields.display(emptyMap())["majors"])
        val legacy = ResumePoolFields.display(mapOf("primarySchool" to "合成学校", "primaryMajor" to "合成专业"))
        assertEquals("合成专业", legacy["majors"])
        assertFalse(legacy.containsKey("primaryMajor"))
        assertEquals("旧专业", ResumePoolFields.display(mapOf("resumeProfile" to mapOf("major" to "旧专业")))["majors"])
        assertEquals("快照专业", ResumePoolFields.display(mapOf("educationHistory" to emptyList<Any>(),
            "resumeData" to mapOf("education" to listOf(mapOf("institution" to "快照学校", "major" to "快照专业")))))["majors"])
    }

    @Test fun `school and major filters trim validate and clear`() {
        val filters = ResumePoolFields.filters(mapOf("school" to " 合成学校 ", "major" to " 数学 "))
        assertEquals("合成学校", filters["school"])
        assertEquals("数学", filters["major"])
        assertEquals("", ResumePoolFields.filters(mapOf("major" to null))["major"])
        for (key in listOf("school", "major")) for (value in listOf(listOf("数学"), "长".repeat(201)))
            assertEquals(400, assertFailsWith<ZZException> { ResumePoolFields.filters(mapOf(key to value)) }.code)
    }

    @Test fun `graduates have zero years and other applicants retain explicit years only`() {
        for (profile in listOf(mapOf("studentType" to "campus", "experience" to "3年"), mapOf("experience" to "应届生"), mapOf("workYears" to 0)))
            assertEquals("0年", ResumePoolFields.display(mapOf("resumeProfile" to profile))["workYears"])
        assertEquals("2.5年", ResumePoolFields.display(mapOf("resumeBaseInfo" to mapOf("experienceYears" to 2.5)))["workYears"])
        assertEquals("8年", ResumePoolFields.display(mapOf("resumeProfile" to mapOf("experience" to "8年工作经验")))["workYears"])
        for (value in listOf("合成公司 / 开发工程师 / 2020—2025", "未知", "-1", "NaN"))
            assertEquals("—", ResumePoolFields.display(mapOf("resumeProfile" to mapOf("experience" to value)))["workYears"])
    }

    @Test fun `time filters preserve timezone fractional bounds and clear safely`() {
        val from = "2026-10-28T12:00:00.123+08:00"
        val to = "2026-10-28T04:00:00.123Z"
        val filtered = ResumePoolFields.filters(mapOf("education" to "bachelor", "screenedTimeRange" to listOf(from, to)))
        assertEquals(filtered["screenedFromEpoch"], filtered["screenedToEpoch"])
        assertTrue("本科" in filtered["education"] as List<*>)
        assertNull(ResumePoolFields.filters(emptyMap())["screenedFromEpoch"])
        assertNull(ResumePoolFields.filters(mapOf("screenedTimeRange" to emptyList<String>()))["screenedToEpoch"])
        assertNotNull(ResumePoolFields.filters(mapOf("screenedTimeRange" to listOf(null, to)))["screenedToEpoch"])
        for (input in listOf(mapOf("education" to "malicious"), mapOf("education" to listOf("bachelor")),
            mapOf("screenedTimeRange" to "invalid"), mapOf("screenedTimeRange" to listOf(from)),
            mapOf("screenedTimeRange" to listOf("2026-10-29T00:00:00Z", to)),
            mapOf("screenedTimeRange" to listOf("2026-10-28", to))))
            assertEquals(400, assertFailsWith<ZZException> { ResumePoolFields.filters(input) }.code)
    }
}
