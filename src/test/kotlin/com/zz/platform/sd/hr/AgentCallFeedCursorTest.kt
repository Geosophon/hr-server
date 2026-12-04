package com.zz.platform.sd.hr

import com.zz.platform.sd.hr.ai.AgentCallFeedCursor
import com.zz.platform.sd.hr.recruitment.ResumeParseTrace
import kotlin.test.*

class AgentCallFeedCursorTest {
    @Test fun `late observers replay once and replace extended frames without duplicating unicode text`() {
        val cursor=AgentCallFeedCursor()
        fun snapshot(text:String,state:String="running")=mapOf("calls" to listOf(mapOf("id" to "1","state" to state,"outputText" to text,"streamEvents" to listOf(mapOf("sequence" to 1,"type" to "content","text" to text)))))
        val first=cursor.events(snapshot("合成"));assertEquals(true,first.last()["reset"])
        assertEquals(1,cursor.events(snapshot("合成")).size)
        val extended=cursor.events(snapshot("合成输出")).last();assertEquals(false,extended["reset"])
        val delta=extended["call"] as Map<*,*>;assertFalse(delta.containsKey("outputText"));assertEquals("合成输出",((delta["streamEvents"] as List<*>).single() as Map<*,*>)["text"])
        val terminal=cursor.events(snapshot("合成输出","succeeded")).last()["call"] as Map<*,*>;assertEquals("succeeded",terminal["state"]);assertEquals("合成输出",terminal["outputText"])
        cursor.events(mapOf("calls" to emptyList<Any>()));assertEquals(true,cursor.events(snapshot("合成输出","succeeded")).last()["reset"])
    }
    @Test fun `resume phases do not create a second copy of model output or credentials`() {
        val trace=ResumeParseTrace(2,1);trace.metadata(mapOf("phase" to "calling","content" to "output belongs to call ledger","reasoning" to "provider text","credentialRef" to "private"))
        assertFalse(trace.snapshot().keys.any{it in setOf("content","reasoning","credentialRef")});assertEquals("calling",trace.snapshot()["phase"])
    }
}
