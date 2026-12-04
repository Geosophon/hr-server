package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.security.DatabaseRequestReadiness
import com.zz.platform.sd.hr.security.DatabaseStartupGuard
import com.zz.platform.sd.hr.security.EntryGuard
import org.noear.solon.SolonApp
import org.noear.solon.annotation.Component
import org.noear.solon.core.event.AppLoadEndEvent
import org.noear.solon.core.event.EventListenPipeline
import org.noear.solon.core.event.EventListener
import org.noear.solon.core.handle.ContextEmpty
import org.noear.solon.core.route.RouterInterceptorChain
import org.noear.solon.core.util.MultiMap
import kotlin.test.*

class DatabaseRequestStartupTest {
    private class BareApp : SolonApp(DatabaseRequestStartupTest::class.java, MultiMap<String>())

    @Test fun `candidate and signed worker requests wait until Anyline initialization completes`() = fixture { app, pipeline, readiness, guard ->
        var requests = 0
        val downstream = RouterInterceptorChain { _, _ -> requests++ }
        fun assertStarting() {
            assertFalse(readiness.ready)
            for (path in listOf("/hr/h5/candidateRtc/joinToken", "/rtc/internal/claim", "/hr/qw/appointmentList/search")) {
                val context = ContextEmpty().apply { pathNew(path) }
                guard.doIntercept(context, null, downstream)
                assertEquals(503, context.status())
                assertEquals("2", context.headerOfResponse("Retry-After"))
                assertEquals("no-store", context.headerOfResponse("Cache-Control"))
            }
            assertEquals(0, requests, "Authentication and SQL must not run during startup")
        }
        assertStarting()
        // Subscribe the simulated database initializer after the readiness bean.
        val initializer = object : EventListener<AppLoadEndEvent> {
            override fun onEvent(event: AppLoadEndEvent) { assertStarting() }
        }
        pipeline.add(0, initializer)
        try {
            pipeline.onEvent(AppLoadEndEvent(app))
            assertTrue(readiness.ready)
            guard.doIntercept(ContextEmpty(), null, downstream)
            assertEquals(1, requests)
            assertTrue(DatabaseStartupGuard::class.java.getAnnotation(Component::class.java).index < EntryGuard::class.java.getAnnotation(Component::class.java).index)
        } finally { pipeline.remove(initializer) }
    }

    @Test fun `failed initialization never opens requests`() = fixture { app, pipeline, readiness, guard ->
        val initializer = object : EventListener<AppLoadEndEvent> {
            override fun onEvent(event: AppLoadEndEvent) { throw IllegalStateException("synthetic initialization failure") }
        }
        pipeline.add(0, initializer)
        try {
            assertFailsWith<IllegalStateException> { pipeline.onEvent(AppLoadEndEvent(app)) }
            assertFalse(readiness.ready)
            val context = ContextEmpty()
            guard.doIntercept(context, null, RouterInterceptorChain { _, _ -> fail("Startup failure must stay closed") })
            assertEquals(503, context.status())
        } finally { pipeline.remove(initializer) }
    }

    @Test fun `ready requests retain downstream authentication failures`() = fixture { app, pipeline, _, guard ->
        pipeline.onEvent(AppLoadEndEvent(app))
        val denied = ZZException(401, "synthetic authentication required")
        assertSame(denied, assertFailsWith<ZZException> {
            guard.doIntercept(ContextEmpty(), null, RouterInterceptorChain { _, _ -> throw denied })
        })
    }

    private fun fixture(check: (SolonApp, EventListenPipeline<AppLoadEndEvent>, DatabaseRequestReadiness, DatabaseStartupGuard) -> Unit) {
        val app = BareApp()
        val readiness = DatabaseRequestReadiness()
        // Use Solon's actual ordered pipeline, isolated from other tests' global listeners.
        val pipeline = EventListenPipeline<AppLoadEndEvent>()
        pipeline.add(DatabaseRequestReadiness::class.java.getAnnotation(Component::class.java).index, readiness)
        check(app, pipeline, readiness, DatabaseStartupGuard(readiness))
    }
}
