package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.offer.OfferRules
import java.time.LocalDateTime
import kotlin.test.*

class OfferRulesTest {
    @Test fun `money stays decimal and rejects coercion and unsafe ranges`() {
        assertEquals("15000.1",OfferRules.amount("15000.10"))
        for(value in listOf("0","-1","1e4","NaN","123.456","10000000000","15K",""))assertFailsWith<ZZException>{OfferRules.amount(value)}
    }
    @Test fun `template variables are bounded and never evaluated as HTML or code`() {
        assertEquals("您好，合成姓名。",OfferRules.render("您好，{{ candidateName }}。",mapOf("candidateName" to "合成姓名"),true))
        assertEquals("<script>alert(1)</script>",OfferRules.render("<script>alert(1)</script>",emptyMap(),true))
        for(content in listOf("{{secret}}","{{company","{{nested.name}}","{{}}"))assertFailsWith<ZZException>{OfferRules.template(content)}
        assertFailsWith<ZZException>{OfferRules.render("{{salary}}",emptyMap(),true)}
        assertEquals("〔薪资〕",OfferRules.render("{{salary}}",emptyMap(),false))
    }
    @Test fun `deadline is strict at cutoff even before a worker persists expiry`() {
        val cutoff=LocalDateTime.of(2026,10,14,0,0)
        OfferRules.responseAllowed("sent",cutoff.toString()+"Z",cutoff.minusNanos(1))
        assertEquals("expired",OfferRules.effective("sent",cutoff.toString()+"Z",cutoff))
        assertFailsWith<ZZException>{OfferRules.responseAllowed("sent",cutoff.toString()+"Z",cutoff)}
        for(state in listOf("accepted","declined","revoked","draft"))assertFailsWith<ZZException>{OfferRules.responseAllowed(state,cutoff.toString()+"Z",cutoff.minusSeconds(1))}
    }
    @Test fun `draft can be incomplete but publication requires explicit terms and future dates`() {
        val now=LocalDateTime.of(2026,10,13,12,0)
        assertEquals("",OfferRules.data(emptyMap())["salary"])
        val values=mapOf<String,Any?>("company" to "合成公司","department" to "合成部门","position" to "合成岗位","location" to "合成地点","salary" to "15000.00","currency" to "CNY","salaryPeriod" to "monthly","startDate" to "2026-11-01","expiresAt" to "2026-10-15T12:00:00Z","contactName" to "合成HR","contactPhone" to "19900000001","body" to "{{company}}邀请{{candidateName}}")
        assertEquals("15000",OfferRules.data(values,true,now)["salary"])
        assertFailsWith<ZZException>{OfferRules.data(values+("expiresAt" to now.toString()+"Z"),true,now)}
        assertFailsWith<ZZException>{OfferRules.data(values+("startDate" to "2026-10-12"),true,now)}
        assertFailsWith<ZZException>{OfferRules.data(values+("currency" to "元"),true,now)}
        assertFailsWith<ZZException>{OfferRules.data(values+("internalNote" to "不能写进候选人内容"),true,now)}
    }
}
