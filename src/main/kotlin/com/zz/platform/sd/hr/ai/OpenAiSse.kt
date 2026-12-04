package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules
import java.io.FilterInputStream
import java.io.InputStream
import java.io.InputStreamReader

/** Bounded SSE decoder; an EOF never stands in for a provider completion marker. */
object OpenAiSse {
    fun consume(input:InputStream,emit:(Map<String,Any?>)->Unit,cancelled:()->Boolean = {false}):Map<String,Any?> {
        val limited=object:FilterInputStream(input){var bytes=0L
            fun count(n:Int){if(n>0){bytes+=n;if(bytes>4*1024*1024)JobRules.fail("流式响应超过调试大小限制",502)}}
            override fun read():Int=super.read().also{if(it>=0)count(1)}
            override fun read(b:ByteArray,off:Int,len:Int):Int=`in`.read(b,off,len).also{count(it)}
        }
        val reader=InputStreamReader(limited,Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)).buffered();val line=StringBuilder();val data=StringBuilder()
        var finish:String?=null;var done=false;var contentSize=0;var reasoningSize=0;var usage:Map<*,*> = emptyMap<Any,Any>()
        fun event(){if(data.isEmpty())return;val raw=data.toString();data.setLength(0)
            if(raw=="[DONE]"){if(finish !in setOf("stop","length"))JobRules.fail("模型流结束但未确认完整回复",502);done=true;return}
            val chunk=try{LlmRules.json.readValue(raw,Map::class.java)}catch(_:Exception){JobRules.fail("模型流式数据格式无效",502)}
            if(chunk["error"]!=null)JobRules.fail("模型在流式输出中返回错误，请检查服务状态",502)
            (chunk["usage"] as? Map<*,*>)?.let{usage=it.filter{(k,v)->k in setOf("prompt_tokens","completion_tokens","total_tokens")&&v is Number};emit(mapOf("type" to "usage","usage" to usage))}
            val choices=chunk["choices"] as? List<*>?:JobRules.fail("模型流式数据缺少choices",502)
            if(choices.isEmpty())return
            if(choices.size!=1)JobRules.fail("模型流式候选数量无效",502)
            val choice=choices.single() as? Map<*,*>?:JobRules.fail("模型流式候选无效",502)
            if(choice["index"]!=null&&choice["index"].toString()!="0")JobRules.fail("模型流式候选编号无效",502)
            val delta=choice["delta"] as? Map<*,*>?:emptyMap<Any,Any>()
            if((delta["tool_calls"] as? List<*>)?.isNotEmpty()==true||delta["function_call"]!=null||delta["refusal"]?.toString()?.isNotBlank()==true)JobRules.fail("模型拒答或请求未授权工具",502)
            fun append(key:String,type:String){val value=delta[key]?:return;val text=value as? String?:JobRules.fail("模型流式文字格式无效",502)
                if(type=="reasoning"){reasoningSize+=text.length;if(reasoningSize>100000)JobRules.fail("模型思考内容超过调试上限",502)}
                else{contentSize+=text.length;if(contentSize>100000)JobRules.fail("模型回复超过调试上限",502)}
                if(text.isNotEmpty())emit(mapOf("type" to type,"text" to text))}
            append(if(delta["reasoning_content"] is String)"reasoning_content"else"reasoning","reasoning");append("content","content")
            choice["finish_reason"]?.toString()?.let{if(it !in setOf("stop","length"))JobRules.fail("模型流式回复未完整结束或需要工具处理",502);finish=it}
        }
        fun acceptLine(){val value=line.toString().removeSuffix("\r");line.setLength(0)
            if(value.isEmpty())event()else if(value.startsWith("data:")){if(data.isNotEmpty())data.append('\n');data.append(value.removePrefix("data:").removePrefix(" "));if(data.length>128*1024)JobRules.fail("模型流式帧超过上限",502)}}
        while(!done){if(cancelled())throw java.util.concurrent.CancellationException("debug stopped")
            val char=reader.read();if(char<0)break
            if(char==10)acceptLine()else{line.append(char.toChar());if(line.length>128*1024)JobRules.fail("模型流式帧超过上限",502)}}
        if(!done)JobRules.fail("模型连接提前结束，已接收内容不完整，请重试",502)
        if(contentSize==0&&reasoningSize==0)JobRules.fail("模型没有返回可展示的流式内容",502)
        return mapOf("usage" to usage,"truncated" to (finish=="length"))
    }
}
