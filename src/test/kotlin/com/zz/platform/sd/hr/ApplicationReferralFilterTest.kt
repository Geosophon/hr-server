package com.zz.platform.sd.hr

import com.fasterxml.jackson.databind.ObjectMapper
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.ApplicationReferralFilter
import kotlin.test.*

class ApplicationReferralFilterTest {
    @Test fun `clear selection means all and false remains an active filter`() {
        for(value in listOf(null,"","  "))assertEquals(mapOf("referrerName" to ""),ApplicationReferralFilter.fields(mapOf("isReferral" to value)))
        for(value in listOf(false,"false"))assertEquals("false",ApplicationReferralFilter.fields(mapOf("isReferral" to value))["isReferral"])
        for(value in listOf(true," true "))assertEquals("true",ApplicationReferralFilter.fields(mapOf("isReferral" to value))["isReferral"])
        assertEquals("张三",ApplicationReferralFilter.fields(mapOf("referrerName" to " 张三 "))["referrerName"])
    }
    @Test fun `invalid flags and referrer values are rejected`() {
        for(value in listOf(0,1,"yes","false' or true --",listOf("true")))assertEquals(400,assertFailsWith<ZZException>{ApplicationReferralFilter.fields(mapOf("isReferral" to value))}.code)
        for(value in listOf(123,listOf("张三"),"名".repeat(81)))assertEquals(400,assertFailsWith<ZZException>{ApplicationReferralFilter.fields(mapOf("referrerName" to value))}.code)
    }
    @Test fun `configured controls use exact flag matching and partial referrer matching`() {
        val config=ObjectMapper().readTree(javaClass.getResourceAsStream("/dataset-settings/hr/recruitment.applications.json"))
        val forms=config["condition-form"].flatMap{it["formItems"].toList()}
        for((key,type,compare) in listOf(Triple("isReferral","ZZSelect",10),Triple("referrerName","ZZInput",50))){
            val field=forms.single{it["model"].asText()==key}
            assertEquals(type,field["type"].asText());assertTrue(field["attrs"]["clearable"].asBoolean())
            assertEquals(compare,config["conditions"]["items"].single{it["key"].asText()==key}["compare"].asInt())
        }
        assertEquals(listOf("true","false"),forms.single{it["model"].asText()=="isReferral"}["options"].map{it["value"].asText()})
    }
}
