package com.zz.platform.sd.hr.ai

import com.zz.platform.sd.hr.recruitment.RecruitmentDb

/** Model-supplied stream fragments in arrival order, grouped only within 250 ms of the same channel. */
class AgentCallStream {
    private val events=mutableListOf<MutableMap<String,Any?>>()
    private val content=StringBuilder()
    private var lastAt=0L
    var done=false;private set
    fun append(event:Map<String,Any?>){
        val type=event["type"]?.toString()?:return
        if(type !in setOf("start","metadata","content","reasoning","usage","done","error"))return
        val now=RecruitmentDb.now().toString()+"Z";val at=System.nanoTime()
        val text=event["text"]?.toString()
        if(type=="content"&&text!=null)content.append(text)
        if(type=="done")done=true
        val last=events.lastOrNull()
        if(text!=null&&type in setOf("content","reasoning")&&last?.get("type")==type&&at-lastAt<250_000_000L){last["text"]=last["text"].toString()+text;last["endTime"]=now}
        else {val row=mutableMapOf<String,Any?>("sequence" to events.size+1,"type" to type,"time" to now)
            for(key in listOf("text","message","modelName","usage","latencyMs","providerReference","truncated"))if(event[key]!=null)row[key]=event[key]
            events+=row}
        lastAt=at
    }
    fun text()=content.toString()
    fun records():List<Map<String,Any?>> = events.map{it.toMap()}
}
