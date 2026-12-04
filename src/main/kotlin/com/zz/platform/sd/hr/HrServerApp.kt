package com.zz.platform.sd.hr

import org.anyline.util.ConfigTable
import org.apache.dubbo.solon.annotation.EnableDubbo
import org.noear.solon.Solon
import org.noear.solon.annotation.Import
import org.noear.solon.annotation.SolonMain
import org.noear.solon.core.util.MultiMap
import org.noear.solon.web.cors.CrossFilter

@SolonMain
@EnableDubbo
@Import(scanPackages = ["com.zz.platform.sd", "com.zz.platform.sd.hr"])
class HrServerApp

fun main(args: Array<String>) {
    // Server-side captcha rendering must never initialize the desktop window toolkit.
    System.setProperty("java.awt.headless", "true")
    // SQL parameters can contain datasource passwords; keep request/route logs, omit values.
    ConfigTable.IS_LOG_SQL_PARAM = false
    ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR = false
    val arguments = MultiMap.from(args)
    Solon.start(HrServerApp::class.java, arguments) { app ->
        app.router().filter(
            CrossFilter().pathPatterns("/**")
                .allowedOrigins(Solon.cfg().get("hr.web.allowed-origins") ?: "http://127.0.0.1:1238,http://127.0.0.1:1239,http://localhost:1238,http://localhost:1239")
                .allowedHeaders("*")
                .allowedMethods("*")
                .allowCredentials(true)
        )
    }
    ConfigTable.IS_LOG_SQL_PARAM = false
    ConfigTable.IS_LOG_SQL_PARAM_WHEN_ERROR = false
}
