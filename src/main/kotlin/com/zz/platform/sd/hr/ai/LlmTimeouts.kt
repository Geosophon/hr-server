package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.job.JobRules

/** Header/idle waits stay model-specific; healthy streams have a separate bounded lifetime. */
internal object LlmTimeouts {
    const val MAX_STREAM_SECONDS=600
    fun responseSeconds(model:Map<String,Any?>)=JobRules.integer(model["timeoutSeconds"]?:45,"模型超时",5,120)
    fun leaseSeconds(model:Map<String,Any?>)=responseSeconds(model)+MAX_STREAM_SECONDS+10
}
