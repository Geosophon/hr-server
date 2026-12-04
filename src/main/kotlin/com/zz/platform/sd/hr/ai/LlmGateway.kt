package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules
import com.zz.platform.sd.hr.recruitment.ProviderHttp
import org.noear.solon.Solon
import org.noear.solon.annotation.Component
import org.noear.solon.annotation.Destroy
import java.net.URI
import java.net.InetAddress
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.io.InputStream

@Component
class LlmGateway(private val secrets:LlmSecrets,private val capacity:AgentCapacityService){
    private val client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()
    private val reserved=ThreadLocal.withInitial{false}
    private val timers=Executors.newScheduledThreadPool(2){r->Thread(r,"hr-debug-stream-deadline").apply{isDaemon=true}}
    @Destroy fun close(){timers.shutdownNow();client.close()}
    fun endpoint(model:Map<String,Any?>):URI {
        val base=LlmRules.baseUrl(model["baseUrl"].toString())
        val allow=Solon.cfg().get("hr.llm.allowed-hosts").orEmpty().split(',').map{it.trim().lowercase()}.filter{it.isNotEmpty()}.toSet()
        if(base.host.lowercase() !in allow)JobRules.fail("该模型服务主机未列入服务端允许列表",503)
        if(base.host in setOf("169.254.169.254","metadata.google.internal"))JobRules.fail("此地址不能用作模型服务",503)
        if(base.scheme=="http" && !Solon.cfg().getBool("hr.llm.allow-internal-http",false))JobRules.fail("模型服务需要HTTPS，内网HTTP须明确配置",503)
        return URI(base.toString()+"/chat/completions")
    }
    fun execute(model:Map<String,Any?>,instructions:String,input:Map<String,Any?>,pdf:LlmRules.PdfInput?=null,images:List<LlmRules.ImageInput> = emptyList()):Map<String,Any?> {
        return send(model,LlmRules.request(model,instructions,input,pdf,images),false)
    }
    fun preview(model:Map<String,Any?>,instructions:String,text:String,history:List<Map<String,String>>,pdf:LlmRules.PdfInput?=null,images:List<LlmRules.ImageInput> = emptyList()):Map<String,Any?> {
        return send(model,LlmRules.previewRequest(model,instructions,text,history,pdf,images),true)
    }
    private fun send(model:Map<String,Any?>,body:Map<String,Any?>,preview:Boolean):Map<String,Any?> {
        return exchange(model,body){response,seconds,start->
            val raw=ProviderHttp.json(response,1024*1024,seconds.toLong(),preview)
            val report:Any=if(preview)LlmRules.responseText(raw,true)else LlmRules.content(raw)
            val usage=(raw["usage"] as? Map<*,*>)?.filter{(k,v)->k in setOf("prompt_tokens","completion_tokens","total_tokens")&&v is Number}.orEmpty()
            val truncated=(((raw["choices"] as? List<*>)?.firstOrNull() as? Map<*,*>)?.get("finish_reason")=="length")
            val result=mapOf("output" to report,"providerReference" to raw["id"]?.toString()?.take(200),"usage" to usage,"latencyMs" to (System.nanoTime()-start)/1000000,"truncated" to truncated)
            if(preview)result+mapOf("reasoning" to LlmRules.reasoning(raw))else result
        }
    }
    fun previewStream(model:Map<String,Any?>,instructions:String,text:String,history:List<Map<String,String>>,pdf:LlmRules.PdfInput?,images:List<LlmRules.ImageInput>,emit:(Map<String,Any?>)->Unit,cancelled:()->Boolean = {false}) {
        val body=LlmRules.previewRequest(model,instructions,text,history,pdf,images)+mapOf("stream" to true,"stream_options" to mapOf("include_usage" to true))
        emit(stream(model,body,emit,cancelled)+mapOf("type" to "done"))
    }
    fun executeStream(model:Map<String,Any?>,instructions:String,input:Map<String,Any?>,pdf:LlmRules.PdfInput?,images:List<LlmRules.ImageInput>,emit:(Map<String,Any?>)->Unit):Map<String,Any?> {
        val content=StringBuilder()
        val body=LlmRules.request(model,instructions,input,pdf,images)+mapOf("stream" to true,"stream_options" to mapOf("include_usage" to true))
        val result=stream(model,body,{event->if(event["type"]=="content")content.append(event["text"]);emit(event)},{false})
        emit(result+("type" to "metadata"))
        emit(result+("type" to "done"))
        val output=LlmRules.content(mapOf("choices" to listOf(mapOf("finish_reason" to if(result["truncated"]==true)"length"else"stop","message" to mapOf("content" to content.toString())))))
        return result+("output" to output)
    }
    /** Only the durable queue enters this scope after acquiring both database capacities. */
    fun executeQueued(model:Map<String,Any?>,body:Map<String,Any?>,preview:Boolean,emit:(Map<String,Any?>)->Unit,cancelled:()->Boolean):Map<String,Any?> {
        val content=StringBuilder();val reasoning=StringBuilder()
        reserved.set(true)
        try {
            val result=stream(model,body+mapOf("stream" to true,"stream_options" to mapOf("include_usage" to true)),{event->
                if(event["type"]=="content")content.append(event["text"])
                if(event["type"]=="reasoning")reasoning.append(event["text"])
                emit(event)
            },cancelled)
            val output:Any=if(preview)content.toString()else LlmRules.content(mapOf("choices" to listOf(mapOf("finish_reason" to if(result["truncated"]==true)"length"else"stop","message" to mapOf("content" to content.toString())))))
            return result+mapOf("output" to output,"reasoning" to reasoning.toString())
        }finally{reserved.remove()}
    }
    private fun stream(model:Map<String,Any?>,body:Map<String,Any?>,emit:(Map<String,Any?>)->Unit,cancelled:()->Boolean):Map<String,Any?> =
        exchange(model,body,cancelled){response,seconds,start->
            if(response.statusCode() !in 200..299)ProviderHttp.json(response,1024*1024,seconds.toLong(),true)
            if(!response.headers().firstValue("Content-Type").orElse("").lowercase().contains("text/event-stream"))JobRules.fail("模型没有返回SSE流，请确认兼容接口支持stream=true",502)
            val cancellation=timers.scheduleAtFixedRate({if(cancelled())response.body().close()},100,100,TimeUnit.MILLISECONDS)
            try{LlmStreamInput(response.body(),timers,Duration.ofSeconds(seconds.toLong()),Duration.ofSeconds(LlmTimeouts.MAX_STREAM_SECONDS.toLong())).use{input->
                OpenAiSse.consume(input,emit,cancelled)+mapOf("latencyMs" to (System.nanoTime()-start)/1000000)}}
            finally{cancellation.cancel(false)}
        }
    private fun <T> exchange(model:Map<String,Any?>,body:Map<String,Any?>,cancelled:(()->Boolean)?=null,handle:(HttpResponse<InputStream>,Int,Long)->T):T {
        val uri=endpoint(model)
        // Resolve only outside database transactions. Approved intranet services remain supported.
        val addresses=InetAddress.getAllByName(uri.host)
        if(addresses.any{it.isAnyLocalAddress||it.isLinkLocalAddress||it.isMulticastAddress})JobRules.fail("此网络地址不能用作模型服务",503)
        val loopback=addresses.any{it.isLoopbackAddress}
        if(loopback && !(Solon.cfg().getBool("hr.llm.allow-loopback-test",false) && Solon.cfg().get("solon.env") in setOf("dev","test")))JobRules.fail("回环模型地址仅供明确开启的合成联调",503)
        if(uri.scheme=="http" && addresses.any{!it.isSiteLocalAddress&&!it.isLoopbackAddress})JobRules.fail("HTTP模型地址仅允许受控内网服务",503)
        val key=secrets.get(model["credentialRef"]?.toString())
        val authentication=model["authentication"]?.toString()?:"bearer"
        if(authentication !in setOf("bearer","none"))JobRules.fail("模型鉴权类型无效",503)
        if(authentication=="bearer" && key.isNullOrBlank())JobRules.fail(if(model["credentialRef"]?.toString().isNullOrBlank())"模型服务尚未配置密钥"else"模型密钥引用对应的数据库加密记录不存在，请先完成密钥迁移",503)
        fun perform():T {
            val seconds=LlmTimeouts.responseSeconds(model)
            val builder=HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(seconds.toLong())).header("Content-Type","application/json")
            if(authentication=="bearer")builder.header("Authorization","Bearer $key")
            val start=System.nanoTime()
            val request=builder.POST(HttpRequest.BodyPublishers.ofString(LlmRules.json.writeValueAsString(body))).build()
            val response=if(cancelled==null)client.send(request,HttpResponse.BodyHandlers.ofInputStream())else{
                val pending=client.sendAsync(request,HttpResponse.BodyHandlers.ofInputStream())
                val stop=timers.scheduleAtFixedRate({if(cancelled())pending.cancel(true)},100,100,TimeUnit.MILLISECONDS)
                try{pending.get(seconds.toLong()+1,TimeUnit.SECONDS)}catch(e:java.util.concurrent.ExecutionException){throw (e.cause as? Exception?:e)}finally{stop.cancel(false);if(!pending.isDone)pending.cancel(true)}}
            return response.body().use{handle(response,seconds,start)}
        }
        return if(reserved.get())perform()else capacity.probe(model,::perform)
    }
}
