package com.zz.platform.sd.hr.security

/** Menu capabilities also work with tenant-defined roles; no employee/job scope is required. */
object HrPermissionPolicy {
    fun allows(role:String,menu:String,button:String):Boolean = when(role) {
        HrAccess.RECRUITER -> menu in setOf("jobList","mailCaptureList","applicationList","interviewList","appointmentList","evaluationList","interviewerList","meetingList") ||
            menu=="offerList" && button in setOf("save","send","submitApproval","prepareAttachment","recordResponse","revoke","reopen","cancelAcceptance","exitToInterview") ||
            menu=="recruitmentConfig" && button in setOf("search","detail","savePolicy","publishPolicy")
        HrAccess.APPROVER -> menu in setOf("applicationList","interviewList","evaluationList") && button=="decide"
        HrAccess.SETTINGS -> menu in setOf("smsSettings","companyProfile","jobCategoryList","agentList","llmModelList","integrationSettings","mailConnectionList") ||
            menu=="recruitmentConfig" && button in setOf("search","detail","saveNotice","publishNotice","status") ||
            menu=="offerList" && button in setOf("templates","templateDetail","saveTemplate","setTemplateStatus")
        HrAccess.OPERATOR -> menu in setOf("notificationList","privacyRequestList") ||
            menu=="recruitmentConfig" && button in setOf("privacyRequests","respondPrivacy")
        else -> false
    }
}
