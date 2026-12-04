package com.zz.platform.sd.hr.recruitment

/** Human-readable provider title; correlation belongs in the description and is verified separately. */
internal object MeetingContent {
    private fun clean(value:Any?,fallback:String)=value?.toString().orEmpty().replace(Regex("[\\p{Cntrl}\\p{Cf}]")," ").replace(Regex("\\s+")," ").trim().ifBlank{fallback}
    private fun fit(value:String,bytes:Int):String {
        if(value.toByteArray(Charsets.UTF_8).size<=bytes)return value
        val result=StringBuilder();var used=0
        for(point in value.codePoints().toArray()){
            val character=String(Character.toChars(point));val size=character.toByteArray(Charsets.UTF_8).size
            if(used+size>bytes-3)break
            result.append(character);used+=size
        }
        return result.toString()+"…"
    }
    fun marker(task:Map<String,Any?>)="HR预约关联:${task["requestMarker"]}"
    fun create(appointment:Map<String,Any?>,task:Map<String,Any?>,snapshot:Map<String,Any?>):Map<String,Any?> {
        val candidate=clean(RecruitmentDb.jsonMap(snapshot["profile"])["name"],"候选人")
        val job=clean(RecruitmentDb.jsonMap(snapshot["job"])["title"],"招聘岗位")
        val round="第${appointment["roundNo"]?.toString()?.toIntOrNull()?.takeIf{it>0}?:1}轮面试"
        val name=fit(candidate,18);val suffix=" · $round"
        val jobBudget=60-(name+" · "+suffix).toByteArray(Charsets.UTF_8).size
        val title="$name · ${fit(job,jobBudget)}$suffix"
        val association=marker(task)
        val details="候选人：${fit(candidate,240)}\n应聘岗位：${fit(job,600)}\n面试轮次：$round"
        val description=fit(details,600-association.toByteArray(Charsets.UTF_8).size-1)+"\n"+association
        return mapOf("title" to title,"description" to description)
    }
    fun expected(task:Map<String,Any?>)=RecruitmentDb.jsonMap(RecruitmentDb.jsonMap(task["providerContext"])["meetingContent"])
}
