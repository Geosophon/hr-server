package com.zz.platform.sd.hr.security

object CandidateRoutes {
    val oauthPaths=setOf("wechat/callback")
    val publicPaths=setOf("hr/h5/candidateAuth/methods","hr/h5/candidateAuth/captcha","hr/h5/candidateAuth/send","hr/h5/candidateAuth/login","hr/h5/candidateAuth/wechatUrl","hr/h5/candidateAuth/policy","hr/h5/candidateAuth/session")
    val rtcMethods=setOf("prepare","status","wait","joinToken","leave","captureTasks","prepareCapture")
    val privatePaths=setOf("hr/h5/candidateAuth/logout","hr/h5/candidateAuth/acceptPolicy")+
        setOf("offerDocumentExport","offerDocumentStatus","offerDetail","offerRespond","offerDownload","claimOffline","confirmResume","timeOptions","chooseTime","parseResume","resumeParse","profile","saveProfile","resumes","saveResume","prepareUpload","download","applications","apply","detail","withdraw","available","pick","confirm","decline","notices","privacyHistory","privacyRequest","markNoticeRead").map{"hr/h5/candidatePortal/$it"}+
        rtcMethods.map{"hr/h5/candidateRtc/$it"}+
        setOf("prepare","start","heartbeat","transcript","finish","recover").map{"hr/h5/candidateInterview/$it"}
    val assetPaths=setOf("candidate-assets/upload","candidate-assets/content","candidate-assets/offer-document")
    val menus=setOf("candidateAuth","candidatePortal","candidateInterview","candidateRtc")
    fun delegated(path:String)=path in publicPaths || path in privatePaths || path in assetPaths || path in oauthPaths
}
