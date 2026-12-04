package com.zz.platform.sd.hr.recruitment

import com.zz.platform.sd.hr.logging.FailureLog

import com.zz.platform.sd.hr.job.JobRules
import java.net.http.HttpResponse
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** JDK request timeout does not bound reads after streaming headers have arrived. */
object ProviderHttp {
    private val log=io.github.oshai.kotlinlogging.KotlinLogging.logger{}
    private val deadline=Executors.newSingleThreadScheduledExecutor{r->Thread(r,"hr-provider-body-deadline").apply{isDaemon=true}}
    fun json(response:HttpResponse<InputStream>,maximum:Int,seconds:Long=20,diagnostic:Boolean=false):Map<String,Any?> {
        val body=response.body();val timeout=deadline.schedule({try{body.close()}catch(_:java.io.IOException){log.debug{"外部响应流关闭结束"}}},seconds,TimeUnit.SECONDS)
        try {val bytes=body.use{it.readNBytes(maximum+1)}
            if(bytes.size>maximum)JobRules.fail("外部服务响应超过大小限制",502)
            if(response.statusCode() !in 200..299){
                FailureLog.state("provider.http.rejected","httpStatus" to response.statusCode())
                if(diagnostic){val status=response.statusCode();val hint=when(status){401,403->"请检查API Key及模型调用权限";404->"请检查服务地址及模型标识";429->"服务限流或额度不足";400,422->"请检查模型参数和文件输入能力";else->"请检查供应商服务状态"}
                    // Do not echo vendor bodies: they can contain the submitted text, credentials or URLs.
                    JobRules.fail("模型服务返回HTTP $status，$hint",502)}
                JobRules.fail("外部服务响应异常",502)
            }
            return RecruitmentDb.jsonMap(bytes.decodeToString())
        }finally{timeout.cancel(false)}
    }
}
