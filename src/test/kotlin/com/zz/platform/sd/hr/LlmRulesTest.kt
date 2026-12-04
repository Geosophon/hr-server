package com.zz.platform.sd.hr

import com.zz.platform.sd.core.exception.ZZException
import com.zz.platform.sd.hr.ai.LlmRules
import kotlin.test.*

class LlmRulesTest {
    private fun response(content:String,finish:String="stop")=mapOf<String,Any?>("choices" to listOf(mapOf("finish_reason" to finish,"message" to mapOf("content" to content))))
    @Test fun `refused truncated tool and ambiguous JSON outputs cannot become reports`() {
        assertEquals(true,LlmRules.content(response("{\"ok\":true}"))["ok"])
        for(text in listOf("{\"ok\":true}{\"ok\":false}","{\"ok\":true,\"ok\":false}","[]","not JSON"))assertFailsWith<ZZException>{LlmRules.content(response(text))}
        for(reason in listOf("length","tool_calls","content_filter",null))assertFailsWith<ZZException>{LlmRules.content(mapOf("choices" to listOf(mapOf("finish_reason" to reason,"message" to mapOf("content" to "{}"))))) }
        assertFailsWith<ZZException>{LlmRules.content(mapOf("choices" to listOf(mapOf("finish_reason" to "stop","message" to mapOf("content" to "{}","refusal" to "refused"))))) }
    }
    @Test fun `compatible parameter and address selection do not guess provider capabilities`() {
        val model=mapOf<String,Any?>("modelName" to "configured-model","outputLimitParameter" to "max_tokens","responseFormat" to "json_object")
        val request=LlmRules.request(model,"只解析合成资料",mapOf("text" to "synthetic"))
        assertEquals(4096,request["max_tokens"]);assertFalse(request.containsKey("max_completion_tokens"));assertEquals(false,request["stream"])
        assertEquals(mapOf("type" to "json_object"),request["response_format"])
        assertEquals("https://model.example.test/v1",LlmRules.baseUrl("https://model.example.test/v1/").toString())
        for(url in listOf("https://key@model.example.test/v1","https://model.example.test/v1?key=secret","https://model.example.test/v1#fragment","https://model.example.test/v1/chat/completions","file:///private/config","https://model.example.test/../v1"))assertFailsWith<ZZException>{LlmRules.baseUrl(url)}
    }
}
