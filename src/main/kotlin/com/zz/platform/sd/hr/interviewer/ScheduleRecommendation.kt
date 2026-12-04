package com.zz.platform.sd.hr.interviewer

/** Wishes take precedence over time; an unavailable wish must not silently select someone else. */
object ScheduleRecommendation {
    fun choose(profiles:List<Map<String,Any?>>,hasInterests:Boolean,selectedId:Long?=null):Map<String,Any?>? {
        if(selectedId!=null)return profiles.firstOrNull{it["id"].toString()==selectedId.toString()}
        val candidates=if(hasInterests)profiles.filter{it["interested"]==true}else profiles
        return candidates.minWithOrNull(compareBy<Map<String,Any?>>{
            if((it["availableCount"] as Number).toInt()>0)0 else 1
        }.thenBy{it["firstAvailableAt"]?.toString()?:""})
    }
}
