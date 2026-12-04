package com.zz.platform.sd.hr.recruitment

import java.time.LocalDateTime

/** Recovery can only GET an already acknowledged WeCom meeting, never repeat CREATE. */
internal object MeetingRecovery {
    const val LIMIT=6
    fun hasReceipt(task:Map<String,Any?>)=task["provider"]=="wecom"&&task["operation"]=="create"&&
        Regex("[A-Za-z0-9_-]{1,200}").matches(task["externalMeetingId"]?.toString().orEmpty())
    fun failures(task:Map<String,Any?>)=RecruitmentDb.jsonMap(task["providerContext"])["autoReconcileFailures"]?.toString()?.toIntOrNull()?.coerceAtLeast(0)?:0
    fun eligible(task:Map<String,Any?>)=hasReceipt(task)&&failures(task)<LIMIT&&RecruitmentDb.jsonMap(task["providerContext"])["autoReconcileStopped"]!=true
    fun active(task:Map<String,Any?>)=task["state"] in setOf("unknown","running")&&eligible(task)
    fun due(task:Map<String,Any?>,now:LocalDateTime=RecruitmentDb.now())=active(task)&&(task["leaseUntil"]==null||RecruitmentDb.instant(task["leaseUntil"])<=now)
    fun failureContext(task:Map<String,Any?>,permanent:Boolean=false):Map<String,Any?> {
        val failures=failures(task)+1
        return RecruitmentDb.jsonMap(task["providerContext"])+mapOf("autoReconcileFailures" to failures,"autoReconcileStopped" to (permanent||failures>=LIMIT))
    }
    fun delaySeconds(failures:Int)=listOf(10L,20L,40L,60L,120L)[(failures-1).coerceIn(0,4)]
    fun public(task:Map<String,Any?>):Map<String,Any?> = mapOf("active" to active(task),"nextAt" to task["leaseUntil"],"failures" to failures(task),"limit" to LIMIT)
}
