package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.ApplicationReferral
import kotlin.test.*

class ApplicationReferralTest {
    @Test fun `staff editing is mapped only to application management permission`() {
        val mapping=javaClass.getResourceAsStream("/mappings/hr/hr-qw.yml")!!.bufferedReader().use{org.yaml.snakeyaml.Yaml().load<Map<String,Any?>>(it)}
        val bound=mapping.filterValues{config->(config as? Map<*,*>)?.get("datasets").let{it as? List<*>}?.any{(it as? Map<*,*>)?.containsKey("recruitment.saveReferral")==true}==true}.keys
        assertEquals(setOf("applicationList.audit"),bound)
    }
    @Test fun `legacy and disabled referrals do not retain a referrer`() {
        val expected=mapOf("isReferral" to false,"referrerName" to "")
        assertEquals(expected,ApplicationReferral.fields(emptyMap()))
        assertEquals(expected,ApplicationReferral.fields(mapOf("isReferral" to false,"referrerName" to "旧推荐人")))
    }
    @Test fun `referrals require a bounded name and a boolean switch`() {
        assertEquals(mapOf("isReferral" to true,"referrerName" to "张三"),ApplicationReferral.fields(mapOf("isReferral" to true,"referrerName" to " 张三 ")))
        for(input in listOf(mapOf("isReferral" to true),mapOf("isReferral" to true,"referrerName" to "  "),mapOf("isReferral" to "true"),mapOf("isReferral" to true,"referrerName" to "名".repeat(81)),mapOf("isReferral" to true,"referrerName" to 123))){
            assertEquals(400,assertFailsWith<ZZException>{ApplicationReferral.fields(input)}.code)
        }
    }
}
