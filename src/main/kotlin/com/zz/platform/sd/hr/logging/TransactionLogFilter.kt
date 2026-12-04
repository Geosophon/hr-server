package com.zz.platform.sd.hr.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.turbo.TurboFilter
import ch.qos.logback.core.spi.FilterReply
import org.noear.solon.annotation.Component
import org.noear.solon.annotation.Init
import org.slf4j.LoggerFactory
import org.slf4j.Marker

/** Suppress only the repetitive transaction start/commit messages. */
@Component
class TransactionLogFilter : TurboFilter() {
    @Init
    fun install() {
        val loggerContext = LoggerFactory.getILoggerFactory() as LoggerContext
        context = loggerContext
        start()
        loggerContext.addTurboFilter(this)
    }

    override fun decide(
        marker: Marker?,
        logger: Logger?,
        level: Level?,
        format: String?,
        params: Array<out Any?>?,
        throwable: Throwable?
    ): FilterReply {
        if (logger?.name == "com.zz.platform.db.transaction" && level == Level.INFO &&
            (format?.startsWith("开启事务: ") == true || format?.startsWith("提交事务: ") == true)
        ) {
            return FilterReply.DENY
        }
        return FilterReply.NEUTRAL
    }
}
