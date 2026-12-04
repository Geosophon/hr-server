package com.zz.platform.sd.hr

import com.fasterxml.jackson.databind.ObjectMapper
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.ApplicationStateFilter
import com.zz.platform.sd.core.dataset.ConditionItem
import com.zz.platform.sd.core.dataset.ConditionConfig
import kotlin.test.*

class ApplicationStateFilterTest {
    @Test fun `closed applications are excluded from list queries`() {
        val condition=ApplicationStateFilter.visibility().single()
        assertEquals("t1.state",condition.var_)
        assertEquals(org.anyline.entity.Compare.NOT_IN.code,condition.compare)
        assertEquals(listOf("closed"),condition.values)
        for(value in listOf(null,false,0))assertEquals(listOf(condition),ApplicationStateFilter.visibility(value))
        for(value in listOf(true,1))assertTrue(ApplicationStateFilter.visibility(value).isEmpty())
    }
    @Test fun `application visibility rejects malformed switch values`() {
        for(value in listOf("true","false","1","",2,-1,1.5,emptyList<Any>(),mapOf("value" to true))) {
            assertEquals(400,assertFailsWith<ZZException> { ApplicationStateFilter.visibility(value) }.code)
        }
    }
    @Test fun `empty single and multiple states preserve compatibility and union semantics`() {
        for(value in listOf(null,"","  ",emptyList<String>()))assertEquals(emptyList(),ApplicationStateFilter.normalize(value))
        assertEquals(listOf("hired"),ApplicationStateFilter.normalize("hired"))
        assertEquals(listOf("screening_running","screening_review"),ApplicationStateFilter.normalize("screening_manual"))
        assertEquals(listOf("screening_running","screening_review","hired"),ApplicationStateFilter.normalize(listOf("screening_running","screening_manual"," hired ","","hired")))
    }
    @Test fun `malformed and oversized selections are rejected`() {
        for(value in listOf(1,true,mapOf("state" to "hired"),listOf(null),listOf(1),listOf(listOf("hired")),"x".repeat(61),List(51){"hired"},"interview_scheduled:0","interview_scheduled:10001","hired:1","interview_scheduled:1:2","interview_scheduled:abc")) {
            assertEquals(400,assertFailsWith<ZZException>{ApplicationStateFilter.normalize(value)}.code)
        }
    }
    @Test fun `application filter exposes split stages and uses IN without changing other lists`() {
        val mapper=ObjectMapper()
        val config=mapper.readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
        val field=config["condition-form"].flatMap{it["formItems"].toList()}.single{it["model"].asText()=="state"}
        assertTrue(field["attrs"]["multiple"].asBoolean());assertTrue(field["attrs"]["clearable"].asBoolean())
        assertEquals("阶段",field["attrs"]["label"].asText())
        assertEquals("全部阶段",field["attrs"]["placeholder"].asText())
        assertFalse(config["columns"].any{it["field"].asText()=="screenState"})
        val options=field["options"].associate{it["value"].asText() to it["label"].asText()}
        assertEquals("初筛中",options["screening_running"]);assertEquals("待初筛复核",options["screening_review"])
        assertEquals("储备（待HR决定）",options["reserve"])
        for(state in listOf("first_manual_pending","waiting_first","first_evaluation","first_review","waiting_second","second_evaluation")) {
            assertFalse(options.containsKey(state),"Legacy stage $state must not be a separate option")
        }
        assertEquals("待初面安排",options["waiting_interview:1"])
        assertEquals("初面待确认",options["interview_confirming:1"])
        assertEquals("初面已预约",options["interview_scheduled:1"])
        assertEquals("二面待评价",options["interview_evaluation:2"])
        assertEquals("三面通过",options["interview_passed:3"])
        assertFalse(options.values.any{it.contains("各轮次")})
        assertEquals(options.size,options.values.toSet().size)
        assertEquals("已关闭",options["closed"])
        assertFalse(options.containsKey("screening_manual"))
        val condition=config["conditions"]["items"].single{it["key"].asText()=="state"}
        assertEquals(org.anyline.entity.Compare.IN.code,condition["compare"].asInt())
        assertTrue(condition["var"].asText().contains("when t1.state='decision_pending' and ir.conclusion='reserve' then 'reserve'"))
        for(name in listOf("interviews","evaluations","policies","notifications")) {
            val other=mapper.readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.$name.json"))
            assertEquals(10,other["conditions"]["items"].single{it["key"].asText()=="state"}["compare"].asInt())
        }
    }
    @Test fun `round options reuse stage names and include existing higher rounds without duplicates`() {
        val base=listOf(
            mapOf("label" to "待初筛","value" to "screening_pending"),
            mapOf("label" to "初面已预约","value" to "first_scheduled"),
            mapOf("label" to "待录用确认","value" to "decision_pending")
        )
        val options=ApplicationStateFilter.options(base,listOf(1,2,12,12))
        assertEquals(1,options.count{it["label"]=="初面已预约"})
        assertTrue(options.any{it["label"]=="第12轮面试通过"&&it["value"]=="interview_passed:12"})
        assertTrue(options.any{it["label"]=="待第12轮面试安排"})
        assertEquals(options,ApplicationStateFilter.options(options,listOf(12)))
        assertEquals(listOf("interview_scheduled:1","hired"),ApplicationStateFilter.normalize(listOf("interview_scheduled:1","hired")))
        assertEquals(listOf("interview_scheduled:1"),ApplicationStateFilter.normalize(listOf(" interview_scheduled:01 ","interview_scheduled:1")))
    }
    @Test fun `dropdown follows recruitment progression with unified rounds and outcomes last`() {
        val config=ObjectMapper().readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
        val field=config["condition-form"].flatMap { it["formItems"].toList() }.single { it["model"].asText()=="state" }
        val base=field["options"].map { mapOf("label" to it["label"].asText(),"value" to it["value"].asText()) }
        val expected=listOf(
            "resume_pending","resume_manual","screening_pending","screening_running","screening_review",
            "waiting_interview:1","interview_confirming:1",
            "interview_scheduled:1","interview_active:1","interview_evaluation:1","interview_passed:1",
            "waiting_interview:2","interview_confirming:2","interview_scheduled:2",
            "interview_active:2","interview_evaluation:2","interview_passed:2",
            "waiting_interview:3","interview_confirming:3","interview_scheduled:3","interview_active:3","interview_evaluation:3","interview_passed:3",
            "decision_pending","reserve","offer_pending","offer_sent","offer_accepted","hired",
            "offer_declined","offer_expired","offer_revoked","not_hired","closed","withdrawn"
        )
        assertEquals(expected,base.map { it["value"] })
        assertEquals(expected,ApplicationStateFilter.options(base.reversed(),emptyList()).map { it["value"] })
        val split=expected.indexOf("decision_pending")
        val higher=listOf(4,12).flatMap { round ->
            listOf("waiting_interview","interview_confirming","interview_scheduled","interview_active","interview_evaluation","interview_passed").map { "$it:$round" }
        }
        val expanded=ApplicationStateFilter.options(base.reversed(),listOf(12,4,12))
        assertEquals(expected.take(split)+higher+expected.drop(split),expanded.map { it["value"] })
        assertEquals(expanded,ApplicationStateFilter.options(expanded,listOf(4,12)))
    }
    @Test fun `round selections form a union and scheduled stages include historical states`() {
        val template=ConditionItem(key="state",var_="stage",compare=40)
        val condition=ApplicationStateFilter.condition(template,listOf("reserve","interview_scheduled:1","interview_confirming:2"))
        assertEquals(listOf("reserve","interview_scheduled:1","interview_confirming:2"),condition.values)
        assertEquals(40,condition.compare)
        assertTrue(condition.var_.contains("when t1.state='first_scheduled' then 'interview_scheduled:1'"))
        assertTrue(condition.var_.contains("coalesce(t1.current_round_no,1)"))
        assertTrue(condition.var_.endsWith("else stage end)"))
        assertEquals(template,ApplicationStateFilter.condition(template,emptyList()))
        val compatible=ApplicationStateFilter.condition(template,listOf("interview_scheduled","first_scheduled","interview_confirming:2"))
        assertFalse(compatible.var_.contains("when t1.state='interview_scheduled'"))
        assertFalse(compatible.var_.contains("when t1.state='first_scheduled'"))
        val all=listOf("waiting_interview","interview_confirming","interview_scheduled","interview_active","interview_evaluation","interview_passed","first_manual_pending","waiting_first","waiting_second","first_scheduled","second_scheduled","first_active","first_evaluation","first_review","second_evaluation","interview_scheduled:1")
        assertEquals("stage",ApplicationStateFilter.condition(template,all).var_)
        val built=ApplicationStateFilter.queryConfig(ConditionConfig(items=listOf(condition))).configChain.configs.single()
        assertEquals(condition.var_,built.variable)
        assertEquals(condition.values,built.values)
    }
    @Test fun `legacy options are removed and pending review belongs to evaluation rather than passed`() {
        val legacy=listOf("first_manual_pending","waiting_first","first_scheduled","first_active","first_evaluation","first_review","waiting_second","second_scheduled","second_evaluation")
        val base=legacy.map { mapOf("label" to it,"value" to it) }
        assertFalse(ApplicationStateFilter.options(base,emptyList()).any { it["value"] in legacy })
        val template=ConditionItem(key="state",var_="stage",compare=40)
        val condition=ApplicationStateFilter.condition(template,listOf("interview_evaluation:1"))
        val mappings=mapOf(
            "first_manual_pending" to "waiting_interview:1","waiting_first" to "waiting_interview:1",
            "first_evaluation" to "interview_evaluation:1","first_review" to "interview_evaluation:1",
            "waiting_second" to "waiting_interview:2","second_evaluation" to "interview_evaluation:2"
        )
        for((state,stage) in mappings)assertTrue(condition.var_.contains("when t1.state='$state' then '$stage'"))
        val compatible=ApplicationStateFilter.condition(template,listOf("first_review","interview_evaluation:1"))
        assertFalse(compatible.var_.contains("when t1.state='first_review'"))
        assertEquals(listOf("first_review"),ApplicationStateFilter.normalize("first_review"))
    }
    @Test fun `both clients receive a visible show all switch for applications`() {
        val config=ObjectMapper().readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
        val fields=config["condition-form"].flatMap { it["formItems"].toList() }
        val field=fields.single { it["model"].asText()=="showAll" }
        assertEquals("ZZSwitch",field["type"].asText())
        assertEquals("显示所有",field["attrs"]["label"].asText())
        assertEquals(1,field["attrs"]["active-value"].asInt())
        assertEquals(0,field["attrs"]["inactive-value"].asInt())
        assertTrue(fields.indexOf(field)<4,"The switch is visible without expanding mobile filters")
    }
}
