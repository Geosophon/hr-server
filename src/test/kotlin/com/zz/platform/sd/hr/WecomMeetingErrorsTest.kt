package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.recruitment.MeetingRejected
import com.zz.platform.sd.hr.recruitment.WecomMeetingErrors
import kotlin.test.*

class WecomMeetingErrorsTest {
    @Test fun `administrator attendance diagnosis follows provider explanation rather than error code`() {
        val reason=WecomMeetingErrors.reason("admin_userid must in attendees, hint: [synthetic-request-id]")
        for(code in listOf("400233","999999")) {
            val message=MeetingRejected(code,reason).message.orEmpty()
            assertTrue(message.contains("企微说明：admin_userid must in attendees"))
            assertTrue(message.contains("会议管理员必须包含在参会人列表中"))
            assertTrue(message.contains("attendees.userid"))
            assertFalse(message.contains("不能仅凭错误码判断"))
        }
        assertFalse(MeetingRejected("400233","different provider explanation").message.orEmpty().contains("会议管理员必须包含"))
    }
    @Test fun `unsupported code preserves explanation without inventing a permission or account diagnosis`() {
        val error=MeetingRejected("400233",WecomMeetingErrors.reason("synthetic provider explanation, hint: [synthetic-request-id], from ip: 192.0.2.5, more info at https://example.invalid"))
        assertEquals("400233",error.providerCode)
        assertTrue(error.message.orEmpty().contains("企微说明：synthetic provider explanation"))
        assertTrue(error.message.orEmpty().contains("不能仅凭错误码判断"))
        for(hidden in listOf("synthetic-request-id","192.0.2.5","example.invalid"))assertFalse(error.message.orEmpty().contains(hidden))
    }
    @Test fun `diagnostic summary removes credential member IP URL and email values`() {
        val examples=mapOf(
            "invalid member SYNTHETIC_MEMBER" to "SYNTHETIC_MEMBER",
            "token=SYNTHETIC_TOKEN" to "SYNTHETIC_TOKEN",
            "user_id=SYNTHETIC_OTHER" to "SYNTHETIC_OTHER",
            "admin_userid=SYNTHETIC_ADMIN" to "SYNTHETIC_ADMIN",
            "corp_id=SYNTHETIC_CORP" to "SYNTHETIC_CORP",
            "secret=SYNTHETIC_SECRET" to "SYNTHETIC_SECRET",
            "\"corp_id\":\"SYNTHETIC_QUOTED\"" to "SYNTHETIC_QUOTED",
            "https://example.invalid/x" to "example.invalid",
            "a@example.invalid" to "example.invalid",
            "192.0.2.1" to "192.0.2.1",
            "2001:db8::1" to "2001:db8::1",
            "13800000000" to "13800000000",
            "invalid\nmember" to "\n"
        )
        examples.forEach { (input,hidden)->
            assertFalse(WecomMeetingErrors.reason(input,listOf("SYNTHETIC_MEMBER")).contains(hidden),hidden)
        }
    }
    @Test fun `missing description remains explicit and long values are bounded`() {
        assertTrue(MeetingRejected("400233").message.orEmpty().contains("未取得具体返回说明"))
        assertTrue(MeetingRejected("48002").message.orEmpty().contains("会议API可调用应用"))
        assertTrue(MeetingRejected("400034","invalid meeting_start").message.orEmpty().contains("会议开始时间"))
        assertTrue(WecomMeetingErrors.reason("short words ".repeat(100)).length<=200)
        assertFalse(WecomMeetingErrors.reason("a".repeat(128)).contains("a".repeat(128)))
    }
}
