package com.zz.platform.sd.hr

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.zz.platform.sd.hr.logging.TransactionLogFilter
import kotlin.test.Test
import kotlin.test.assertEquals

class TransactionLogFilterTest {
    @Test
    fun `only transaction start and commit info messages are suppressed`() {
        val context = LoggerContext()
        try {
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME).apply {
                level = Level.INFO
                addAppender(appender)
            }
            context.addTurboFilter(TransactionLogFilter().apply {
                this.context = context
                start()
            })

            val transaction = context.getLogger("com.zz.platform.db.transaction")
            transaction.info("开启事务: {}", "org.anyline.data.transaction.init.DefaultTransactionState@45c115f")
            transaction.info("提交事务: org.anyline.data.transaction.init.DefaultTransactionState@45c115f")
            transaction.info("回滚事务: state")
            transaction.info("其他事务信息")
            transaction.warn("开启事务: warning")
            transaction.error("提交事务: error")
            context.getLogger("com.zz.platform.sd.hr.ai.AgentQueueService").info("开启事务: other logger")

            assertEquals(
                listOf("回滚事务: state", "其他事务信息", "开启事务: warning", "提交事务: error", "开启事务: other logger"),
                appender.list.map { it.formattedMessage }
            )
        } finally {
            context.stop()
        }
    }
}
