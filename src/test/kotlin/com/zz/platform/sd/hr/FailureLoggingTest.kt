package com.zz.platform.sd.hr

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.PatternLayout
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.core.interceptor.PlatformInterceptor
import com.zz.platform.sd.hr.logging.FailureLog
import com.zz.platform.sd.hr.logging.RequestFailureLogging
import org.noear.solon.annotation.Component
import org.noear.solon.core.handle.ContextEmpty
import org.noear.solon.core.handle.Handler
import org.noear.solon.core.exception.StatusException
import org.noear.solon.core.route.RouterInterceptor
import org.noear.solon.core.route.RouterInterceptorChain
import org.noear.solon.core.route.RouterInterceptorChainImpl
import org.noear.solon.core.util.RankEntity
import org.slf4j.LoggerFactory
import java.sql.SQLException
import kotlin.test.*

class FailureLoggingTest {
    private fun capture(block: (List<ILoggingEvent>, (ILoggingEvent) -> String) -> Unit) {
        val logger = LoggerFactory.getLogger(FailureLog::class.java) as Logger
        val previousLevel = logger.level
        val previousAdditive = logger.isAdditive
        val context = LoggerFactory.getILoggerFactory() as LoggerContext
        val appender = ListAppender<ILoggingEvent>().apply { this.context = context; start() }
        val layout = PatternLayout().apply { this.context = context; pattern = "%msg%n%ex"; start() }
        try {
            logger.level = Level.ALL
            logger.isAdditive = false
            logger.addAppender(appender)
            block(appender.list) { layout.doLayout(it) }
        } finally {
            logger.detachAppender(appender)
            logger.level = previousLevel
            logger.isAdditive = previousAdditive
            appender.stop()
            layout.stop()
        }
    }

    @Test fun `rendered logs retain root types SQL codes and locations without secret messages`() = capture { events, render ->
        val root = SQLException("password=synthetic-secret; select 'resume private text'", "23505", 17)
        root.stackTrace = arrayOf(StackTraceElement("example.Repository", "save", "Repository.kt", 42))
        val failure = ZZException(500, "access_token=synthetic-token", root)
        failure.addSuppressed(IllegalStateException("private mail body"))
        FailureLog.error("database.transaction.failed", failure, "taskId" to 123)

        val output = render(events.single())
        assertEquals(Level.ERROR, events.single().level)
        for (expected in listOf("taskId=123", "ZZException code=500", "java.sql.SQLException", "sqlState=23505", "vendorCode=17", "Repository.kt:42", "Suppressed:", "IllegalStateException")) {
            assertTrue(output.contains(expected), output)
        }
        for (secret in listOf("synthetic-secret", "resume private text", "synthetic-token", "private mail body")) assertFalse(output.contains(secret), output)
        assertSame(root, failure.cause)
        assertEquals("password=synthetic-secret; select 'resume private text'", root.message)
    }

    @Test fun `safe causes stay informative when wrapped and logged again`() = capture { events, render ->
        val cause = FailureLog.safeCause(java.io.IOException("private URL with token"))
        val wrapped = ZZException(500, "操作失败", cause)
        FailureLog.error("database.transaction.failed", wrapped)
        assertTrue(render(events.single()).contains("java.io.IOException"))
        assertFalse(render(events.single()).contains("private URL"))
    }

    @Test fun `cyclic and long exception chains are bounded`() {
        val first = RuntimeException("secret first")
        val second = RuntimeException("secret second", first)
        first.initCause(second)
        first.addSuppressed(second)
        val circular = FailureLog.safeCause(first).stackTraceToString()
        assertTrue(circular.contains("exception chain truncated"))
        assertFalse(circular.contains("secret"))

        var deep: Throwable = IllegalArgumentException("secret root")
        repeat(100) { deep = RuntimeException("secret wrapper", deep) }
        val bounded = FailureLog.safeCause(deep)
        assertTrue(generateSequence(bounded) { it.cause }.count() <= 33)
        assertTrue(bounded.stackTraceToString().contains("exception chain truncated"))
    }

    @Test fun `HTTP exceptions are logged before being rethrown to platform response handling`() = capture { events, render ->
        val headers = mutableMapOf<String, String>()
        val context = object : ContextEmpty() {
            override fun headerSet(key: String, value: String) { headers[key] = value }
        }
        context.pathNew("/callback?code=synthetic-oauth-secret")
        val original = IllegalStateException("synthetic-private-body")
        val caught = assertFailsWith<IllegalStateException> {
            RequestFailureLogging().doIntercept(context, null, RouterInterceptorChain { _, _ -> throw original })
        }
        assertSame(original, caught)
        val event = events.single()
        assertEquals(Level.ERROR, event.level)
        assertTrue(event.formattedMessage.contains("requestId=${headers["X-Request-ID"]}"))
        assertNotNull(headers["X-Request-ID"])
        assertFalse(render(event).contains("synthetic-oauth-secret"))
        assertFalse(render(event).contains("synthetic-private-body"))
        assertEquals(1, RequestFailureLogging::class.java.getAnnotation(Component::class.java).index)
    }

    @Test fun `expected business errors keep their identity without an error stack`() = capture { events, _ ->
        val original = ZZException(409, "版本已变化")
        val caught = assertFailsWith<ZZException> {
            RequestFailureLogging().doIntercept(ContextEmpty(), null, RouterInterceptorChain { _, _ -> throw original })
        }
        assertSame(original, caught)
        assertTrue(events.isEmpty())
        FailureLog.request("http.request.failed", StatusException("文件过大", 413))
        assertTrue(events.isEmpty())
        FailureLog.request("asset.request.failed", ZZException(503, "配置未就绪"))
        assertEquals(1, events.size)
    }

    @Test fun `ranked Solon chain logs failures even when platform interceptor consumes them`() = capture { events, render ->
        val interceptors = listOf<RouterInterceptor>(RequestFailureLogging(), PlatformInterceptor()).map {
            RankEntity(it, it.javaClass.getAnnotation(Component::class.java).index)
        }.sorted()
        assertTrue(interceptors.first().target is PlatformInterceptor)
        val handler = Handler { throw IllegalStateException("synthetic private payload") }
        // Null context avoids response rendering; the real platform dependency still consumes the error.
        RouterInterceptorChainImpl(interceptors, handler).doIntercept(null, handler)
        assertTrue(events.single().formattedMessage.startsWith("http.request.failed"))
        assertTrue(render(events.single()).contains("IllegalStateException"))
        assertFalse(render(events.single()).contains("synthetic private payload"))
    }

    @Test fun `worker warnings retain task IDs and provider failures have searchable codes`() = capture { events, render ->
        FailureLog.warn("meeting.execute.failed", java.net.http.HttpTimeoutException("private request body"), "taskId" to 42, "provider" to "wecom")
        FailureLog.state("notification.wecom.rejected", "taskId" to 43, "providerCode" to 60011)
        assertEquals(listOf(Level.WARN, Level.WARN), events.map { it.level })
        assertTrue(render(events[0]).contains("java.net.http.HttpTimeoutException"))
        assertFalse(render(events[0]).contains("private request body"))
        assertEquals("notification.wecom.rejected taskId=43 providerCode=60011", events[1].formattedMessage)
    }
}
