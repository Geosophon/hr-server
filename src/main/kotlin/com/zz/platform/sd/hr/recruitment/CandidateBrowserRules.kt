package com.zz.platform.sd.hr.recruitment

import java.net.URI

/** A separate identity for local browser testing; never substitutes for a WeChat identity. */
object CandidateBrowserRules {
    const val PROVIDER="dev_browser"
    const val OPENID="test"
    const val APPID="local_browser_test"
    fun allowed(environment:String?,enabled:Boolean,origin:String?,remoteIp:String?,userAgent:String?):Boolean {
        if(!enabled||environment !in setOf("dev","test")||remoteIp !in setOf("127.0.0.1","::1","0:0:0:0:0:0:0:1")||userAgent.orEmpty().contains("MicroMessenger",true))return false
        val uri=try{URI(origin.orEmpty())}catch(e:Exception){return false}
        return uri.scheme=="http"&&uri.host in setOf("localhost","127.0.0.1")&&uri.userInfo==null&&uri.rawQuery==null&&uri.rawFragment==null&&uri.path.isNullOrEmpty()
    }
}
