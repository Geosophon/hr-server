package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.ai.*
import org.noear.solon.Solon
import org.noear.solon.SolonApp
import org.noear.solon.core.event.AppLoadEndEvent
import org.noear.solon.core.event.EventBus
import org.noear.solon.core.event.EventListener
import org.noear.solon.core.util.MultiMap
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Exercise the real bean/event lifecycle without loading plugins or connecting to a database. */
class DatabaseWorkerStartupTest {
    private class BareApp : SolonApp(DatabaseWorkerStartupTest::class.java, MultiMap<String>())
    private class Runtime : Solon() {
        companion object {
            fun install(app: SolonApp?) = appSet(app)
        }
    }

    private class RecordingClock : ScheduledThreadPoolExecutor(1) {
        val schedules = mutableListOf<Pair<Long, Long>>()
        override fun scheduleWithFixedDelay(command: Runnable, initialDelay: Long, delay: Long, unit: TimeUnit): ScheduledFuture<*> {
            schedules += unit.toSeconds(initialDelay) to unit.toSeconds(delay)
            // Record scheduling without executing production SQL or queue work.
            return super.scheduleWithFixedDelay({}, 1, 1, TimeUnit.DAYS)
        }
    }

    @Test fun `agent polls wait for slow Anyline initialization regardless of listener registration order`() = fixture(true) { app, queueClock, operationClock ->
        val initializer = object : EventListener<AppLoadEndEvent> {
            override fun onEvent(event: AppLoadEndEvent) {
                assertTrue(queueClock.schedules.isEmpty())
                assertTrue(operationClock.schedules.isEmpty())
                Thread.sleep(1100) // Longer than the old one-second initial polling delay.
                assertTrue(queueClock.schedules.isEmpty())
                assertTrue(operationClock.schedules.isEmpty())
            }
        }
        // Subscribe after the worker beans; index 0 must still finish before workers start.
        app.context().onEvent(AppLoadEndEvent::class.java, initializer)
        try {
            EventBus.publish(AppLoadEndEvent(app))
            assertEquals(listOf(1L to 5L), queueClock.schedules)
            assertEquals(listOf(1L to 10L), operationClock.schedules)
        } finally {
            EventBus.unsubscribe(initializer)
        }
    }

    @Test fun `disabled agent workers stay stopped after application load`() = fixture(false) { app, queueClock, operationClock ->
        EventBus.publish(AppLoadEndEvent(app))
        assertTrue(queueClock.schedules.isEmpty())
        assertTrue(operationClock.schedules.isEmpty())
    }

    @Test fun `agent poll intervals use independent configuration overrides`() = fixture(true, mapOf(
        "hr.agent-queue.interval-seconds" to "7",
        "hr.agent-operation.interval-seconds" to "13"
    )) { app, queueClock, operationClock ->
        EventBus.publish(AppLoadEndEvent(app))
        assertEquals(listOf(1L to 7L), queueClock.schedules)
        assertEquals(listOf(1L to 13L), operationClock.schedules)
    }

    @Test fun `invalid agent poll intervals fail startup with the configuration key`() {
        for(key in listOf("hr.agent-queue.interval-seconds","hr.agent-operation.interval-seconds")) {
            for(value in listOf("0","-1","invalid","1.5","9223372036854775808")) {
                fixture(true, mapOf(key to value)) { app, _, _ ->
                    val failure=assertFailsWith<IllegalArgumentException>{EventBus.publish(AppLoadEndEvent(app))}
                    assertTrue(failure.message.orEmpty().contains(key))
                }
            }
        }
    }

    private fun fixture(enabled: Boolean, config: Map<String,String> = emptyMap(), check: (SolonApp, RecordingClock, RecordingClock) -> Unit) {
        val previous = Solon.app()
        val app = BareApp()
        Runtime.install(app)
        val queueClock = RecordingClock()
        val operationClock = RecordingClock()
        app.cfg().put("hr.agent-queue.enabled", enabled.toString())
        config.forEach{(key,value)->app.cfg().put(key,value)}
        val secrets = LlmSecrets()
        val capacity = AgentCapacityService()
        val gateway = LlmGateway(secrets, capacity)
        val context = app.context()
        context.wrapAndPut(LlmGateway::class.java, gateway)
        context.wrapAndPut(AgentCapacityService::class.java, capacity)
        val queue = context.beanMake(AgentQueueService::class.java).raw<AgentQueueService>()
        val agents = AgentService(ModelService(secrets, gateway), gateway, AgentCallService(queue), capacity, queue)
        context.wrapAndPut(AgentService::class.java, agents)
        val operations = context.beanMake(AgentOperationService::class.java).raw<AgentOperationService>()
        try {
            replaceClock(queue, "clock", queueClock)
            replaceClock(operations, "timers", operationClock)
            context.start()
            assertTrue(queueClock.schedules.isEmpty(), "Queue must not start during bean initialization")
            assertTrue(operationClock.schedules.isEmpty(), "Operations must not start during bean initialization")
            check(app, queueClock, operationClock)
        } finally {
            EventBus.unsubscribe(queue)
            EventBus.unsubscribe(operations)
            context.stop()
            queue.close()
            operations.close()
            gateway.close()
            queueClock.shutdownNow()
            operationClock.shutdownNow()
            Runtime.install(previous)
        }
    }

    private fun replaceClock(worker: Any, name: String, clock: RecordingClock) {
        worker.javaClass.getDeclaredField(name).apply { isAccessible = true }.let { field ->
            (field.get(worker) as java.util.concurrent.ScheduledExecutorService).shutdownNow()
            field.set(worker, clock)
        }
    }
}
