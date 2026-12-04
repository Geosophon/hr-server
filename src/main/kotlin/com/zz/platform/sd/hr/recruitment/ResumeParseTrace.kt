package com.zz.platform.sd.hr.recruitment

/** Business phases only; provider text is stored exclusively in the shared agent call ledger. */
class ResumeParseTrace(revision:Int,attempt:Int,forcePdfImages:Boolean=false) {
    private val values=mutableMapOf<String,Any?>("revision" to revision,"attempt" to attempt,"phase" to "preparing")
    init { if(forcePdfImages)values["forcePdfImages"]=true }
    fun metadata(data:Map<String,Any?>){values.putAll(data.filterKeys{it in setOf("phase","agentName","modelName","message")})}
    fun snapshot(state:String="running")=values.toMap()+("state" to state)
}
