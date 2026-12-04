package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.recruitment.MeetingPreparationRules
import kotlin.test.*

class MeetingPreparationRulesTest {
    @Test fun `disabled service reports its runtime switch before reading external configuration`() {
        var calls=0
        val result=MeetingPreparationRules.check(false){calls++;error("must not read configuration")}
        assertFalse(result.ready);assertTrue(result.context.isEmpty());assertEquals(0,calls)
        assertTrue(result.errorMessage.orEmpty().contains("HR_MEETING_ENABLED=true"))
    }
    @Test fun `ready context is preserved for the task without a blocking message`() {
        val context=mapOf("connectionId" to "synthetic","adminUserid" to "synthetic-hr")
        val result=MeetingPreparationRules.check(true){context}
        assertTrue(result.ready);assertEquals(context,result.context);assertNull(result.errorMessage)
    }
    @Test fun `connection capability and identity failures retain distinct public reasons`() {
        for(reason in listOf("请先在企微连接中启用业务 API 能力","企微应用未启用该业务能力: MEETING","员工未唯一关联有效的企业微信成员")){
            val result=MeetingPreparationRules.check(true){throw ZZException(code=503,message=reason)}
            assertFalse(result.ready);assertEquals(reason,result.errorMessage);assertTrue(result.context.isEmpty())
        }
    }
    @Test fun `unexpected configuration errors never expose provider secrets`() {
        val result=MeetingPreparationRules.check(true){error("SYNTHETIC_SECRET_MUST_NOT_APPEAR")}
        assertFalse(result.ready);assertFalse(result.errorMessage.orEmpty().contains("SYNTHETIC_SECRET"))
        assertFalse(MeetingPreparationRules.check(true){emptyMap()}.ready)
    }
}
