package com.zz.platform.sd.hr

import com.sun.net.httpserver.HttpServer
import com.zz.platform.sd.hr.ai.*
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class LlmStreamInputTest {
    private fun stream(idleMillis:Long,totalMillis:Long,produce:(OutputStream)->Unit,consume:(LlmStreamInput)->Unit) {
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        val workers=Executors.newCachedThreadPool();val timers=Executors.newScheduledThreadPool(2)
        server.executor=workers
        server.createContext("/stream"){exchange->try {
            exchange.responseHeaders.add("Content-Type","text/event-stream");exchange.sendResponseHeaders(200,0)
            exchange.responseBody.use{produce(it)}
        }catch(_:java.io.IOException){/* Expected when a deadline closes the client. */}finally{exchange.close()}}
        server.start()
        try {
            HttpClient.newHttpClient().use{client->
                val response=client.send(HttpRequest.newBuilder(URI("http://127.0.0.1:${server.address.port}/stream")).timeout(Duration.ofSeconds(5)).build(),HttpResponse.BodyHandlers.ofInputStream())
                LlmStreamInput(response.body(),timers,Duration.ofMillis(idleMillis),Duration.ofMillis(totalMillis)).use{consume(it)}
            }
        } finally {
            server.stop(0);timers.shutdownNow();workers.shutdownNow();workers.awaitTermination(5,TimeUnit.SECONDS)
        }
    }
    private fun write(out:OutputStream,text:String){out.write(text.toByteArray());out.flush()}
    private val chunk="data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"x\"}}]}\n\n"
    @Test fun `healthy SSE output can continue beyond one model timeout window`() {
        val received=StringBuilder()
        stream(400,5000,{out->
            repeat(10){write(out,chunk);Thread.sleep(80)}
            write(out,"data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
        }){input->
            val result=OpenAiSse.consume(input,{if(it["type"]=="content")received.append(it["text"])})
            assertEquals(false,result["truncated"])
        }
        assertEquals("x".repeat(10),received.toString())
    }
    @Test fun `stalled SSE stream times out and preserves its already received content`() {
        val received=StringBuilder()
        stream(150,3000,{out->write(out,chunk);Thread.sleep(1500)}){input->
            val error=assertFailsWith<LlmStreamTimeoutException>{OpenAiSse.consume(input,{if(it["type"]=="content")received.append(it["text"])})}
            assertEquals("模型流式输出长时间未响应",error.message)
            assertEquals("timeout",AgentQueueRules.outcome(error))
        }
        assertEquals("x",received.toString())
    }
    @Test fun `SSE heartbeats refresh idle time but never extend the total deadline`() {
        stream(400,650,{out->repeat(30){write(out,": heartbeat\n\n");Thread.sleep(80)}}){input->
            val error=assertFailsWith<LlmStreamTimeoutException>{OpenAiSse.consume(input,{})}
            assertEquals("模型流式输出超过总时长上限",error.message)
        }
    }
    @Test fun `capacity and queue leases cover header wait and full streaming budget`() {
        for(seconds in listOf(5,45,120)){
            val model=mapOf<String,Any?>("timeoutSeconds" to seconds)
            assertEquals(seconds,LlmTimeouts.responseSeconds(model))
            assertTrue(LlmTimeouts.leaseSeconds(model)>seconds+LlmTimeouts.MAX_STREAM_SECONDS)
        }
        assertEquals(45,LlmTimeouts.responseSeconds(emptyMap()))
    }
}
