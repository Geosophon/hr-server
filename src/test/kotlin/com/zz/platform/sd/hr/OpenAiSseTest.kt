package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.OpenAiSse
import java.io.ByteArrayInputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class OpenAiSseTest {
    private fun frame(delta:String,finish:String="null")="data: {\"choices\":[{\"index\":0,\"delta\":$delta,\"finish_reason\":$finish}]}\n\n"
    @Test fun `first reasoning is delivered before provider finishes and unicode survives byte fragmentation`() {
        val input=PipedInputStream();val output=PipedOutputStream(input);val first=CountDownLatch(1);val worker=Executors.newSingleThreadExecutor();val events=mutableListOf<Map<String,Any?>>()
        val future=worker.submit{output.use{it.write(frame("{\"reasoning_content\":\"合成思考片段\"}").toByteArray());it.flush()
            assertTrue(first.await(2,TimeUnit.SECONDS),"First event must reach caller while provider remains unfinished")
            val tail=frame("{\"content\":\"合成回复\"}","\"stop\"")+"data: {\"choices\":[],\"usage\":{\"total_tokens\":10}}\n\ndata: [DONE]\n\n"
            for(byte in tail.toByteArray()){it.write(byte.toInt());it.flush()}}}
        try{val result=OpenAiSse.consume(input,{events+=it;if(it["type"]=="reasoning")first.countDown()})
            future.get(3,TimeUnit.SECONDS);assertEquals("合成思考片段",events.first()["text"]);assertEquals("合成回复",events.first{it["type"]=="content"}["text"]);assertEquals(false,result["truncated"])
        }finally{input.close();worker.shutdownNow()}
    }
    @Test fun `EOF tools missing finish and oversized frames cannot become completed replies`() {
        for(text in listOf(frame("{\"content\":\"partial\"}"),"data: [DONE]\n\n",frame("{\"tool_calls\":[{}]}")+"data: [DONE]\n\n","data: "+"x".repeat(128*1024+1)+"\n\n"))assertFailsWith<ZZException>{OpenAiSse.consume(ByteArrayInputStream(text.toByteArray()),{})}
        val truncated=OpenAiSse.consume(ByteArrayInputStream((frame("{\"content\":\"partial\"}","\"length\"")+"data: [DONE]\n\n").toByteArray()),{})
        assertEquals(true,truncated["truncated"])
        assertFailsWith<java.util.concurrent.CancellationException>{OpenAiSse.consume(ByteArrayInputStream(frame("{}").toByteArray()),{},{true})}
    }
}
