package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.*
import kotlin.test.*

class EvaluationCopyRulesTest {
    @Test fun `copy detail and download require session but no menu grant`() {
        val base=org.noear.solon.config.yaml.PropertiesYaml()
        requireNotNull(javaClass.getResourceAsStream("/app.yml")).use(base::loadYml)
        for((name,config) in listOf("app.yml" to base)+EnvironmentConfigurationFixtures.configurations()) {
            fun entries(key:String)=generateSequence(0){it+1}.map{config.getProperty("$key[$it]")}.takeWhile{it!=null}.filterNotNull().toList()
            val sessionOnly=entries("zz.platform.sd.auth.auth-config.excludes")
            val anonymous=entries("zz.platform.sd.auth.sso-config.excludes")
            for(button in listOf("detail","download")) {
                assertTrue("evaluationCopyView/$button" in sessionOnly,name)
                assertFalse(anonymous.any{it.contains("evaluationCopy")})
                assertFalse(com.zz.platform.sd.hr.security.EmployeeLoginRoutes.isPublic("hr/qw/evaluationCopyView/$button"))
            }
            assertFalse("evaluationCopyView/*" in sessionOnly)
        }
    }

    @Test fun `legacy submissions omit copies and employee IDs remain exact`() {
        assertEquals(emptyList(),EvaluationCopies.ids(null))
        assertEquals(emptyList(),EvaluationCopies.ids(emptyList<String>()))
        assertEquals(listOf(9007199254740993L,12L),EvaluationCopies.ids(listOf("9007199254740993","12","9007199254740993")))
    }
    @Test fun `invalid recipients and oversized batches fail before sending`() {
        for(value in listOf<Any>("12",mapOf("id" to 12),listOf(null),listOf("not-an-id"),listOf(0),listOf(-1),List(51){"1"}))
            assertEquals(400,assertFailsWith<ZZException>{EvaluationCopies.ids(value)}.code)
    }
    @Test fun `rejected interviews retain receipts but withdrawn archived and inactive data are unavailable`() {
        EvaluationCopies.available(mapOf("state" to "closed","archived" to false),"active")
        EvaluationCopies.available(mapOf("state" to "interview_passed","archived" to false),"active")
        EvaluationCopies.available(mapOf("state" to "interview_passed","archived" to false),"offline")
        for((app,status) in listOf(
            mapOf("state" to "withdrawn","archived" to false) to "active",
            mapOf("state" to "closed","archived" to true) to "active",
            mapOf("state" to "interview_passed","archived" to false) to "erased",
            mapOf("state" to "interview_passed","archived" to false) to null))
            assertEquals(403,assertFailsWith<ZZException>{EvaluationCopies.available(app,status)}.code)
    }
    @Test fun `copy cards enter the dedicated authenticated record preserving deployment directory`() {
        val entry="https://hr.example/hr/hr-qw/#/login/wecom"
        val task=mapOf("id" to "1","eventType" to EvaluationCopies.EVENT,"payload" to RecruitmentDb.encode(mapOf("copyId" to "9007199254740993","title" to "面试评价抄送","text" to "请登录查看简历及本次面试评价。")))
        val card=WecomMessageRules.card(task,entry)
        assertEquals("https://hr.example/hr/hr-qw/#/evaluation-copies/9007199254740993",card["url"])
        assertEquals("面试评价抄送",card["title"])
        assertFalse(card["description"].toString().contains("recruitment/applications"))
        for(id in listOf("../1","1?recipient=2","0","-1"))
            assertEquals(400,assertFailsWith<ZZException>{EmployeeNotificationLinks.link(task+mapOf("payload" to mapOf("copyId" to id)),entry)}.code)
    }
    @Test fun `copy file selection rejects other resume assets including unrelated pages`() {
        assertEquals(2,ResumePreviewFiles.select(1,listOf(mapOf("assetId" to "2")),"2").toInt())
        assertEquals(403,assertFailsWith<ZZException>{ResumePreviewFiles.select(1,listOf(mapOf("assetId" to "2")),"3")}.code)
    }
}
