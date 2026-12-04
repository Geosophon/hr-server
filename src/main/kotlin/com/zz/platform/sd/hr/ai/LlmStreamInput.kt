package com.zz.platform.sd.hr.ai

import java.io.InputStream
import java.net.http.HttpTimeoutException
import java.time.Duration
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal class LlmStreamTimeoutException(message:String):HttpTimeoutException(message)

/** Network bytes, including SSE heartbeats, reset idle time; total time never resets. */
internal class LlmStreamInput(private val source:InputStream,timers:ScheduledExecutorService,idle:Duration,total:Duration):InputStream() {
    private val started=System.nanoTime()
    private val lastRead=AtomicLong(started)
    private val failure=AtomicReference<String?>()
    private val idleNanos=idle.toNanos()
    private val totalNanos=total.toNanos()
    private val watchdog=timers.scheduleAtFixedRate({checkDeadline()},
        interval(idle,total),interval(idle,total),TimeUnit.MILLISECONDS)

    private fun checkDeadline() {
        val now=System.nanoTime()
        val reason=when {
            now-started>=totalNanos->"模型流式输出超过总时长上限"
            now-lastRead.get()>=idleNanos->"模型流式输出长时间未响应"
            else->null
        }
        if(reason!=null&&failure.compareAndSet(null,reason))try{source.close()}catch(_:java.io.IOException){}
    }
    private fun readFromSource(read:()->Int):Int {
        checkDeadline()
        failure.get()?.let{throw LlmStreamTimeoutException(it)}
        val result=try{read()}catch(e:Exception){failure.get()?.let{throw LlmStreamTimeoutException(it)};throw e}
        checkDeadline()
        failure.get()?.let{throw LlmStreamTimeoutException(it)}
        return result
    }
    override fun read():Int = readFromSource{source.read()}.also{if(it>=0)lastRead.set(System.nanoTime())}
    override fun read(bytes:ByteArray,offset:Int,length:Int):Int = readFromSource{source.read(bytes,offset,length)}.also{if(it>0)lastRead.set(System.nanoTime())}
    override fun close(){watchdog.cancel(false);source.close()}
    companion object {
        private fun interval(idle:Duration,total:Duration)=minOf(1000L,idle.toMillis()/4,total.toMillis()/4).coerceAtLeast(1)
    }
}
