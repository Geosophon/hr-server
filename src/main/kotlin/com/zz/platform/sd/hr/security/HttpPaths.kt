package com.zz.platform.sd.hr.security

import org.noear.solon.Solon

/** Deployment prefixes are separate from the application's business routes. */
object HttpPaths {
    val contextPath: String
        get() = Solon.cfg().get("server.context-path").orEmpty().trimEnd('/')

    fun relative(path: String, prefix: String = contextPath): String {
        val base = prefix.trimEnd('/')
        val relative = if (base.isNotEmpty() && (path == base || path.startsWith("$base/"))) {
            path.removePrefix(base)
        } else path
        return relative.trim('/')
    }
}
