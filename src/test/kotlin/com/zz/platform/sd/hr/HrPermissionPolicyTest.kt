package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.security.HrAccess
import com.zz.platform.sd.hr.security.HrPermissionPolicy
import kotlin.test.*

class HrPermissionPolicyTest {
    @Test fun `custom role menu grants cover recruitment without a job scope`() {
        for(menu in listOf("jobList","applicationList","appointmentList"))
            assertTrue(HrPermissionPolicy.allows(HrAccess.RECRUITER,menu,"search"))
        assertFalse(HrPermissionPolicy.allows(HrAccess.RECRUITER,"recruitmentAccess","save"))
        assertFalse(HrPermissionPolicy.allows(HrAccess.RECRUITER,"userList","search"))
    }
    @Test fun `settings and operational capabilities follow their menu buttons`() {
        assertTrue(HrPermissionPolicy.allows(HrAccess.SETTINGS,"agentList","save"))
        assertFalse(HrPermissionPolicy.allows(HrAccess.SETTINGS,"jobList","save"))
        assertTrue(HrPermissionPolicy.allows(HrAccess.SETTINGS,"offerList","saveTemplate"))
        assertTrue(HrPermissionPolicy.allows(HrAccess.APPROVER,"evaluationList","decide"))
        assertTrue(HrPermissionPolicy.allows(HrAccess.OPERATOR,"privacyRequestList","respondPrivacy"))
        assertFalse(HrPermissionPolicy.allows(HrAccess.OPERATOR,"recruitmentConfig","savePolicy"))
        assertTrue(HrPermissionPolicy.allows(HrAccess.APPROVER,"applicationList","decide"))
        assertFalse(HrPermissionPolicy.allows(HrAccess.APPROVER,"applicationList","save"))
    }
}
